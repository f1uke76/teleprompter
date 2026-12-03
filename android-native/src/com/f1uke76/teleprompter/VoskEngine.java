package com.f1uke76.teleprompter;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;
import org.vosk.LibVosk;
import org.vosk.LogLevel;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Vosk 离线流式识别：AudioRecord(16k/mono/16bit) → Recognizer。
 * 模型随 APK 打包在 assets/vosk-cn.zip，首次使用时解压到 filesDir（约 60MB）。
 */
public class VoskEngine {

    public interface Callback {
        void onStatus(String s);
        void onPartial(String text);
        void onFinal(String text);
        void onError(String msg);
    }

    private static final String ASSET_ZIP = "vosk-cn.zip";
    private static final String DIR = "vosk-model";
    private static final int RATE = 16000;

    private Model model;
    private Recognizer rec;
    private AudioRecord ar;
    private Thread thread;
    private volatile boolean running;
    private Callback cb;
    private final Handler ui = new Handler(Looper.getMainLooper());

    public static String dir(Context c) { return new File(c.getFilesDir(), DIR).getAbsolutePath(); }

    public static boolean ready(Context c) {
        return new File(c.getFilesDir(), DIR + "/am/final.mdl").exists();
    }

    /** 把 assets 里的模型 zip 解压到 filesDir/vosk-model（跳过 zip 顶层目录） */
    public static void extract(Context c) throws IOException {
        File root = new File(c.getFilesDir(), DIR);
        if (ready(c)) return;
        InputStream is = c.getAssets().open(ASSET_ZIP);
        ZipInputStream zis = new ZipInputStream(is);
        byte[] buf = new byte[64 * 1024];
        ZipEntry e;
        while ((e = zis.getNextEntry()) != null) {
            String name = e.getName();
            int slash = name.indexOf('/');
            if (slash < 0) continue;                  // 顶层目录本身
            String rel = name.substring(slash + 1);
            if (rel.isEmpty()) continue;
            File out = new File(root, rel);
            if (e.isDirectory()) {
                out.mkdirs();
                continue;
            }
            out.getParentFile().mkdirs();
            FileOutputStream fos = new FileOutputStream(out);
            int n;
            while ((n = zis.read(buf)) > 0) fos.write(buf, 0, n);
            fos.close();
        }
        zis.close();
    }

    public void start(final Context ctx, final Callback callback) {
        if (running) return;
        cb = callback;
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    LibVosk.setLogLevel(LogLevel.WARNINGS);
                    post("加载语音模型…");
                    model = new Model(dir(ctx));
                    rec = new Recognizer(model, (float) RATE);
                    int minBuf = AudioRecord.getMinBufferSize(RATE,
                            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                    int bufBytes = Math.max(minBuf, 8192);
                    ar = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
                            RATE, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, bufBytes);
                    if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                        err("麦克风初始化失败（被占用或没给权限）");
                        return;
                    }
                    ar.startRecording();
                    post("识别中…");
                    short[] buf = new short[3200];
                    while (running) {
                        int n = ar.read(buf, 0, buf.length);
                        if (n <= 0) continue;
                        if (rec.acceptWaveForm(buf, n)) {
                            final String t = textOf(rec.getResult());
                            if (t != null && t.length() > 0) ui.post(new Runnable() {
                                public void run() { if (cb != null) cb.onFinal(t); }
                            });
                        } else {
                            final String t = textOf(rec.getPartialResult());
                            if (t != null && t.length() > 0) ui.post(new Runnable() {
                                public void run() { if (cb != null) cb.onPartial(t); }
                            });
                        }
                    }
                } catch (Throwable ex) {
                    err("识别启动失败：" + ex.getMessage());
                } finally {
                    release();
                }
            }
        }, "vosk");
        thread.start();
    }

    public void stop() {
        running = false;
        try { if (ar != null) ar.stop(); } catch (Throwable ignored) { }
        Thread t = thread;
        thread = null;
        if (t != null) t.interrupt();
    }

    public void close() {
        stop();
        release();
    }

    private synchronized void release() {
        try { if (ar != null) { ar.release(); ar = null; } } catch (Throwable ignored) { }
        try { if (rec != null) { rec.close(); rec = null; } } catch (Throwable ignored) { }
        try { if (model != null) { model.close(); model = null; } } catch (Throwable ignored) { }
    }

    private static String textOf(String json) {
        if (json == null) return null;
        try {
            JSONObject o = new JSONObject(json);
            return o.optString("text", "");
        } catch (Exception e) {
            return null;
        }
    }

    private void post(final String s) {
        ui.post(new Runnable() {
            public void run() { if (cb != null) cb.onStatus(s); }
        });
    }

    private void err(final String s) {
        running = false;
        ui.post(new Runnable() {
            public void run() { if (cb != null) cb.onError(s); }
        });
    }
}
