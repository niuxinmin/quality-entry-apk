package net.kaaass.zerotierfix.qms;

import android.app.Activity;
import android.content.Intent;
import android.net.VpnService;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import net.kaaass.zerotierfix.R;
import net.kaaass.zerotierfix.service.ZeroTierOneService;
import net.kaaass.zerotierfix.util.NetworkIdUtils;

/**
 * 启动引导页：请求 VPN 授权 -> 加入预置 ZeroTier 网络 -> 启动 VPN 服务 ->
 * 进入 QMS WebView 界面。
 *
 * Android 规定 VpnService 首次连接必须由用户点"允许"，无法静默，这是系统安全机制。
 * 之后再次打开会记住授权，可直接连接。
 */
public class ZtLaunchActivity extends Activity {

    private static final String TAG = "QmsZtLaunch";

    /** 厂内 ZeroTier 网络 ID（16 位十六进制） */
    private static final String ZT_NETWORK_ID = "3b19b3a7168079d5";

    private static final int REQ_VPN = 2001;

    private TextView statusText;
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        int pad = dp(32);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("品质录入系统");
        title.setTextSize(20);
        title.setGravity(Gravity.CENTER);
        title.setTextColor(0xFF0052D9);
        root.addView(title);

        statusText = new TextView(this);
        statusText.setText("正在准备安全连接…");
        statusText.setTextSize(14);
        statusText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tp.topMargin = dp(20);
        statusText.setLayoutParams(tp);
        root.addView(statusText);

        ProgressBar bar = new ProgressBar(this);
        bar.setIndeterminate(true);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bp.topMargin = dp(16);
        bar.setLayoutParams(bp);
        root.addView(bar);

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        startZt();
    }

    /** 请求 VPN 授权并启动 ZeroTier 服务 */
    private void startZt() {
        Intent prepare;
        try {
            prepare = VpnService.prepare(this);
        } catch (Throwable t) {
            Log.w(TAG, "VpnService.prepare failed", t);
            enterQms();
            return;
        }
        if (prepare != null) {
            // 首次使用，需要用户点"允许"
            statusText.setText("首次使用需要允许 VPN 连接，请在弹窗中点\"确定\"");
            try {
                startActivityForResult(prepare, REQ_VPN);
            } catch (Exception e) {
                Log.w(TAG, "start VPN prepare failed", e);
                enterQms();
            }
        } else {
            // 已授权，直接连接
            statusText.setText("正在连接厂内网络…");
            connectNetwork();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                statusText.setText("正在连接厂内网络…");
                connectNetwork();
            } else {
                Toast.makeText(this, "未授权 VPN，将使用厂内 WiFi 地址", Toast.LENGTH_SHORT).show();
                enterQms();
            }
        }
    }

    /** 启动 ZT 服务并加入网络，延迟片刻让 VPN 隧道建立 */
    private void connectNetwork() {
        try {
            long netId = NetworkIdUtils.hexStringToLong(ZT_NETWORK_ID);
            Intent intent = new Intent(this, ZeroTierOneService.class);
            intent.putExtra(ZeroTierOneService.ZT1_NETWORK_ID, netId);
            startService(intent);
        } catch (Exception e) {
            Log.w(TAG, "start ZT service failed", e);
        }
        // 给隧道建立一点时间，同时不阻塞进入主界面（主界面自身会探测可用地址）
        statusText.setText("已发起连接，正在进入…");
        handler.postDelayed(this::enterQms, 1500);
    }

    private void enterQms() {
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        startActivity(i);
        finish();
        overridePendingTransition(0, 0);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
