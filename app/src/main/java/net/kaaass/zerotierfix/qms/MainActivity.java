package net.kaaass.zerotierfix.qms;

import net.kaaass.zerotierfix.R;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.preference.PreferenceManager;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import net.kaaass.zerotierfix.ZerotierFixApplication;
import net.kaaass.zerotierfix.model.DaoSession;
import net.kaaass.zerotierfix.model.Network;
import net.kaaass.zerotierfix.model.NetworkConfig;
import net.kaaass.zerotierfix.model.NetworkDao;
import net.kaaass.zerotierfix.service.ZeroTierOneService;
import net.kaaass.zerotierfix.util.Constants;
import net.kaaass.zerotierfix.util.NetworkIdUtils;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final String PREF = "qms_pref";
    private static final String KEY_URL = "server_url";        // 厂内 WiFi 地址
    private static final String KEY_URL_WAN = "server_url_wan"; // 外网/移动数据地址（ZeroTier）
    private static final String KEY_URL_ACTIVE = "server_url_active"; // 上次连通的地址
    private static final String KEY_FONT_SCALE = "font_scale";        // 字体大小档位（百分比，100=标准）
    private static final String KEY_TOKEN = "qms_token_global";       // 登录 token 原生托管（跨地址/跨网络共享，解决 localStorage 按 origin 隔离）
    private static final int REQ_FILE = 1001;
    private static final int REQ_CAMERA_PERM = 1002;
    private static final int REQ_VPN = 1003;
    private static final String TAG = "QmsMain";
    /** 厂内 ZeroTier 网络 ID（16 位十六进制） */
    private static final String ZT_NETWORK_ID = "3b19b3a7168079d5";

    private WebView web;
    private LinearLayout setupPanel;
    private android.widget.ScrollView setupScroll;
    private EditText edtUrl;
    private EditText edtWan;
    private ValueCallback<Uri[]> filePathCallback;
    private Uri cameraUri;

    // 跨网络自动重连：网络类型变化/从后台回来时，若当前地址不可达则自动重新探测
    private ConnectivityManager.NetworkCallback netCb;
    private String lastNetKind = "";
    private long lastAutoReprobe = 0;
    private static final long REPROBE_COOLDOWN = 6000L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashLogger.trace(this, "MainActivity.onCreate");

        web = new WebView(this);
        configureWebView(web);

        setupPanel = new LinearLayout(this);
        setupPanel.setOrientation(LinearLayout.VERTICAL);
        setupPanel.setBackgroundColor(0xFFF4F6FA);
        int pad = dp(16);
        setupPanel.setPadding(pad, pad, pad, dp(28));

        // ===== 顶部：应用标题 + 版本卡片 =====
        LinearLayout headCard = card(0xFFFFFFFF, 18);
        android.widget.TextView appTitle = new android.widget.TextView(this);
        appTitle.setText("品质数据录入系统");
        appTitle.setTextSize(19);
        appTitle.setTextColor(0xFF1A1A1A);
        appTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        headCard.addView(appTitle);
        android.widget.TextView appSub = new android.widget.TextView(this);
        appSub.setText("安全连接 · 数据存于厂内电脑");
        appSub.setTextSize(12);
        appSub.setTextColor(0xFF8A94A6);
        appSub.setPadding(0, dp(3), 0, 0);
        headCard.addView(appSub);
        // 版本徽章（动态读取，见 appVersionText()）
        android.widget.TextView verBadge = new android.widget.TextView(this);
        verBadge.setText("版本 " + appVersionText());
        verBadge.setTextSize(12);
        verBadge.setTextColor(0xFF0052D9);
        verBadge.setBackgroundColor(0xFFE8F0FF);
        verBadge.setPadding(dp(10), dp(5), dp(10), dp(5));
        LinearLayout.LayoutParams vb = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vb.topMargin = dp(10);
        verBadge.setLayoutParams(vb);
        headCard.addView(verBadge);
        setupPanel.addView(headCard);

        // ===== 说明卡片 =====
        LinearLayout tipCard = card(0xFFEAF2FF, 14);
        android.widget.TextView tip = new android.widget.TextView(this);
        tip.setText("本应用已内置 ZeroTier，任何网络都能连厂内。\n" +
                "厂内 WiFi 用第一个地址；外网 / 流量用第二个地址（已预置）。\n" +
                "每次打开自动选能连通的，一般无需修改。");
        tip.setTextSize(13);
        tip.setTextColor(0xFF3A4A63);
        tip.setLineSpacing(dp(3), 1f);
        tipCard.addView(tip);
        setupPanel.addView(tipCard);

        // ===== 地址设置卡片 =====
        LinearLayout addrCard = card(0xFFFFFFFF, 18);
        addrCard.addView(sectionLabel("① 厂内 WiFi 地址"));
        edtUrl = new EditText(this);
        edtUrl.setHint(getString(R.string.hint_example));
        edtUrl.setSingleLine(true);
        edtUrl.setTextSize(15);
        edtUrl.setTextColor(0xFF1A1A1A);
        edtUrl.setBackgroundResource(android.R.drawable.edit_text);
        edtUrl.setPadding(dp(12), dp(12), dp(12), dp(12));
        addrCard.addView(edtUrl);

        addrCard.addView(sectionLabel("② 外网 / 任意网络地址（流量 · ZeroTier · 公网域名）"));
        edtWan = new EditText(this);
        edtWan.setHint(getString(R.string.hint_wan_example));
        edtWan.setSingleLine(true);
        edtWan.setTextSize(15);
        edtWan.setTextColor(0xFF1A1A1A);
        edtWan.setBackgroundResource(android.R.drawable.edit_text);
        edtWan.setPadding(dp(12), dp(12), dp(12), dp(12));
        addrCard.addView(edtWan);
        setupPanel.addView(addrCard);

        // ===== 连接按钮（蓝色主按钮）=====
        Button btn = new Button(this);
        btn.setText(R.string.btn_connect);
        btn.setTextSize(16);
        btn.setTextColor(0xFFFFFFFF);
        btn.setBackgroundColor(0xFF0052D9);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.topMargin = dp(16);
        bp.bottomMargin = dp(4);
        btn.setLayoutParams(bp);
        btn.setOnClickListener(v -> connect());
        setupPanel.addView(btn);

        // ===== 字体大小卡片 =====
        LinearLayout fontCard = card(0xFFFFFFFF, 18);
        fontCard.addView(sectionLabel("字体大小（点击即时生效，自动保存）"));
        LinearLayout fontRow = new LinearLayout(this);
        fontRow.setOrientation(LinearLayout.HORIZONTAL);
        int[] scales = {85, 100, 115, 130};
        String[] fontNames = {"小", "标准", "大", "特大"};
        int cur = getFontScale();
        for (int i = 0; i < scales.length; i++) {
            final int scale = scales[i];
            Button fb = new Button(this);
            fb.setText(fontNames[i]);
            fb.setTextSize(13);
            boolean active = (scale == cur);
            fb.setTextColor(active ? 0xFFFFFFFF : 0xFF0052D9);
            fb.setBackgroundColor(active ? 0xFF0052D9 : 0xFFE8F0FF);
            LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            fp.leftMargin = i == 0 ? 0 : dp(6);
            fb.setLayoutParams(fp);
            fb.setOnClickListener(v -> { setFontScale(scale); refreshFontButtons(fontRow, scales); });
            fontRow.addView(fb);
        }
        fontCard.addView(fontRow);
        setupPanel.addView(fontCard);

        // ===== 底部版本信息 =====
        android.widget.TextView footVer = new android.widget.TextView(this);
        footVer.setText("软件版本 " + appVersionText());
        footVer.setTextSize(12);
        footVer.setTextColor(0xFF9AA5B5);
        footVer.setGravity(android.view.Gravity.CENTER);
        LinearLayout.LayoutParams fv = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fv.topMargin = dp(18);
        footVer.setLayoutParams(fv);
        setupPanel.addView(footVer);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(buildToolbar());
        root.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        // 设置面板放进 ScrollView：小屏也能滚动到字体大小等底部选项
        setupScroll = new android.widget.ScrollView(this);
        setupScroll.addView(setupPanel, new android.widget.ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(setupScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        updateZtStatus("正在准备安全连接…");

        setContentView(root);
        showLastCrash(root);

        // 声明了 CAMERA 权限就必须运行时申请，否则系统相机 Intent 会被拒绝启动
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_PERM);
        }

        if (TextUtils.isEmpty(getSavedUrl()) && TextUtils.isEmpty(getSavedWanUrl())) {
            showSetup();
        } else {
            edtUrl.setText(getSavedUrl());
            edtWan.setText(getSavedWanUrl());
            pickAndLoad();
        }

        // 界面先稳定显示，再后台请求 VPN / 启动 ZeroTier；任何异常都不拖累录入页
        web.postDelayed(this::ensureZt, 500);
        registerNetWatcher();
    }

    /** 监听网络类型变化：WiFi <-> 移动数据 <-> 无网络，切回可用网络后自动重探测 */
    private void registerNetWatcher() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            lastNetKind = currentNetKind(cm);
            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
            netCb = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(android.net.Network network) { onNetChanged(); }
                @Override public void onLost(android.net.Network network) { onNetChanged(); }
            };
            cm.registerNetworkCallback(req, netCb);
        } catch (Throwable ignored) {}
    }

    private void onNetChanged() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            String kind = currentNetKind(cm);
            if (kind.equals(lastNetKind)) return;   // 类型没变，忽略
            lastNetKind = kind;
            CrashLogger.trace(this, "NET_CHANGED -> " + kind);
            if ("NONE".equals(kind)) return;
            autoReprobe();
        } catch (Throwable ignored) {}
    }

    /** 当前网络类型（粗分：WIFI / MOBILE / VPN / NONE） */
    private String currentNetKind(ConnectivityManager cm) {
        try {
            android.net.NetworkInfo ni = cm.getActiveNetworkInfo();
            if (ni == null || !ni.isConnected()) return "NONE";
            int t = ni.getType();
            if (t == ConnectivityManager.TYPE_WIFI) return "WIFI";
            if (t == ConnectivityManager.TYPE_MOBILE) return "MOBILE";
            if (t == ConnectivityManager.TYPE_VPN) return "VPN";
            return "OTHER";
        } catch (Throwable e) { return "NONE"; }
    }

    /** 从后台回到前台：若网络类型变了或当前地址不可达，自动重探测 */
    @Override
    protected void onResume() {
        super.onResume();
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            String kind = currentNetKind(cm);
            boolean changed = !kind.equals(lastNetKind);
            lastNetKind = kind;
            if (changed && !"NONE".equals(kind)) autoReprobe();
        } catch (Throwable ignored) {}
        // 每次打开/切回 APP 强制检查更新：清退避、多候选地址重试，确保发布新版后能自动升级
        try {
            java.util.List<String> urls = new java.util.ArrayList<>();
            addCandidate(urls, getActiveUrl());
            addCandidate(urls, getSavedUrl());
            addCandidate(urls, getSavedWanUrl());
            UpdateManager.checkForced(this, urls.toArray(new String[0]));
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onDestroy() {
        try {
            if (netCb != null) {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(netCb);
            }
        } catch (Throwable ignored) {}
        super.onDestroy();
    }

    /** 是否属于网络类错误码（连接超时/主机不可达/连接被拒/超时/连接关闭/代理等） */
    private boolean isNetworkError(int code) {
        return code == -1 || code == -2 || code == -3 || code == -4 || code == -5
                || code == -6 || code == -7 || code == -8;
    }

    /** 自动重探测：加冷却时间避免频繁重载打断操作；仅当当前地址确实不可达时才切换 */
    private void autoReprobe() {
        long now = System.currentTimeMillis();
        if (now - lastAutoReprobe < REPROBE_COOLDOWN) return;
        final String cur = getActiveUrl();
        new Thread(() -> {
            if (!TextUtils.isEmpty(cur) && probe(cur) != null) return;  // 当前地址仍可用，不动
            lastAutoReprobe = System.currentTimeMillis();
            runOnUiThread(this::pickAndLoad);
        }, "qms-autoreprobe").start();
    }

    private void updateZtStatus(String s) {
        // 界面联网状态条已按要求移除，仅保留诊断日志（排查时仍可从 trace 查看联网步骤）
        runOnUiThread(() -> {
            try {
                CrashLogger.trace(MainActivity.this, "STATUS: " + s);
            } catch (Throwable ignored) {
            }
        });
    }

    /** 上次若崩溃，直接在界面顶部显示堆栈，便于截图定位 */
    private void showLastCrash(LinearLayout root) {
        String crash = CrashLogger.lastCrash(this);
        if (TextUtils.isEmpty(crash)) return;
        android.widget.TextView tv = new android.widget.TextView(this);
        tv.setText("上次启动异常（请截图发给管理员）：\n" + crash);
        tv.setTextColor(0xFFB00020);
        tv.setTextSize(10);
        tv.setBackgroundColor(0xFFFFF0F0);
        tv.setPadding(dp(8), dp(8), dp(8), dp(8));
        tv.setMaxLines(12);
        tv.setVerticalScrollBarEnabled(true);
        tv.setMovementMethod(android.text.method.ScrollingMovementMethod.getInstance());
        root.addView(tv, 0, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(150)));
        CrashLogger.clearCrash(this);
    }

    /**
     * ZeroTier 尽力启动：VPN 授权是 Android 强制弹窗，无法静默。
     * 全流程 Throwable 兜底，ZT 起不来时录入界面仍可用（厂内 WiFi 直连）。
     */
    private void ensureZt() {
        try {
            CrashLogger.trace(this, "ensureZt begin");
            Intent prepare = VpnService.prepare(this);
            if (prepare != null) {
                CrashLogger.trace(this, "VPN authorization required");
                updateZtStatus("等待 VPN 授权（弹窗请点确定 / 允许）");
                startActivityForResult(prepare, REQ_VPN);
            } else {
                CrashLogger.trace(this, "VPN already authorized");
                updateZtStatus("VPN 已授权，正在连接厂内网络");
                startZtService();
            }
        } catch (Throwable t) {
            Log.w(TAG, "ensureZt failed", t);
            CrashLogger.trace(this, "ensureZt FAILED: " + t);
            updateZtStatus("VPN 初始化异常，仅厂内 WiFi 可用");
        }
    }

    private void startZtService() {
        new Thread(() -> {
            try {
                // ZerotierFix 默认禁止在移动数据下运行；QMS 要求任意网络可用，强制打开
                PreferenceManager.getDefaultSharedPreferences(MainActivity.this).edit()
                        .putBoolean(Constants.PREF_NETWORK_USE_CELLULAR_DATA, true).apply();
                long netId = NetworkIdUtils.hexStringToLong(ZT_NETWORK_ID);
                // ZerotierFix 要求 DAO 中先有该网络配置，否则 native 回调
                // onNetworkConfigurationUpdated 会抛 Database is inconsistent 杀掉整个进程
                if (!ensureZtNetwork(netId)) {
                    updateZtStatus("ZT 配置库不可用，仅厂内 WiFi 可用");
                    return;
                }
                Intent i = new Intent(MainActivity.this, ZeroTierOneService.class);
                i.putExtra(ZeroTierOneService.ZT1_NETWORK_ID, netId);
                startService(i);
                CrashLogger.trace(MainActivity.this, "ZT service started");
                updateZtStatus("已发起安全连接，等待厂内网络就绪");
                // 隧道建立需要几秒，之后自动重探一次，避免用户看到错误页还要手动点刷新
                web.postDelayed(() -> {
                    try {
                        // 用户正在设置页时，自动重探不要抢走界面
                        if (setupPanel != null && setupPanel.getVisibility() == View.VISIBLE) return;
                        CrashLogger.trace(MainActivity.this, "auto reprobe after ZT start");
                        pickAndLoad();
                    } catch (Throwable ignored) {
                    }
                }, 6000);
            } catch (Throwable t) {
                Log.w(TAG, "startZtService failed", t);
                CrashLogger.trace(MainActivity.this, "ZT start FAILED: " + t);
            }
        }, "qms-zt-start").start();
    }

    /**
     * 按 ZerotierFix 上游 JoinNetworkFragment 的方式预置网络配置。
     * 不做这一步直接 startService 会在 native Node.join 回调时因 DAO 查不到记录而崩溃。
     */
    private boolean ensureZtNetwork(long netId) {
        try {
            DaoSession session = ((ZerotierFixApplication) getApplication()).getDaoSession();
            if (session == null) {
                CrashLogger.trace(this, "greenDAO session null, skip ZT start");
                return false;
            }
            NetworkDao dao = session.getNetworkDao();
            if (dao.queryBuilder().where(NetworkDao.Properties.NetworkId.eq(netId)).list().isEmpty()) {
                NetworkConfig config = new NetworkConfig();
                config.setId(netId);
                config.setRouteViaZeroTier(false);
                config.setDnsMode(0);
                config.setUseCustomDNS(false);
                session.getNetworkConfigDao().insert(config);
                Network network = new Network();
                network.setNetworkId(netId);
                network.setNetworkIdStr(ZT_NETWORK_ID);
                network.setNetworkConfigId(netId);
                dao.insert(network);
                CrashLogger.trace(this, "ZT network config inserted");
            } else {
                CrashLogger.trace(this, "ZT network config already present");
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "ensureZtNetwork failed", t);
            CrashLogger.trace(this, "ZT DB prepare FAILED: " + t);
            return false;
        }
    }

    private LinearLayout buildToolbar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(0xFF0052D9);
        bar.setPadding(dp(14), dp(10), dp(10), dp(10));
        bar.setGravity(android.view.Gravity.CENTER_VERTICAL);

        android.widget.TextView title = new android.widget.TextView(this);
        title.setText("品质录入");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(17);
        title.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(title);

        Button reload = toolbarBtn("刷新");
        // 重新探测，WiFi <-> 移动数据切换后能自动换到可用地址
        reload.setOnClickListener(v -> pickAndLoad());
        bar.addView(reload);

        Button setting = toolbarBtn("设置");
        setting.setOnClickListener(v -> showSetup());
        bar.addView(setting);

        // 退出登录：网页顶栏已隐藏，退出入口并入原生工具栏
        Button logout = toolbarBtn("退出");
        logout.setOnClickListener(v -> logout());
        bar.addView(logout);
        return bar;
    }

    /** 清除本地登录态并回到登录页（网页端 doLogout 会清 token + 调后端退出） */
    private void logout() {
        // 同时清除原生托管的 token，否则换网络后会被 JS Bridge 兜底恢复、导致退不干净
        try { getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY_TOKEN, "").apply(); }
        catch (Throwable ignored) {}
        try {
            web.evaluateJavascript(
                "(function(){try{if(typeof doLogout==='function'){doLogout();return;}}catch(e){}}" +
                "try{localStorage.removeItem('qms_token');}catch(e){}location.reload();})()", null);
        } catch (Throwable t) {
            web.reload();
        }
        Toast.makeText(this, "已退出登录", Toast.LENGTH_SHORT).show();
    }

    private Button toolbarBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setTextColor(0xFFFFFFFF);
        b.setBackgroundColor(0x00000000);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.leftMargin = dp(4);
        b.setLayoutParams(p);
        return b;
    }

    private void configureWebView(WebView wv) {
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        // 应用用户选择的字体大小（setTextZoom 按百分比缩放网页文字）
        try { s.setTextZoom(getFontScale()); } catch (Throwable ignored) {}
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUserAgentString(s.getUserAgentString() + " QMSAndroid/1.0");
        CookieManager.getInstance().setAcceptCookie(true);
        try { CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true); } catch (Throwable ignored) {}

        // 原生托管登录 token：localStorage 按 origin(地址)隔离，换 WiFi/ZeroTier 会换地址导致读不到 token。
        // 通过 JS 桥把 token 存到 SharedPreferences（与地址无关），任意 origin 下都能恢复登录态。
        wv.addJavascriptInterface(new Object() {
            @android.webkit.JavascriptInterface
            public String getToken() {
                try { return getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_TOKEN, ""); }
                catch (Throwable e) { return ""; }
            }
            @android.webkit.JavascriptInterface
            public void setToken(String t) {
                try { getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                        .putString(KEY_TOKEN, t == null ? "" : t).apply(); }
                catch (Throwable ignored) {}
            }
        }, "QmsBridge");

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                view.loadUrl(url);
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                setTitle("加载中…");
            }

            @Override
            public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
                // 低版本兜底：网络类错误时自动换地址重试
                if (isNetworkError(errorCode)) {
                    CrashLogger.trace(MainActivity.this, "WEB_ERR " + errorCode + " " + failingUrl);
                    autoReprobe();
                }
            }

            @Override
            public void onReceivedError(WebView view, android.webkit.WebResourceRequest request,
                                        android.webkit.WebResourceError error) {
                if (error == null) return;
                // 仅处理主框架的网络类错误，忽略子资源与缓存类错误，避免误触发重载
                try {
                    if (request.isForMainFrame() && isNetworkError(error.getErrorCode())) {
                        CrashLogger.trace(MainActivity.this, "WEB_ERR2 " + error.getErrorCode()
                                + " " + (request.getUrl() == null ? "" : request.getUrl().toString()));
                        autoReprobe();
                    }
                } catch (Throwable ignored) {}
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                setTitle("品质录入系统");
                // token 恢复由前端 getToken() 通过 QmsBridge 兜底完成（Bridge 在 loadUrl 前已注入，
                // 时序早于页面启动脚本），这里无需再注入，避免把 token 拼进 JS 字符串。
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView webView,
                                             ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) filePathCallback.onReceiveValue(null);
                filePathCallback = callback;
                // 网页 <input capture> 直接调相机，普通文件框给"拍照 / 选文件"选择器
                if (params != null && params.isCaptureEnabled()) openCameraOnly();
                else openFileChooser();
                return true;
            }
        });
    }

    private Intent buildCameraIntent() {
        Intent camera = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        if (camera.resolveActivity(getPackageManager()) == null) return null;
        try {
            File dir = new File(getCacheDir(), "camera");
            if (!dir.exists()) dir.mkdirs();
            String name = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date()) + ".jpg";
            File photo = new File(dir, name);
            cameraUri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", photo);
            camera.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri);
            camera.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            return camera;
        } catch (Exception e) {
            cameraUri = null;
            return null;
        }
    }

    private void openCameraOnly() {
        Intent camera = buildCameraIntent();
        if (camera == null) { openFileChooser(); return; }
        try {
            startActivityForResult(camera, REQ_FILE);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开相机，请改用文件选择", Toast.LENGTH_SHORT).show();
            openFileChooser();
        }
    }

    private void openFileChooser() {
        Intent camera = buildCameraIntent();
        Intent gallery = new Intent(Intent.ACTION_GET_CONTENT);
        gallery.setType("*/*");
        gallery.addCategory(Intent.CATEGORY_OPENABLE);
        Intent chooser = Intent.createChooser(gallery, "拍照或选择文件");
        if (camera != null) {
            chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{camera});
        }
        try {
            startActivityForResult(chooser, REQ_FILE);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
            if (filePathCallback != null) { filePathCallback.onReceiveValue(null); filePathCallback = null; }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            CrashLogger.trace(this, "VPN result=" + resultCode);
            if (resultCode == Activity.RESULT_OK) {
                updateZtStatus("VPN 已授权，正在连接厂内网络");
                startZtService();
            } else {
                updateZtStatus("未允许 VPN：仅厂内 WiFi 可用，重开 APP 可再授权");
                Toast.makeText(this, "未允许 VPN：其它 WiFi/流量下连不上厂内，重开 APP 可再次允许",
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (requestCode != REQ_FILE || filePathCallback == null) return;
        Uri[] results = null;
        if (resultCode == Activity.RESULT_OK) {
            if (data != null && data.getData() != null) {
                results = new Uri[]{data.getData()};
            } else if (cameraUri != null) {
                results = new Uri[]{cameraUri};
            }
        }
        filePathCallback.onReceiveValue(results);
        filePathCallback = null;
        cameraUri = null;
    }

    private void connect() {
        String lan = normalizeUrl(edtUrl.getText().toString());
        String wan = normalizeUrl(edtWan.getText().toString());
        if ((!TextUtils.isEmpty(lan) && !validUrl(lan))
                || (!TextUtils.isEmpty(wan) && !validUrl(wan))) {
            Toast.makeText(this, R.string.invalid_url, Toast.LENGTH_SHORT).show();
            return;
        }
        if (TextUtils.isEmpty(lan) && TextUtils.isEmpty(wan)) {
            Toast.makeText(this, "请至少填写一个服务器地址", Toast.LENGTH_SHORT).show();
            return;
        }
        getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(KEY_URL, lan)
                .putString(KEY_URL_WAN, wan)
                .remove(KEY_URL_ACTIVE)
                .apply();
        pickAndLoad();
    }

    /**
     * 按「上次连通的地址 -> 厂内 WiFi 地址 -> 外网/移动数据地址」顺序探测，
     * 选第一个能连通的加载。这样 WiFi 与移动数据切换时无需手动改地址。
     */
    private void pickAndLoad() {
        final List<String> candidates = new ArrayList<>();
        addCandidate(candidates, getActiveUrl());
        addCandidate(candidates, getSavedUrl());
        addCandidate(candidates, getSavedWanUrl());
        if (candidates.isEmpty()) { showSetup(); return; }

        Toast.makeText(this, "正在连接服务器…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String ok = null;
            for (String c : candidates) {
                ok = probe(c);
                if (ok != null) break;
            }
            final String chosen = ok;
            runOnUiThread(() -> {
                if (chosen != null) {
                    saveActive(chosen);
                    updateZtStatus(chosen.startsWith("http://10.174")
                            ? "已通过安全网络连上厂内服务器"
                            : "厂内 WiFi 直连成功（其它网络需 ZeroTier 后台授权）");
                    load(chosen);
                } else {
                    updateZtStatus("服务器连不上：厂内查电脑服务/WiFi；其它网络需 VPN 授权 + ZeroTier 后台 Auth");
                    Toast.makeText(MainActivity.this,
                            "服务器连不上：请确认电脑服务在运行、VPN 已授权，或点『设置』检查地址",
                            Toast.LENGTH_LONG).show();
                    load(candidates.get(0)); // 保留明确的网络错误页，便于自查
                }
            });
        }, "qms-probe").start();
    }

    private void addCandidate(List<String> list, String url) {
        String u = normalizeUrl(url);
        if (!TextUtils.isEmpty(u) && validUrl(u) && !list.contains(u)) list.add(u);
    }

    /** 轻量探测：GET /api/app/version，2.5 秒超时；服务端有任何 HTTP 响应即视为可达 */
    private String probe(String base) {
        if (TextUtils.isEmpty(base)) return null;
        HttpURLConnection c = null;
        try {
            URL u = new URL(base + "/api/app/version");
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(2500);
            c.setReadTimeout(2500);
            c.setRequestMethod("GET");
            c.setUseCaches(false);
            int code = c.getResponseCode();
            if (code > 0 && code < 500) return base;
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
        return null;
    }

    private String normalizeUrl(String s) {
        String u = s == null ? "" : s.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    private boolean validUrl(String u) {
        return u.startsWith("http://") || u.startsWith("https://");
    }

    private void load(String url) {
        web.setVisibility(View.VISIBLE);
        setupScroll.setVisibility(View.GONE);
        web.loadUrl(url);
        // 每次进入应用异步检查更新，失败静默降级，不阻塞页面加载；候选地址依次尝试
        try {
            java.util.List<String> urls = new java.util.ArrayList<>();
            addCandidate(urls, url);
            addCandidate(urls, getSavedUrl());
            addCandidate(urls, getSavedWanUrl());
            UpdateManager.check(this, urls.toArray(new String[0]));
        } catch (Throwable ignored) { UpdateManager.check(this, url); }
    }

    private void showSetup() {
        web.setVisibility(View.GONE);
        setupScroll.setVisibility(View.VISIBLE);
        edtUrl.setText(getSavedUrl());
        edtWan.setText(getSavedWanUrl());
    }

    /** 读取字体缩放百分比（默认 100=标准） */
    private int getFontScale() {
        return getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(KEY_FONT_SCALE, 100);
    }

    /** 设置字体缩放：即时生效 + 持久化，下次启动自动应用 */
    private void setFontScale(int scale) {
        getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putInt(KEY_FONT_SCALE, scale).apply();
        try { web.getSettings().setTextZoom(scale); } catch (Throwable ignored) {}
        String label = scale == 85 ? "小" : scale == 100 ? "标准" : scale == 115 ? "大" : "特大";
        Toast.makeText(this, "字体已设为：" + label, Toast.LENGTH_SHORT).show();
    }

    /** 刷新字体按钮选中态（点选后高亮当前档位） */
    private void refreshFontButtons(LinearLayout row, int[] scales) {
        if (row == null) return;
        int cur = getFontScale();
        for (int i = 0; i < row.getChildCount() && i < scales.length; i++) {
            android.widget.Button fb = (android.widget.Button) row.getChildAt(i);
            boolean active = (scales[i] == cur);
            fb.setTextColor(active ? 0xFFFFFFFF : 0xFF0052D9);
            fb.setBackgroundColor(active ? 0xFF0052D9 : 0xFFE8F0FF);
        }
    }

    /** 圆角卡片容器（白色/浅色背景 + 内边距 + 底部间距） */
    private LinearLayout card(int bg, int padDp) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(dp(12));
        c.setBackground(gd);
        c.setPadding(dp(padDp), dp(padDp), dp(padDp), dp(padDp));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        c.setLayoutParams(lp);
        return c;
    }

    /** 分区小标题（蓝色加粗） */
    private android.widget.TextView sectionLabel(String text) {
        android.widget.TextView t = new android.widget.TextView(this);
        t.setText(text);
        t.setTextSize(13);
        t.setTextColor(0xFF0052D9);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t.setPadding(dp(2), dp(4), 0, dp(8));
        return t;
    }

    /** APP 版本文本：从 PackageManager 动态读取，形如 v2.0.11 (16) */
    private String appVersionText() {
        try {
            android.content.pm.PackageInfo pi = getPackageManager()
                    .getPackageInfo(getPackageName(), 0);
            return "v" + pi.versionName + " (" + pi.versionCode + ")";
        } catch (Throwable t) {
            return "v2.0.11 (16)";
        }
    }

    private String getSavedUrl() {
        String saved = getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_URL, "");
        if (!TextUtils.isEmpty(saved)) return saved;
        // 厂内 WiFi 地址同样预置：卸载重装后无需手动填写，任何情况下都能直连录入
        return "http://192.168.1.227:8765";
    }

    private String getSavedWanUrl() {
        String saved = getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_URL_WAN, "");
        if (!TextUtils.isEmpty(saved)) return saved;
        // 已内置 ZeroTier：默认预置厂内 ZT 地址，用户无需手动填写
        return "http://10.174.112.156:8765";
    }

    private String getActiveUrl() {
        return getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_URL_ACTIVE, "");
    }

    private void saveActive(String url) {
        getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(KEY_URL_ACTIVE, url).apply();
    }

    @Override
    public void onBackPressed() {
        if (web.getVisibility() == View.VISIBLE && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
