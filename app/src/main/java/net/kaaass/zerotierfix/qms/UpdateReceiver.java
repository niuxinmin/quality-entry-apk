package net.kaaass.zerotierfix.qms;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;

import java.io.File;

/** 处理安装结果回调与"本应用已被替换"广播，安装成功后启动更新后的版本。 */
public class UpdateReceiver extends BroadcastReceiver {

    static final String ACTION_INSTALL_RESULT = "com.quality.qms.INSTALL_RESULT";
    static final String EXTRA_VERSION = "version";

    @Override
    public void onReceive(Context c, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            clearState(c);
            launch(c);
            return;
        }
        if (!ACTION_INSTALL_RESULT.equals(action)) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_SUCCESS) {
            clearState(c);
            launch(c);
        } else {
            SharedPreferences sp = c.getSharedPreferences(UpdateManager.PREF, Context.MODE_PRIVATE);
            sp.edit().putString("state", "install_failed").apply();
        }
    }

    private void clearState(Context c) {
        SharedPreferences sp = c.getSharedPreferences(UpdateManager.PREF, Context.MODE_PRIVATE);
        sp.edit().putInt("fail_count", 0).putString("state", "updated").apply();
        File apk = new File(UpdateManager.updateDir(c), UpdateManager.APK_NAME);
        if (apk.exists() && !apk.delete()) { /* 下次启动再清理 */ }
    }

    private void launch(Context c) {
        try {
            Intent i = new Intent(c, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            c.startActivity(i);
        } catch (Exception ignored) {
            // 部分系统限制后台启动 Activity，系统安装界面的"打开"按钮可作为兜底
        }
    }
}
