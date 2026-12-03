package com.f1uke76.teleprompter;

import android.content.Intent;

import org.json.JSONObject;

/**
 * 应用内唯一的调试入口（调试规范要求：功能、按键、页面、提示都可直接调用或读取状态）。
 *
 * 三条通道，效果完全等价：
 * 1) 调试页上的按钮（关于软件连点五次进入）
 * 2) 外部 Intent：adb shell am start -n <pkg>/.MainActivity --es action auto
 * 3) 页面内代码调用 {@link Host#call(String, JSONObject)}
 *
 * 每个 action 都会写日志，返回值即是结果文本，界面只显示简短提示。
 */
public final class DebugApi {

    public static final String EXTRA_ACTION = "action";
    public static final String EXTRA_ARGS = "args";

    /** 由 MainActivity 实现，调试通道只依赖这几个方法。 */
    public interface Host {
        /** 当前所有可读状态（模式、位置、速度、字号、按键绑定、引擎状态…） */
        JSONObject state() throws Exception;

        /** 执行一个动作，返回简短结果；未知动作抛异常 */
        String call(String action, JSONObject args) throws Exception;

        /** 模拟一个物理按键（翻页器/音量键），用于测试绑定 */
        boolean key(int keyCode);

        /** 全部可调用动作名，调试页按此生成按钮 */
        String[] actionList();

        /** 打开某个页面：settings / about / debug / close，返回是否成功 */
        void page(String page);
    }

    private DebugApi() { }

    /** 解析外部 Intent → 执行；返回结果文本或 null（不是调试 Intent） */
    public static String handleIntent(Intent it, Host host) {
        if (it == null) return null;
        String action = it.getStringExtra(EXTRA_ACTION);
        if (action == null || action.trim().isEmpty()) return null;
        JSONObject args = null;
        String raw = it.getStringExtra(EXTRA_ARGS);
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                args = new JSONObject(raw);
            } catch (Exception e) {
                Logger.w("debug", "args 不是 JSON：" + raw);
            }
        }
        if (args == null) args = new JSONObject();
        /* 也支持直接传数值 extra：adb 里 JSON 引号常被 shell 吞掉，
           --ef x 55 --ei times 10 这种写法更可靠 */
        try {
            for (String k : new String[]{"x", "y", "value", "times", "gap", "chars"}) {
                if (it.hasExtra(k)) args.put(k, (double) it.getFloatExtra(k, it.getIntExtra(k, 0)));
            }
        } catch (Exception ignored) {
        }
        try {
            String r = host.call(action.trim(), args);
            Logger.i("debug", "intent " + action + " -> " + r);
            return r;
        } catch (Exception e) {
            Logger.e("debug", "intent " + action + " 失败", e);
            return "失败：" + e.getMessage();
        }
    }

    /** 统一的状态文本，供调试页展示 / 复制 */
    public static String stateText(Host host) {
        try {
            return host.state().toString(2);
        } catch (Exception e) {
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
    }
}
