package net.kaaass.zerotierfix.qms;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 手机 APP 自动更新（v2.0.8 增强版）。
 *
 * 后台 version.json 下发更新指令/更新包后，无论厂内 WiFi、外网 WiFi、
 * 移动数据还是 ZeroTier 网络，都能自动完成更新，不再限制特定网络环境。
 *
 * 流程：拉取版本清单 -> 读取后台指令(mandatory/size/sha256) ->
 * 空间与网络预检 -> 断点续传下载 -> SHA256 安全校验 ->
 * 系统安装器覆盖安装 -> 成功后回到新版本。
 *
 * 健壮性：失败指数退避 + 断点续传 + 弱网自适应超时 + 存储检查 +
 * 网络恢复自动续传 + 用户可见通知提示。任何异常静默降级，不阻塞 WebView。
 *
 * 安全：保留版本递增校验与 SHA256 校验；包名由 SessionParams 固定，
 * 仅同签名密钥可覆盖安装，签名不符系统自动拒绝。
 */
public final class UpdateManager {

    private static final String TAG = "QmsUpdate";
    static final String PREF = "qms_update";
    static final String APK_NAME = "qms-update.apk";
    private static final String TMP_NAME = "qms-update.part";
    private static final String PART_META = "qms-update.part.meta";

    private static final String KEY_LAST_CHECK = "last_check";
    private static final String KEY_FAIL_VERSION = "fail_version";
    private static final String KEY_FAIL_COUNT = "fail_count";
    private static final String KEY_FAIL_NEXT = "fail_next";
    private static final String KEY_STATE = "state";

    private static final int CONNECT_TIMEOUT = 8000;
    private static final int CHECK_READ_TIMEOUT = 15000;
    private static final int DOWNLOAD_READ_TIMEOUT_WIFI = 45000;
    private static final int DOWNLOAD_READ_TIMEOUT_MOBILE = 60000;
    private static final long CHECK_INTERVAL = 3000L;
    private static final int MAX_RETRY = 4;
    private static final long RETRY_BASE_MS = 1500L;
    private static final long MIN_SPARE_BYTES = 80L * 1024 * 1024;

    private static final AtomicBoolean CHECKING = new AtomicBoolean(false);
    private static final AtomicBoolean INSTALLING = new AtomicBoolean(false);
    private static final Object NETWORK_LOCK = new Object();
    private static ConnectivityManager.NetworkCallback networkCb;

    private UpdateManager() {}

    /** 网络类型：无网络 / WiFi(含以太网/VPN) / 移动数据 / 其它可用 */
    private enum NetType { NONE, WIFI, MOBILE, OTHER }

    /** 异步检查；注册网络监听；任何异常都不影响现有功能。可传多个候选地址。 */
    public static void check(final Activity activity, final String... servers) {
        checkInternal(activity, false, servers);
    }

    /**
     * 强制检查：每次打开/切回 APP 调用，清除退避与冷却，并在多个候选地址间依次尝试。
     * 解决"更新机制在但被退避卡住/当前地址不通就没检查其它地址"导致手机停在旧版本的问题。
     */
    public static void checkForced(final Activity activity, final String... servers) {
        checkInternal(activity, true, servers);
    }

