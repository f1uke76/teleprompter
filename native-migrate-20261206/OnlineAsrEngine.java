package com.f1uke76.teleprompter;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.util.ArrayList;

/**
 * 在线跟读：系统 SpeechRecognizer（中文连续识别）。
 *
 * 与离线 Vosk 的差别：不占内存、识别更准，但依赖系统语音服务；
 * 部分无 Google 服务的机型不可用，此时按钮置灰，引导用离线跟读。
 *
 * 系统识别器是「一次一句」的，结果/错误后必须重启，这里统一做节流重启，
 * 避免权限或占用类错误导致的重启死循环。
 */
public class OnlineAsrEngine {

    public interface Callback {
        void onStatus(String s);
        void onPartial(String text);
        void onFinal(String text);
        void onError(String msg);
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SpeechRecognizer sr;
    private Callback cb;
    private Context ctx;
    private boolean running;
    private int softErrors;

    private final Runnable restartTask = new Runnable() {
        public void run() {
            if (!running) return;
            listen();
        }
    };

    public static boolean available(Context c) {
        try {
            return SpeechRecognizer.isRecognitionAvailable(c);
        } catch (Throwable t) {
            return false;
        }
    }

    public void start(Context c, Callback callback) {
        if (running) return;
        ctx = c.getApplicationContext();
        cb = callback;
        running = true;
        softErrors = 0;
        Logger.i("online", "start");
        ensureRecognizer();
        if (sr == null) {
            running = false;
            err("当前设备不支持在线识别");
            return;
        }
        postStatus("在线识别启动…");
        listen();
    }

    private void ensureRecognizer() {
        if (sr != null) return;
        try {
            sr = SpeechRecognizer.createSpeechRecognizer(ctx);
            sr.setRecognitionListener(listener);
        } catch (Throwable t) {
            Logger.e("online", "create 失败", t);
            sr = null;
        }
    }

    private void listen() {
        if (!running) return;
        if (sr == null) {
            ensureRecognizer();
            if (sr == null) { err("在线识别不可用"); return; }
        }
        try {
            sr.startListening(buildIntent());
        } catch (Throwable t) {
            Logger.e("online", "startListening 失败", t);
            err("在线识别启动失败");
        }
    }

    private Intent buildIntent() {
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN");
        i.putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, "zh-CN");
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.getPackageName());
        /*
         * 静音判定字段很多引擎会忽略，但支持的引擎会照做：
         * 原来 900ms 太短，句中稍微一顿就被判「这句完了」→ 提前 final → 立刻重启，
         * 重启那几百毫秒里说的话全丢。跟读场景不急出 final，放宽到 1500ms。
         */
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500);
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500);
        /* 明确要在线识别：部分 ROM 装不到在线服务会静默退成本地，那套本地引擎出字很慢 */
        i.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false);
        return i;
    }

    private void scheduleRestart(long delay) {
        ui.removeCallbacks(restartTask);
        ui.postDelayed(restartTask, delay);
    }

    private final RecognitionListener listener = new RecognitionListener() {
        public void onReadyForSpeech(Bundle params) {
            postStatus("请开始朗读");
        }

        public void onBeginningOfSpeech() {
            softErrors = 0;
        }

        public void onRmsChanged(float rmsdB) { }

        public void onBufferReceived(byte[] buffer) { }

        public void onEndOfSpeech() {
            postStatus("识别中…");
        }

        public void onError(int code) {
            if (!running) return;
            String name = errName(code);
            Logger.w("online", "onError " + code + " " + name);
            if (code == SpeechRecognizer.ERROR_NO_MATCH
                    || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                // 正常静音，静默重启（压到 120ms，减少空窗丢字）
                scheduleRestart(120);
                return;
            }
            if (code == SpeechRecognizer.ERROR_CLIENT
                    || code == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                // 客户端/占用类错误：重建识别器并退避重试，连续失败则放弃（否则会无限重启）
                softErrors++;
                if (softErrors >= 5) {
                    err("在线识别无法启动（" + name + "）");
                    return;
                }
                destroyRecognizer();
                scheduleRestart(300L * softErrors);
                return;
            }
            if (code == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                err("没给麦克风权限");
                return;
            }
            softErrors++;
            if (softErrors >= 6) {
                err("在线识别不可用（" + name + "）");
                return;
            }
            postStatus("识别中断，" + name);
            scheduleRestart(600L + 300L * softErrors);
        }

        public void onResults(Bundle results) {
            if (!running) return;
            String t = best(results);
            if (t != null && t.length() > 0 && cb != null) cb.onFinal(t);
            /* 立刻重启：原来留 80ms 空窗，这期间说的话直接丢；连续跟读最怕这个 */
            scheduleRestart(0);
        }

        public void onPartialResults(Bundle partial) {
            if (!running) return;
            String t = best(partial);
            if (t != null && t.length() > 0 && cb != null) cb.onPartial(t);
        }

        public void onEvent(int type, Bundle params) { }
    };

    private String best(Bundle b) {
        if (b == null) return null;
        ArrayList<String> list = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (list == null || list.isEmpty()) return null;
        return list.get(0);
    }

    public void stop() {
        running = false;
        ui.removeCallbacks(restartTask);
        Logger.i("online", "stop");
        destroyRecognizer();
    }

    private void destroyRecognizer() {
        final SpeechRecognizer s = sr;
        sr = null;
        if (s == null) return;
        try {
            s.cancel();
        } catch (Throwable ignored) { }
        try {
            s.destroy();
        } catch (Throwable ignored) { }
    }

    public void close() {
        stop();
    }

    private void postStatus(final String s) {
        if (cb == null) return;
        ui.post(new Runnable() {
            public void run() {
                if (cb != null && running) cb.onStatus(s);
            }
        });
    }

    private void err(final String s) {
        running = false;
        ui.removeCallbacks(restartTask);
        Logger.e("online", s);
        ui.post(new Runnable() {
            public void run() {
                if (cb != null) cb.onError(s);
            }
        });
    }

    public static String errName(int code) {
        switch (code) {
            case SpeechRecognizer.ERROR_AUDIO: return "音频错误";
            case SpeechRecognizer.ERROR_CLIENT: return "客户端错误";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS: return "无权限";
            case SpeechRecognizer.ERROR_NETWORK: return "网络错误";
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT: return "网络超时";
            case SpeechRecognizer.ERROR_NO_MATCH: return "没听清";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY: return "识别器忙";
            case SpeechRecognizer.ERROR_SERVER: return "服务错误";
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT: return "没检测到说话";
            default: return "错误 " + code;
        }
    }
}
