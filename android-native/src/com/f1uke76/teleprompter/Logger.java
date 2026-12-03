package com.f1uke76.teleprompter;

import android.content.Context;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedList;
import java.util.Locale;

/**
 * 统一日志：内存环形 400 条 + 落盘 files/debug/tp.log（超过 400KB 自动重建）。
 *
 * 约定（调试规范）：故障与调试信息只写日志，界面只给简短提示。
 */
public final class Logger {

    private static final int MEM_MAX = 400;
    private static final long FILE_MAX = 400 * 1024;
    private static final SimpleDateFormat TS =
            new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private static final LinkedList<String> MEM = new LinkedList<>();
    private static File logFile;
    private static boolean inited;

    private Logger() { }

    public static synchronized void init(Context c) {
        if (inited) return;
        inited = true;
        File dir = new File(c.getFilesDir(), "debug");
        if (!dir.exists()) dir.mkdirs();
        logFile = new File(dir, "tp.log");
        if (logFile.length() > FILE_MAX) logFile.delete();
        i("app", "===== start =====");
        i("app", "sdk=" + android.os.Build.VERSION.SDK_INT
                + " " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL);
    }

    public static void d(String tag, String msg) { write("D", tag, msg, true); }

    public static void i(String tag, String msg) { write("I", tag, msg, true); }

    public static void w(String tag, String msg) { write("W", tag, msg, true); }

    public static void e(String tag, String msg) { write("E", tag, msg, true); }

    public static void e(String tag, String msg, Throwable t) {
        write("E", tag, msg + " | " + (t == null ? "null" : t.getClass().getSimpleName() + ": " + t.getMessage()), true);
    }

    /** 高频流水（逐条识别结果）：只进内存环形缓冲，不落盘，避免刷爆日志文件 */
    public static void v(String tag, String msg) { write("V", tag, msg, false); }

    private static synchronized void write(String lv, String tag, String msg, boolean toFile) {
        String line = TS.format(new Date()) + " " + lv + "/" + tag + " " + msg;
        MEM.addLast(line);
        while (MEM.size() > MEM_MAX) MEM.removeFirst();
        /* 同时输出到 logcat（adb 可直接抓，release 包也能取到，不受 run-as 限制） */
        try {
            int p = "VDIWE".indexOf(lv);
            android.util.Log.println(p < 0 ? android.util.Log.DEBUG : p, "TP/" + tag, msg);
        } catch (Throwable ignored) {
        }
        if (!toFile || logFile == null) return;
        FileWriter w = null;
        try {
            w = new FileWriter(logFile, true);
            w.write(line);
            w.write('\n');
        } catch (IOException ignored) {
        } finally {
            if (w != null) try { w.close(); } catch (IOException ignored) { }
        }
    }

    /** 最近 n 条（新的在后） */
    public static synchronized String tail(int n) {
        ArrayList<String> all = new ArrayList<>(MEM);
        int from = Math.max(0, all.size() - n);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < all.size(); i++) {
            sb.append(all.get(i)).append('\n');
        }
        if (sb.length() == 0) sb.append("（暂无日志）\n");
        return sb.toString();
    }

    public static synchronized void clear() {
        MEM.clear();
        if (logFile != null) logFile.delete();
        i("log", "cleared");
    }

    public static File file() { return logFile; }

    public static synchronized int count() { return MEM.size(); }
}
