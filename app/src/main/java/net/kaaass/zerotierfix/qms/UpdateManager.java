package net.kaaass.zerotierfix.qms;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 手机 APP 自动更新：每次进入应用异步检查厂内服务器版本清单，
 * 有新版本则下载 -> SHA256 校验 -> 系统安装器安装 -> 安装成功后回到新版本。
 * 所有异常都静默降级，不阻塞 WebView 正常加载。
 */
public final class UpdateManager {

    private static final String TAG = "QmsUpdate";
    static final String PREF = "qms_update";
    static final String APK_NAME = "qms-update.apk";
    private static final String TMP_NAME = "qms-update.tmp";

    private static final String KEY_LAST_CHECK = "last_check";
    private static final String KEY_FAIL_VERSION = "fail_version";
    private static final String KEY_FAIL_COUNT = "fail_count";
    private static final String KEY_STATE = "state";

    private static final int CONNECT_TIMEOUT = 5000;
    private static final int CHECK_READ_TIMEOUT = 15000;
    private static final int DOWNLOAD_READ_TIMEOUT = 30000;
    private static final long CHECK_INTERVAL = 3000L;
    private static final int MAX_RETRY = 2;
    private static final int MAX_FAIL = 3;

    private static final AtomicBoolean CHECKING = new AtomicBoolean(false);
    private static final AtomicBoolean INSTALLING = new AtomicBoolean(false);

    private UpdateManager() {}

    /** 异步检查，任何异常都不影响现有功能。 */
    public static void check(final Activity activity, final String serverUrl) {
        if (activity == null || serverUrl == null || serverUrl.isEmpty()) return;
        final SharedPreferences sp = activity.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        File stale = new File(updateDir(activity), TMP_NAME);
        // 防止同一次启动/快速重开重复检查；若上次下载中断则强制重新检查
        if (now - sp.getLong(KEY_LAST_CHECK, 0) < CHECK_INTERVAL && !stale.exists()) return;
        sp.edit().putLong(KEY_LAST_CHECK, now).apply();
        if (!CHECKING.compareAndSet(false, true)) return;
        if (stale.exists() && !stale.delete()) Log.w(TAG, "stale tmp not removed");
        new Thread(() -> {
            try {
                runCheck(activity, serverUrl, sp);
            } catch (Throwable t) {
                Log.w(TAG, "update check failed", t);
                sp.edit().putString(KEY_STATE, "error").apply();
            } finally {
                CHECKING.set(false);
            }
        }, "qms-update").start();
    }

    static File updateDir(Context c) {
        File d = c.getExternalFilesDir("update");
        return d != null ? d : new File(c.getCacheDir(), "update");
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

    private static void runCheck(Activity a, String server, SharedPreferences sp) throws Exception {
        HttpURLConnection conn = open(server + "/api/app/version", CHECK_READ_TIMEOUT);
        int code = conn.getResponseCode();
        if (code != 200) { conn.disconnect(); return; }
        String body = readAll(conn.getInputStream());
        conn.disconnect();

        JSONObject root = new JSONObject(body);
        if (!root.optBoolean("ok", false)) return;
        JSONObject d = root.optJSONObject("data");
        if (d == null) return;

        int version = d.optInt("version", 0);
        String apk = d.optString("apk", "");
        if (version <= currentVersion(a) || apk.isEmpty()) return;   // 无更新，正常进入
        if (sp.getInt(KEY_FAIL_VERSION, 0) == version
                && sp.getInt(KEY_FAIL_COUNT, 0) >= MAX_FAIL) return; // 同版本反复失败则暂停

        String url = apk.startsWith("http") ? apk
                : server + (apk.startsWith("/") ? apk : "/" + apk);
        String expect = d.optString("sha256", "");
        long size = d.optLong("size", 0);

        File dir = updateDir(a);
        if (!dir.exists() && !dir.mkdirs()) return;
        File tmp = new File(dir, TMP_NAME);
        File dest = new File(dir, APK_NAME);

        if (dest.exists() && !expect.isEmpty() && expect.equalsIgnoreCase(sha256(dest))) {
            install(a, dest, sp, version);   // 已下载且校验通过，直接安装
            return;
        }

        sp.edit().putString(KEY_STATE, "downloading").apply();
        boolean ok = false;
        for (int i = 0; i < MAX_RETRY && !ok; i++) {
            ok = download(url, tmp, size);
            if (ok && !expect.isEmpty() && !expect.equalsIgnoreCase(sha256(tmp))) ok = false;
            if (!ok && tmp.exists() && !tmp.delete()) Log.w(TAG, "tmp cleanup failed");
        }
        if (!ok) { markFail(sp, version); return; }

        if (dest.exists() && !dest.delete()) Log.w(TAG, "old apk cleanup failed");
        if (!tmp.renameTo(dest)) { markFail(sp, version); return; }
        sp.edit().putInt(KEY_FAIL_COUNT, 0).putString(KEY_STATE, "installing").apply();
        install(a, dest, sp, version);
    }

    private static HttpURLConnection open(String url, int readTimeout) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(CONNECT_TIMEOUT);
        c.setReadTimeout(readTimeout);
        c.setUseCaches(false);
        c.setRequestMethod("GET");
        c.setRequestProperty("Accept-Encoding", "identity");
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

    private static boolean download(String url, File out, long size) {
        HttpURLConnection c = null;
        try {
            c = open(url, DOWNLOAD_READ_TIMEOUT);
            if (c.getResponseCode() != 200) return false;
            try (InputStream in = c.getInputStream();
                 FileOutputStream fo = new FileOutputStream(out)) {
                byte[] b = new byte[65536];
                int n;
                while ((n = in.read(b)) > 0) fo.write(b, 0, n);
                fo.flush();
            }
            if (size > 0 && out.length() != size) return false;
            return out.length() > 0;
        } catch (Exception e) {
            Log.w(TAG, "download failed", e);
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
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
        } catch (Exception e) {
            Log.w(TAG, "install failed", e);
            markFail(sp, version);
            if (apk.exists() && !apk.delete()) Log.w(TAG, "apk cleanup failed");
            sp.edit().putString(KEY_STATE, "install_failed").apply();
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
        sp.edit().putInt(KEY_FAIL_VERSION, version).putInt(KEY_FAIL_COUNT, count)
                .putString(KEY_STATE, "failed").apply();
    }
}
