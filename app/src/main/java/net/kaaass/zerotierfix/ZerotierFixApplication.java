package net.kaaass.zerotierfix;

import android.util.Log;

import androidx.multidex.MultiDexApplication;

import net.kaaass.zerotierfix.model.DaoMaster;
import net.kaaass.zerotierfix.model.DaoSession;
import net.kaaass.zerotierfix.model.ZTOpenHelper;
import net.kaaass.zerotierfix.qms.CrashLogger;

/**
 * 主程序入口
 *
 * @author kaaass
 */
public class ZerotierFixApplication extends MultiDexApplication {
    private DaoSession mDaoSession;

    public void onCreate() {
        super.onCreate();
        // 崩溃日志必须最先安装，否则 Application 内异常无处可查
        CrashLogger.install(this);
        Log.i("Application", "Starting Application");
        CrashLogger.trace(this, "Application.onCreate");
        // 创建 DAO 会话：ZeroTier 配置库失败也不能拖垮录入界面
        try {
            this.mDaoSession = new DaoMaster(
                    new ZTOpenHelper(this, "ztfixdb", null)
                            .getWritableDatabase()
            ).newSession();
            CrashLogger.trace(this, "greenDAO OK");
        } catch (Throwable t) {
            Log.e("Application", "greenDAO init failed, ZT may be unavailable", t);
            CrashLogger.trace(this, "greenDAO FAILED: " + t);
        }
    }

    public DaoSession getDaoSession() {
        return this.mDaoSession;
    }
}
