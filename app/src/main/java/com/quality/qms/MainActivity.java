package com.quality.qms;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.TextUtils;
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
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final String PREF = "qms_pref";
    private static final String KEY_URL = "server_url";
    private static final int REQ_FILE = 1001;

    private WebView web;
    private LinearLayout setupPanel;
    private EditText edtUrl;
    private ValueCallback<Uri[]> filePathCallback;
    private Uri cameraUri;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        web = new WebView(this);
        configureWebView(web);

        setupPanel = new LinearLayout(this);
        setupPanel.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(24);
        setupPanel.setPadding(pad, pad, pad, pad);

        android.widget.TextView tip = new android.widget.TextView(this);
        tip.setText("品质数据录入系统\n\n首次使用，请输入厂内服务器地址。\n地址只保存在本手机，数据仍存在厂内电脑。");
        tip.setTextSize(16);
        tip.setPadding(0, 0, 0, dp(24));
        setupPanel.addView(tip);

        edtUrl = new EditText(this);
        edtUrl.setHint(getString(R.string.hint_example));
        edtUrl.setSingleLine(true);
        edtUrl.setTextSize(15);
        edtUrl.setPadding(dp(12), dp(12), dp(12), dp(12));
        setupPanel.addView(edtUrl);

        Button btn = new Button(this);
        btn.setText(R.string.btn_connect);
        btn.setTextSize(16);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.topMargin = dp(16);
        btn.setLayoutParams(bp);
        btn.setOnClickListener(v -> connect());
        setupPanel.addView(btn);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(buildToolbar());
        root.addView(web, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(setupPanel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        String url = getSavedUrl();
        if (TextUtils.isEmpty(url)) {
            showSetup();
        } else {
            edtUrl.setText(url);
            load(url);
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
        reload.setOnClickListener(v -> web.reload());
        bar.addView(reload);

        Button setting = toolbarBtn("设置");
        setting.setOnClickListener(v -> showSetup());
        bar.addView(setting);
        return bar;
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
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUserAgentString(s.getUserAgentString() + " QMSAndroid/1.0");
        CookieManager.getInstance().setAcceptCookie(true);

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
            public void onPageFinished(WebView view, String url) {
                setTitle("品质录入系统");
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView webView,
                                             ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                filePathCallback = callback;
                openFileChooser();
                return true;
            }
        });
    }

    private void openFileChooser() {
        Intent camera = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        if (camera.resolveActivity(getPackageManager()) != null) {
            try {
                File dir = new File(getCacheDir(), "camera");
                if (!dir.exists()) dir.mkdirs();
                String name = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date()) + ".jpg";
                File photo = new File(dir, name);
                cameraUri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", photo);
                camera.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri);
                camera.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception e) {
                cameraUri = null;
            }
        }

        Intent gallery = new Intent(Intent.ACTION_GET_CONTENT);
        gallery.setType("*/*");
        gallery.addCategory(Intent.CATEGORY_OPENABLE);

        Intent[] intents = cameraUri != null
                ? new Intent[]{camera, gallery} : new Intent[]{gallery};
        Intent chooser = Intent.createChooser(intents[intents.length - 1], "选择照片或文件");
        if (intents.length > 1) {
            chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{intents[0]});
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
        String url = edtUrl.getText().toString().trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, R.string.invalid_url, Toast.LENGTH_SHORT).show();
            return;
        }
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY_URL, url).apply();
        load(url);
    }

    private void load(String url) {
        web.setVisibility(View.VISIBLE);
        setupPanel.setVisibility(View.GONE);
        web.loadUrl(url);
    }

    private void showSetup() {
        web.setVisibility(View.GONE);
        setupPanel.setVisibility(View.VISIBLE);
        String url = getSavedUrl();
        if (!TextUtils.isEmpty(url)) edtUrl.setText(url);
    }

    private String getSavedUrl() {
        return getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_URL, "");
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
