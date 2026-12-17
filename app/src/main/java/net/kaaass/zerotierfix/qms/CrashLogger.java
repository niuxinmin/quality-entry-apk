package net.kaaass.zerotierfix.qms;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.BufferedReader;
import java.io.FileReader;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 现场诊断：把未捕获异常与启动阶段记录写到应用私有外部目录，
 * 并在下次打开时由 MainActivity 直接显示出来，便于截图排查。
 * 路径：Android/data/com.quality.qms/files/crash.txt、trace.txt
 * 该目录无需任何存储权限。
 */
public final class CrashLogger {

    private static final String TAG = "QmsCrash";

    private CrashLogger() {}

    private static File dir(Context c) {
        File d = c.getExternalFilesDir(null);
        return d != null ? d : c.getFilesDir();
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date());
    }

    public static void install(final Context ctx) {
        final Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, ex) -> {
            try {
                File f = new File(dir(ctx), "crash.txt");
                try (PrintWriter pw = new PrintWriter(new FileWriter(f, false))) {
                    pw.println("时间: " + stamp());
                    pw.println("设备: " + Build.MANUFACTURER + " " + Build.MODEL
                            + " / Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")");
                    pw.println("线程: " + thread.getName());
                    pw.println();
                    ex.printStackTrace(pw);
                    Throwable cause = ex.getCause();
                    while (cause != null) {
                        pw.println("\nCaused by:");
                        cause.printStackTrace(pw);
                        cause = cause.getCause();
                    }
                }
                trace(ctx, "CRASH: " + ex);
            } catch (Throwable ignored) {
            }
            if (old != null) {
                old.uncaughtException(thread, ex);
            }
        });
    }

    /** 追加一条启动阶段记录，便于判断崩在哪一步 */
    public static void trace(Context ctx, String msg) {
        try {
            File f = new File(dir(ctx), "trace.txt");
            try (FileWriter w = new FileWriter(f, true)) {
                w.write(stamp() + "  " + msg + "\n");
            }
        } catch (Throwable t) {
            Log.w(TAG, "trace failed", t);
        }
    }

    /** 读取上次崩溃堆栈（限长，便于界面显示） */
    public static String lastCrash(Context ctx) {
        File f = new File(dir(ctx), "crash.txt");
        if (!f.exists()) return null;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            StringBuilder sb = new StringBuilder();
            String line;
            int n = 0;
            while ((line = r.readLine()) != null && n < 120) {
                sb.append(line).append('\n');
                n++;
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    public static void clearCrash(Context ctx) {
        try {
            File f = new File(dir(ctx), "crash.txt");
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {
        }
    }
}