    private static void checkInternal(final Activity activity, final boolean forced, final String[] servers) {
        if (activity == null || servers == null || servers.length == 0) return;
        final Context ctx = activity.getApplicationContext();
        registerNetworkCallback(ctx);
        final SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        File partial = new File(updateDir(ctx), TMP_NAME);
        boolean resumable = partial.exists();
        if (forced) {
            // 每次打开强制检查：清掉失败退避与冷却，让更新检查真正执行
            sp.edit().putLong(KEY_FAIL_NEXT, 0).putInt(KEY_FAIL_VERSION, 0)
                    .putInt(KEY_FAIL_COUNT, 0).apply();
            Log.i(TAG, "forced update check on resume");
        } else {
            if (now < sp.getLong(KEY_FAIL_NEXT, 0) && !resumable) return;
            if (now - sp.getLong(KEY_LAST_CHECK, 0) < CHECK_INTERVAL && !resumable) return;
        }
        sp.edit().putLong(KEY_LAST_CHECK, now).apply();
        if (!CHECKING.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                runCheck(ctx, servers, sp);
            } catch (Throwable t) {
                Log.w(TAG, "update check failed", t);
                sp.edit().putString(KEY_STATE, "error").apply();
                scheduleRetry(sp, 0);
            } finally {
                CHECKING.set(false);
            }
        }, "qms-update").start();
    }

    static File updateDir(Context c) {
        File d = c.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (d == null) d = c.getExternalFilesDir("update");
        if (d == null) d = new File(c.getCacheDir(), "update");
        return d;
    }

    private static int currentVersion(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= 28) return (int) pi.getLongVersionCode();
            return pi.versionCode;
        } catch (Exception e) {
            return 1;
        }
    }

    @SuppressLint("MissingPermission")
    private static void registerNetworkCallback(Context ctx) {
        synchronized (NETWORK_LOCK) {
            if (networkCb != null) return;
            try {
                ConnectivityManager cm =
                        (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm == null) return;
                NetworkRequest req = new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
                networkCb = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
                        sp.edit().putLong(KEY_FAIL_NEXT, 0).apply();
                        Log.i(TAG, "network available, retry backoff cleared");
                    }
                };
                cm.registerNetworkCallback(req, networkCb);
            } catch (Throwable t) {
                Log.w(TAG, "register network callback failed", t);
            }
        }
    }

    private static NetType netType(Context c) {
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return NetType.OTHER;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network n = cm.getActiveNetwork();
                NetworkCapabilities cap = n == null ? null : cm.getNetworkCapabilities(n);
                if (cap == null) return netLegacy(cm);
                boolean internet = cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                if (!internet) return NetType.NONE;
                if (cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || cap.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                        || cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return NetType.WIFI;
                if (cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return NetType.MOBILE;
                return NetType.OTHER;
            }
            return netLegacy(cm);
        } catch (Throwable t) {
            Log.w(TAG, "netType error", t);
            return NetType.OTHER; // 判断失败保守放行，由请求超时兜底
        }
    }

    @SuppressWarnings("deprecation")
    private static NetType netLegacy(ConnectivityManager cm) {
        try {
            android.net.NetworkInfo ni = cm.getActiveNetworkInfo();
            if (ni == null || !ni.isConnected()) return NetType.NONE;
            int t = ni.getType();
            if (t == ConnectivityManager.TYPE_WIFI || t == ConnectivityManager.TYPE_ETHERNET
                    || t == ConnectivityManager.TYPE_VPN) return NetType.WIFI;
            if (t == ConnectivityManager.TYPE_MOBILE) return NetType.MOBILE;
            return NetType.OTHER;
        } catch (Exception e) {
            return NetType.OTHER;
        }
    }

    private static void runCheck(Context ctx, String[] servers, SharedPreferences sp) throws Exception {
        // 1) 网络预检：无任何网络时不下载，稍后重试
        NetType net = netType(ctx);
        if (net == NetType.NONE) {
            sp.edit().putString(KEY_STATE, "waiting_network").apply();
            scheduleRetry(sp, 2);
            Log.i(TAG, "no network, defer update");
            return;
        }

        // 2) 拉取版本清单（后台下发指令）：在候选地址间依次尝试，任一拿到即用
        String body = null;
        String server = null;
        for (String s : servers) {
            if (s == null || s.trim().isEmpty()) continue;
            HttpURLConnection conn = null;
            try {
                conn = open(s + "/api/app/version", CHECK_READ_TIMEOUT, CONNECT_TIMEOUT);
                int code = conn.getResponseCode();
                if (code != 200) continue;
                String b = readAll(conn.getInputStream());
                JSONObject tmp = new JSONObject(b);
                if (!tmp.optBoolean("ok", false)) continue;
                if (tmp.optJSONObject("data") == null) continue;
                body = b;
                server = s;
                break;
            } catch (Throwable t) {
                Log.i(TAG, "version check failed on " + s + ": " + t.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        if (body == null || server == null) return;

        JSONObject root = new JSONObject(body);
        JSONObject d = root.optJSONObject("data");
        if (d == null) return;

        int version = d.optInt("version", 0);
        String apk = d.optString("apk", "");
        if (version <= currentVersion(ctx) || apk.isEmpty()) return; // 版本校验：无更新正常进入
        boolean mandatory = d.optBoolean("mandatory", false);

        String targetKey = version + "|" + d.optString("sha256", "");
        // 后台强制更新指令(mandatory)缩短退避窗口，普通更新按指数退避；
        // 但无论哪种，退避都只延缓检查节奏，不会永久停止（相比旧版失败3次即停更健壮）
        long backoffNext = sp.getLong(KEY_FAIL_NEXT, 0);
        if (sp.getInt(KEY_FAIL_VERSION, 0) == version && System.currentTimeMillis() < backoffNext) {
            if (!mandatory || System.currentTimeMillis() < backoffNext / 2) return;
        }

        String url = apk.startsWith("http") ? apk
                : server + (apk.startsWith("/") ? apk : "/update/" + apk); // 修正下载路径
        String expect = d.optString("sha256", "");
        long size = d.optLong("size", 0);
        String verName = d.optString("versionName", "新版本");
        String notes = d.optString("notes", "");

        File dir = updateDir(ctx);
        if (!dir.exists() && !dir.mkdirs()) return;
        File dest = new File(dir, APK_NAME);
        File tmp = new File(dir, TMP_NAME);

        // 3) 已有完整且校验通过的包 -> 直接安装
        if (dest.exists() && !expect.isEmpty() && expect.equalsIgnoreCase(sha256(dest))) {
            notify(ctx, "更新包已就绪", "版本 " + verName + " 准备安装", false);
            install(ctx, dest, sp, version);
            return;
        }

        // 4) 存储空间预检
        long usable = usableSpace(dir);
        if (usable >= 0 && usable < size + MIN_SPARE_BYTES) {
            notify(ctx, "存储空间不足，暂缓更新",
                    "需要约 " + (size + MIN_SPARE_BYTES) / 1024 / 1024 + "MB 可用空间", true);
            sp.edit().putString(KEY_STATE, "no_space").apply();
            scheduleRetry(sp, 3);
            return;
        }

        // 5) 断点续传下载
        sp.edit().putString(KEY_STATE, "downloading").apply();
        String dlText = "版本 " + verName
                + (mandatory ? "（重要更新）" : "")
                + (net == NetType.MOBILE ? " · 移动数据" : "");
        if (!notes.isEmpty()) dlText += "\n" + notes;
        notify(ctx, "正在下载更新", dlText, true);
        boolean ok = false;
        for (int i = 0; i < MAX_RETRY && !ok; i++) {
            NetType cur = netType(ctx);
            if (cur == NetType.NONE) {
                sp.edit().putString(KEY_STATE, "waiting_network").apply();
                scheduleRetry(sp, 2);
                return; // 下载中掉网：保留分片，等待网络恢复续传
            }
            ok = downloadResume(url, tmp, size, expect, targetKey, cur, sp);
            if (ok && !expect.isEmpty() && !expect.equalsIgnoreCase(sha256(tmp))) ok = false;
            if (!ok && i < MAX_RETRY - 1) backoffSleep(i);
        }
        if (!ok) {
            notify(ctx, "下载未完成，将自动续传", "网络恢复后继续（已保留进度）", true);
            markFail(sp, version);
            return;
        }

        // 6) 原子改名 + 二次安全校验
        if (dest.exists() && !dest.delete()) Log.w(TAG, "old apk cleanup failed");
        if (!tmp.renameTo(dest)) { markFail(sp, version); return; }
        File meta = new File(dir, PART_META);
        if (meta.exists() && !meta.delete()) Log.w(TAG, "meta cleanup failed");
        sp.edit().putInt(KEY_FAIL_COUNT, 0).putLong(KEY_FAIL_NEXT, 0)
                .putString(KEY_STATE, "installing").apply();

        if (!expect.isEmpty() && !expect.equalsIgnoreCase(sha256(dest))) {
            notify(ctx, "更新校验失败", "安装包校验不通过，已丢弃", true);
            if (dest.exists() && !dest.delete()) Log.w(TAG, "bad apk cleanup failed");
            markFail(sp, version);
            return;
        }
        notify(ctx, "下载完成", "版本 " + verName + " 正在安装", false);
        install(ctx, dest, sp, version);
    }

    private static HttpURLConnection open(String url, int readTimeout, int connectTimeout) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(connectTimeout);
        c.setReadTimeout(readTimeout);
        c.setUseCaches(false);
        c.setRequestMethod("GET");
        c.setRequestProperty("Accept-Encoding", "identity");
        c.setInstanceFollowRedirects(true);
        return c;
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        in.close();
        return new String(bo.toByteArray(), "UTF-8");
    }

    /**
     * 断点续传：读取 meta(version|sha|bytes)，版本/sha 一致才续传；
     * Range 请求 206 则追加，200 则重下；弱网超时按网络类型自适应。
     */
    private static boolean downloadResume(String url, File out, long size, String expect,
                                          String targetKey, NetType net, SharedPreferences sp) {
        HttpURLConnection c = null;
        try {
            File meta = new File(out.getParentFile(), PART_META);
            long start = 0;
            if (out.exists() && meta.exists()) {
                String[] parts = readAll(new FileInputStream(meta)).split("\n");
                if (parts.length >= 3 && parts[0].equals(targetKey)) {
                    try { start = Long.parseLong(parts[2].trim()); } catch (Exception ignored) { start = 0; }
                    if (start < 0 || (size > 0 && start >= size)) start = 0;
                    if (start > out.length()) start = out.length();
                } else {
                    start = 0; // 版本/sha 变化：丢弃旧分片
                }
            }
            int readTimeout = net == NetType.MOBILE
                    ? DOWNLOAD_READ_TIMEOUT_MOBILE : DOWNLOAD_READ_TIMEOUT_WIFI;
            if (start <= 0) {
                start = 0;
                if (out.exists() && !out.delete()) Log.w(TAG, "partial reset failed");
            } else {
                Log.i(TAG, "resume from " + start + " bytes");
            }

            c = open(url, readTimeout, CONNECT_TIMEOUT);
            if (start > 0) c.setRequestProperty("Range", "bytes=" + start + "-");
            int rc = c.getResponseCode();
            boolean append = false;
            if (rc == HttpURLConnection.HTTP_PARTIAL) { // 206
                String cr = c.getHeaderField("Content-Range");
                if (cr != null && cr.startsWith("bytes " + start + "-")) {
                    append = true;
                } else {
                    start = 0;
                    c.disconnect();
                    c = open(url, readTimeout, CONNECT_TIMEOUT);
                    if (c.getResponseCode() != 200) return false;
                }
            } else if (rc == 200) {
                start = 0; // 服务端不支持 Range：全新下载
            } else {
                return false;
            }

            long total = parseTotal(c.getHeaderField("Content-Range"), c.getContentLength(), start);
            long downloaded = start;
            try (InputStream in = c.getInputStream();
                 RandomAccessFile raf = new RandomAccessFile(out, "rw")) {
                if (append) {
                    raf.seek(start);
                } else {
                    raf.setLength(0);
                    downloaded = 0;
                }
                byte[] buf = new byte[65536];
                int n;
                long nextMark = downloaded + 1024 * 1024;
                while ((n = in.read(buf)) > 0) {
                    raf.write(buf, 0, n);
                    downloaded += n;
                    if (downloaded >= nextMark) {
                        saveMeta(meta, targetKey, expect, downloaded);
                        nextMark = downloaded + 1024 * 1024;
                    }
                }
                raf.setLength(downloaded);
            }
            saveMeta(meta, targetKey, expect, downloaded);
            if (total > 0 && downloaded < total) {
                Log.i(TAG, "partial " + downloaded + "/" + total + ", will resume");
                return false; // 未下完，保留分片
            }
            return downloaded > 0;
        } catch (Exception e) {
            Log.w(TAG, "downloadResume failed", e);
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static long parseTotal(String contentRange, int contentLength, long start) {
        try {
            if (contentRange != null && contentRange.startsWith("bytes ")) {
                String slash = contentRange.substring(contentRange.indexOf('/') + 1);
                if (!slash.equals("*")) return Long.parseLong(slash.trim());
            }
        } catch (Exception ignored) {}
        return contentLength > 0 && start > 0 ? contentLength + start : contentLength;
    }

    private static void saveMeta(File meta, String key, String sha, long bytes) {
        try (FileOutputStream fo = new FileOutputStream(meta)) {
            fo.write((key + "\n" + (sha == null ? "" : sha) + "\n" + bytes).getBytes("UTF-8"));
        } catch (Exception ignored) {}
    }

    private static long usableSpace(File dir) {
        try {
            StatFs st = new StatFs(dir.getPath());
            if (Build.VERSION.SDK_INT >= 18) return st.getAvailableBytes();
            return (long) st.getAvailableBlocks() * st.getBlockSize();
        } catch (Exception e) {
            return -1;
        }
    }

    private static void backoffSleep(int attempt) {
        try {
            long ms = RETRY_BASE_MS * (1L << attempt);
            if (ms > 8000L) ms = 8000L;
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void scheduleRetry(SharedPreferences sp, int level) {
        long delay = 30000L * (1L << Math.max(0, Math.min(level, 4)));
        sp.edit().putLong(KEY_FAIL_NEXT, System.currentTimeMillis() + delay).apply();
    }

    private static String sha256(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) md.update(b, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte x : md.digest()) sb.append(String.format(Locale.US, "%02x", x & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static void install(Context c, File apk, SharedPreferences sp, int version) {
        if (!INSTALLING.compareAndSet(false, true)) return;
        PackageInstaller installer = c.getPackageManager().getPackageInstaller();
        PackageInstaller.Session session = null;
        try {
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(c.getPackageName());
            int id = installer.createSession(params);
            session = installer.openSession(id);
            try (OutputStream out = session.openWrite("base.apk", 0, apk.length());
                 FileInputStream in = new FileInputStream(apk)) {
                byte[] b = new byte[65536];
                int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
                session.fsync(out);
            }
            Intent intent = new Intent(c, UpdateReceiver.class);
            intent.setAction(UpdateReceiver.ACTION_INSTALL_RESULT);
            intent.putExtra(UpdateReceiver.EXTRA_VERSION, version);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pending = PendingIntent.getBroadcast(c, id, intent, flags);
            session.commit(pending.getIntentSender());
            sp.edit().putString(KEY_STATE, "installing").apply();
            cancelNotify(c);
        } catch (Exception e) {
            Log.w(TAG, "install failed", e);
            markFail(sp, version);
            if (apk.exists() && !apk.delete()) Log.w(TAG, "apk cleanup failed");
            sp.edit().putString(KEY_STATE, "install_failed").apply();
            notify(c, "安装失败", "下次进入将重试，请保持电量充足", true);
        } finally {
            if (session != null) {
                try { session.close(); } catch (Exception ignored) {}
            }
            INSTALLING.set(false);
        }
    }

    private static void markFail(SharedPreferences sp, int version) {
        int count = sp.getInt(KEY_FAIL_VERSION, 0) == version
                ? sp.getInt(KEY_FAIL_COUNT, 0) + 1 : 1;
        long next = System.currentTimeMillis() + RETRY_BASE_MS * (1L << Math.min(count, 5));
        sp.edit().putInt(KEY_FAIL_VERSION, version).putInt(KEY_FAIL_COUNT, count)
                .putLong(KEY_FAIL_NEXT, next).putString(KEY_STATE, "failed").apply();
    }

    // ---------- 用户可见提示（通知） ----------
    private static final String CHANNEL_ID = "qms_update";
    private static final int NOTIFY_ID = 20260318;

    private static void notify(Context c, String title, String text, boolean ongoing) {
        try {
            NotificationManager nm =
                    (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "软件更新",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("品质录入系统自动更新进度与提示");
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(c, CHANNEL_ID) : new Notification.Builder(c);
            int icon = c.getApplicationInfo().icon;
            if (icon == 0) icon = android.R.drawable.stat_sys_download;
            b.setSmallIcon(icon).setContentTitle(title).setContentText(text)
                    .setOngoing(ongoing).setAutoCancel(!ongoing);
            try {
                Intent i = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
                if (i != null) {
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                    if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
                    b.setContentIntent(PendingIntent.getActivity(c, 0, i, flags));
                }
            } catch (Exception ignored) {}
            nm.notify(NOTIFY_ID, b.build());
        } catch (Throwable t) {
            Log.w(TAG, "notify failed", t); // 通知不可用静默，绝不影响更新
        }
    }

    private static void cancelNotify(Context c) {
        try {
            NotificationManager nm =
                    (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIFY_ID);
        } catch (Exception ignored) {}
    }
}
