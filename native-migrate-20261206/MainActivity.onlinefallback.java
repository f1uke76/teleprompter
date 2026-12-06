package com.f1uke76.teleprompter;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.Animation;
import android.view.animation.TranslateAnimation;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/**
 * 提词器 · 原生安卓版。
 *
 * 三种模式随时互切、互不复位：
 *   ▶ 自动滚动   —— 按 字/秒 匀速推进（标点也计字）
 *   🎤 在线跟读   —— 系统 SpeechRecognizer，识别到哪跟到哪
 *   🎧 离线跟读   —— 内置 Vosk 中文小模型，不联网
 *
 * 统一位置模型：所有模式只推进 TeleprompterView 的 posChar，观感完全一致。
 *
 * 调试规范：功能/按键/页面/提示都有 DebugApi 通道；关于软件连点五次进调试页，
 * 故障细节只写日志，界面只给简短提示。
 */
public class MainActivity extends Activity implements DebugApi.Host {

    private static final int REQ_FILE = 11;
    private static final int REQ_EXPORT = 12;
    private static final int REQ_IMPORT = 13;
    private static final int REQ_MIC = 14;

    private static final String MODE_IDLE = "idle";
    private static final String MODE_AUTO = "auto";
    private static final String MODE_ONLINE = "online";
    private static final String MODE_OFFLINE = "offline";

    private static final String[] FONT_NAMES = {
            "默认", "无衬线", "衬线", "等宽", "细体", "中黑"
    };
    private static final String[] FONT_FACES = {
            "sans-serif", "sans-serif", "serif", "monospace", "sans-serif-light", "sans-serif-medium"
    };

    private FrameLayout root;
    private LinearLayout mainCol, content, topRow;
    private FrameLayout stageBox;
    private TextView hud;                 // 提词区左上角参数卡
    private FrameLayout.LayoutParams hudBox;
    private ScrollView panelScroll;
    private TeleprompterView tv;
    private TextView status;
    private LinearLayout panel, debugPanel;
    private boolean landscape;
    private Button btnAuto, btnOnline, btnOffline;
    private SeekBar sbSpeed, sbSize, sbLh, sbAy, sbAx, sbSeekChars, sbVolStep;
    private TextView lbSize, lbLh, lbAy, lbAx;
    private EditText etCps, etSeekChars, etVolStep;
    private Spinner spFont;
    private CheckBox cbHl;
    private TextView tvAbout;
    private TextView tvState, tvLog;
    /* —— 调试页：语音识别实时观测（不经过讲稿匹配，只看引擎本身）—— */
    private TextView tvAsrLive, tvAsrStat;
    private boolean asrTestOn;
    private final StringBuilder asrLinesBuf = new StringBuilder();
    private long asrLastMs, asrTestStart, asrGapSum, asrGapMax;
    private long asrGapMin = Long.MAX_VALUE;
    private int asrCnt, asrCharSum;

    private VoskEngine vosk;
    private OnlineAsrEngine online;
    private Matcher matcher;
    private SharedPreferences sp;

    /* —— 识别结果帧节流（对齐网页版 v0.22 的 enqueueTranscript/processPending）——
       网页版把每次识别结果存进 pendingT，用 requestAnimationFrame 每帧只处理最新一条；
       原来 App 是每条 partial 立即同步喂给 matcher + setVoiceTarget，Vosk 每 100~300ms
       一条，条条立即驱动就会「一跳一跳」。这里用 Choreographer 做同一件事：一帧只处理
       最新一条，把高频抖动合并掉。调试模式 asrTestOn 不节流（要记录每一条原文）。 */
    private String pendingAsr;
    private boolean asrFrameScheduled;
    private final android.view.Choreographer.FrameCallback asrFrameCb =
            new android.view.Choreographer.FrameCallback() {
        @Override public void doFrame(long frameTimeNanos) {
            asrFrameScheduled = false;
            String t = pendingAsr;
            pendingAsr = null;
            if (t != null) consumeAsr(t);
        }
    };

    private String mode = MODE_IDLE;
    private String page = "main";
    private String lastAsr = "";
    private int lastAnchorSaveX = -1, lastAnchorSaveY = -1;
    private long lastAnchorLog;
    private final android.os.Handler uiHandler = new android.os.Handler(android.os.Looper.getMainLooper());

    private float sizeSp = 32f, lhVal = 1.45f, ayVal = 42f, axVal = 18f;
    private int fontIdx = 0;
    private float seekChars = 3f;        // 快进/快退字数（网页版 padTapChars，1~6 精度 0.05）
    private float volStep = 0.1f;        // 翻页器调速步长（网页版 padVolStep）
    private List<PadConfig.Bind> pad;
    private int aboutHits;
    private long aboutFirstHit;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Logger.init(this);
        sp = getSharedPreferences("tp", MODE_PRIVATE);
        pad = PadConfig.fromJson(sp.getString("pad", null));
        buildUi();
        // 必须在 setContentView 之后：DecorView 未挂到 Window 时 getInsetsController() 会 NPE
        applyFullscreen();
        applySettings();
        loadDemo();
        DebugApi.handleIntent(getIntent(), this);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        DebugApi.handleIntent(intent, this);
    }

    /* ==================== UI ==================== */

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0E1117"));

        /* 纵向骨架：顶栏 / 主体 / 底栏。设置栏在主体里，和提词器互相挤占，不叠加 */
        mainCol = new LinearLayout(this);
        mainCol.setOrientation(LinearLayout.VERTICAL);
        mainCol.setBackgroundColor(Color.parseColor("#0E1117"));
        root.addView(mainCol, new FrameLayout.LayoutParams(-1, -1));

        /* 顶栏：打开 / 粘贴 / 三模式 / 设置 */
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setBackgroundColor(Color.parseColor("#E6161A22"));
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setPadding(dip(6), dip(6), dip(6), dip(6));

        topRow.addView(btn("📂 打开", v -> openFile()));
        topRow.addView(btn("📋 粘贴", v -> pasteDialog()));
        btnAuto = btn("▶ 自动", v -> {
            if (MODE_AUTO.equals(mode)) setMode(MODE_IDLE); else setMode(MODE_AUTO);
        });
        topRow.addView(btnAuto);
        btnOnline = btn("🎤 在线", v -> {
            if (MODE_ONLINE.equals(mode)) setMode(MODE_IDLE); else setMode(MODE_ONLINE);
        });
        topRow.addView(btnOnline);
        btnOffline = btn("🎧 离线", v -> {
            if (MODE_OFFLINE.equals(mode)) setMode(MODE_IDLE); else setMode(MODE_OFFLINE);
        });
        topRow.addView(btnOffline);
        topRow.addView(btn("⚙ 设置", v -> togglePage("settings")));
        hs.addView(topRow);
        top.addView(hs);
        mainCol.addView(top, new LinearLayout.LayoutParams(-1, -2));

        /* 主体：横屏时左右分栏（设置栏在左），竖屏时上下分栏（设置栏在上） */
        content = new LinearLayout(this);
        tv = new TeleprompterView(this);
        tv.setListener(new TeleprompterView.Listener() {
            @Override public void onTick(float frac, int line, int lineCount) {
                paintStatus(frac, line, lineCount);
                /* 调试规范：锚点是核心功能，滚动的每个阶段都留可读状态（约每 0.5 秒一条） */
                long now = System.currentTimeMillis();
                if (now - lastAnchorLog > 500) {
                    lastAnchorLog = now;
                    Logger.d("anchor", tv.debugAnchor());
                }
            }
            @Override public void onAutoEnd() {
                mode = MODE_IDLE;
                paintModeButtons();
                paintStatus(1f, tv.getDoc().lines.size() - 1, tv.getDoc().lines.size());
                Logger.i("mode", "auto end");
            }
            @Override public void onTextSizeChanged(float v) {
                sizeSp = v;
                if (sbSize != null) sbSize.setProgress(Math.round(v - 20f));
                if (lbSize != null) lbSize.setText(String.format("%.0f sp", v));
                sp.edit().putFloat("size", v).apply();
                Logger.i("touch", "捏合字号=" + String.format("%.1f", v));
            }
            @Override public void onAnchorDragStart() {
                tip("拖动调整锚点");
                Logger.i("touch", "长按进入锚点拖动");
            }
            @Override public void onAnchorChanged(float x, float y) {
                axVal = x * 100f;
                ayVal = y * 100f;
                if (sbAx != null) sbAx.setProgress(Math.round(axVal) - 5);
                if (sbAy != null) sbAy.setProgress(Math.round(ayVal) - 10);
                if (lbAx != null) lbAx.setText(String.format("%.0f%%", axVal));
                if (lbAy != null) lbAy.setText(String.format("%.0f%%", ayVal));
                int ix = Math.round(axVal), iy = Math.round(ayVal);
                if (ix != lastAnchorSaveX || iy != lastAnchorSaveY) {
                    /* 拖动时按整百分点节流：每帧都写配置 + 写日志会把拖动拖卡 */
                    lastAnchorSaveX = ix; lastAnchorSaveY = iy;
                    sp.edit().putFloat("ax", axVal).putFloat("ay", ayVal).apply();
                    Logger.i("touch", "锚点 x=" + ix + "% y=" + iy + "%");
                }
            }
        });
        panel = buildPanel();
        panel.setVisibility(View.GONE);
        content.addView(panel);

        /* 提词区：正文 + 左上角参数卡（只显示速度/快进字数/调速步长/翻页器绑定） */
        stageBox = new FrameLayout(this);
        stageBox.setBackgroundColor(Color.parseColor("#0E1117"));
        stageBox.addView(tv, new FrameLayout.LayoutParams(-1, -1));
        hud = new TextView(this);
        hud.setTextColor(Color.parseColor("#CFD6E4"));
        hud.setTextSize(10.5f);
        hud.setLineSpacing(dip(1), 1f);
        hud.setPadding(dip(9), dip(6), dip(9), dip(7));
        GradientDrawable hudBg = new GradientDrawable();
        hudBg.setColor(Color.parseColor("#B3000000"));
        hudBg.setCornerRadius(dip(7));
        hudBg.setStroke(dip(1), Color.parseColor("#2A3242"));
        hud.setBackground(hudBg);
        hud.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.62f));
        hudBox = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        hudBox.leftMargin = dip(10);
        hudBox.topMargin = dip(8);
        stageBox.addView(hud, hudBox);
        content.addView(stageBox, new LinearLayout.LayoutParams(0, -1, 1f));
        mainCol.addView(content, new LinearLayout.LayoutParams(-1, 0, 1f));

        /* 底栏 */
        status = new TextView(this);
        status.setTextColor(Color.parseColor("#AEB8C9"));
        status.setTextSize(12);
        status.setSingleLine(true);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        status.setPadding(dip(12), dip(7), dip(12), dip(8));
        status.setBackgroundColor(Color.parseColor("#B3161A22"));
        status.setText("待机 · 0%");
        mainCol.addView(status, new LinearLayout.LayoutParams(-1, -2));

        /* 调试面板（关于软件连点五次）仍然整屏覆盖 */
        debugPanel = buildDebugPanel();
        debugPanel.setVisibility(View.GONE);
        root.addView(debugPanel, new FrameLayout.LayoutParams(-1, -1));

        setContentView(root);
        applyLayoutForOrientation();
        paintModeButtons();
    }

    /** 横屏铺满整屏：隐藏状态栏/导航栏，内容延伸到刘海与挖孔区域 */
    @SuppressWarnings("deprecation")
    private void applyFullscreen() {
        boolean done = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                WindowInsetsController c = getWindow().getInsetsController();
                if (c != null) {
                    c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    c.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    done = true;
                }
            } catch (Throwable t) {
                Logger.w("ui", "InsetsController 不可用，回退沉浸式标志：" + t.getMessage());
            }
        }
        if (!done) {
            View decor = getWindow().getDecorView();
            if (decor != null) {
                decor.setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyFullscreen();
    }

    @Override
    protected void onResume() {
        super.onResume();
        /* 部分 ROM（MIUI 等）会在恢复后把系统栏放回来，过一会儿再压一次 */
        applyFullscreen();
        if (root != null) {
            root.post(this::applyFullscreen);
            root.postDelayed(this::applyFullscreen, 600);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration nc) {
        super.onConfigurationChanged(nc);
        applyFullscreen();
        applyLayoutForOrientation();
    }

    /**
     * 横屏：设置栏从左侧伸出，宽 42%（上限 460dp），提词器占剩余宽度；
     * 竖屏：设置栏在顶栏下方展开，高 42%，提词器占剩余高度。
     * 两者都是同一层级里互相挤压，不会盖住或模糊提词器。
     */
    private void applyLayoutForOrientation() {
        landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        content.setOrientation(landscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);

        int w = getResources().getDisplayMetrics().widthPixels;
        int h = getResources().getDisplayMetrics().heightPixels;
        if (landscape) {
            int pw = Math.min((int) (w * 0.42f), dip(460));
            panel.setLayoutParams(new LinearLayout.LayoutParams(pw, -1));
            stageBox.setLayoutParams(new LinearLayout.LayoutParams(0, -1, 1f));
            topRow.setPadding(dip(30), dip(6), dip(6), dip(6));  // 横屏刘海常在左侧
            if (hudBox != null) hudBox.leftMargin = dip(30);     // 参数卡避开刘海
        } else {
            int ph = (int) (h * 0.42f);
            panel.setLayoutParams(new LinearLayout.LayoutParams(-1, ph));
            stageBox.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1f));
            topRow.setPadding(dip(6), dip(6), dip(6), dip(6));
            if (hudBox != null) hudBox.leftMargin = dip(10);
        }
        if (hud != null && hudBox != null) hud.setLayoutParams(hudBox);
        Logger.i("ui", "orientation=" + (landscape ? "landscape" : "portrait")
                + " screen=" + w + "x" + h + " panel=" + (landscape ? panel.getWidth() : panel.getHeight()));
    }

    /** 侧边栏 / 下拉栏的滑入动画 */
    private void animatePanelIn() {
        int w = getResources().getDisplayMetrics().widthPixels;
        int h = getResources().getDisplayMetrics().heightPixels;
        Animation a = landscape
                ? new TranslateAnimation(-Math.min((int) (w * 0.42f), dip(460)), 0, 0, 0)
                : new TranslateAnimation(0, 0, -(int) (h * 0.42f), 0);
        a.setDuration(220);
        panel.startAnimation(a);
    }

    private LinearLayout buildPanel() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        /* 不透明纯黑 + 细边框，和 #0E1117 的提词器背景明确区分，无毛玻璃 */
        GradientDrawable panelBg = new GradientDrawable();
        panelBg.setColor(Color.parseColor("#000000"));
        panelBg.setStroke(dip(1), Color.parseColor("#2A3242"));
        wrap.setBackground(panelBg);
        wrap.setPadding(dip(12), dip(8), dip(12), dip(8));

        panelScroll = new ScrollView(this);
        panelScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(0, 0, 0, dip(28));   // 底部留白，滚到底时最后一项完整可见

        /* —— 速度：滑块 + 直接输入 —— */
        col.addView(section("滚动速度"));
        LinearLayout speedRow = new LinearLayout(this);
        speedRow.setOrientation(LinearLayout.HORIZONTAL);
        speedRow.setGravity(Gravity.CENTER_VERTICAL);
        final SeekBar sbSpeedLocal = new SeekBar(this);
        sbSpeedLocal.setMax(50);
        styleSlider(sbSpeedLocal);
        speedRow.addView(sbSpeedLocal, new LinearLayout.LayoutParams(0, dip(34), 1f));
        etCps = new EditText(this);
        etCps.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        etCps.setTextSize(13);
        etCps.setGravity(Gravity.CENTER);
        etCps.setTextColor(Color.parseColor("#E8EDF6"));
        etCps.setBackground(numBg());
        etCps.setPadding(dip(4), 0, dip(4), 0);
        speedRow.addView(etCps, new LinearLayout.LayoutParams(dip(66), dip(34)));
        TextView unit = new TextView(this);
        unit.setText(" 字/秒");
        unit.setTextColor(Color.parseColor("#8FA0B8"));
        unit.setTextSize(11.5f);
        speedRow.addView(unit);
        col.addView(speedRow);

        sbSpeedLocal.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser) return;
                float cps = 2f + p / 50f * 5f;
                tv.setCps(cps);
                etCps.setText(String.format("%.1f", cps));
                save("cps", cps);
            }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) { }
        });
        etCps.setOnEditorActionListener((v, actionId, e) -> {
            commitCpsInput();
            return true;
        });
        etCps.setOnFocusChangeListener((v, has) -> {
            if (!has) commitCpsInput();
        });
        this.sbSpeed = sbSpeedLocal;

        /* —— 字号 / 行距 —— */
        col.addView(section("字号"));
        sbSize = addSlider(col, 120);
        lbSize = sliderLabel(col);
        col.addView(section("行距"));
        sbLh = addSlider(col, 13);
        lbLh = sliderLabel(col);
        col.addView(section("锚点位置（当前字的屏幕位置）"));
        sbAy = addSlider(col, 75);
        lbAy = sliderLabel(col);
        sbAx = addSlider(col, 55);
        lbAx = sliderLabel(col);

        /* —— 字体 —— */
        col.addView(section("字体"));
        spFont = new Spinner(this);
        ArrayAdapter<String> fa = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, FONT_NAMES);
        spFont.setAdapter(fa);
        col.addView(spFont, new LinearLayout.LayoutParams(-1, dip(40)));
        spFont.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                fontIdx = pos;
                tv.setTypeface(Typeface.create(FONT_FACES[pos], Typeface.NORMAL));
                sp.edit().putInt("font", pos).apply();
                Logger.i("ui", "font=" + FONT_NAMES[pos]);
            }
            public void onNothingSelected(AdapterView<?> p) { }
        });

        /* —— 高亮 —— */
        cbHl = new CheckBox(this);
        cbHl.setText("词语高亮");
        cbHl.setTextColor(Color.parseColor("#CFD8E6"));
        cbHl.setChecked(true);
        cbHl.setOnCheckedChangeListener((b, on) -> {
            tv.setHighlight(on);
            saveBool("hl", on);
            Logger.i("ui", "highlight=" + on);
        });
        col.addView(cbHl);

        /* —— 翻页器 5 键 —— */
        col.addView(section("翻页器按键（单击触发，可单独关闭）"));
        for (final PadConfig.Bind bind : pad) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(0, dip(3), 0, dip(3));

            TextView name = new TextView(this);
            name.setText(bind.keyName);
            name.setTextColor(Color.parseColor("#CFD8E6"));
            name.setTextSize(13);
            name.setLayoutParams(new LinearLayout.LayoutParams(dip(62), -2));
            r.addView(name);

            final Button act = btn(PadConfig.labelOf(bind.action), null);
            act.setTextSize(12f);
            act.setLayoutParams(new LinearLayout.LayoutParams(0, dip(32), 1f));
            act.setOnClickListener(v -> pickAction(bind, act));
            r.addView(act);

            final CheckBox cb = new CheckBox(this);
            cb.setChecked(bind.enabled);
            cb.setOnCheckedChangeListener((b, on) -> {
                bind.enabled = on;
                savePad();
                updateHud();
                Logger.i("pad", bind.id + " enabled=" + on);
            });
            r.addView(cb);
            col.addView(r);
        }

        /* —— 快进字数 / 调速步长（与网页版 padTapChars / padVolStep 一致） —— */
        Triple seekT = addTriple(col, "快进字数（上一页/下一页）", 100, "字");
        sbSeekChars = seekT.bar;
        etSeekChars = seekT.num;
        sbSeekChars.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser) return;
                seekChars = Math.round((1f + p * 0.05f) * 100) / 100f;
                etSeekChars.setText(String.format("%.2f", seekChars));
                sp.edit().putFloat("seekChars", seekChars).apply();
            }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) { }
        });
        etSeekChars.setOnEditorActionListener((v, actionId, e) -> {
            commitSeekChars();
            return true;
        });
        etSeekChars.setOnFocusChangeListener((v, has) -> {
            if (!has) commitSeekChars();
        });

        Triple volT = addTriple(col, "调速步长（翻页器调速）", 19, "字/秒");
        sbVolStep = volT.bar;
        etVolStep = volT.num;
        sbVolStep.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser) return;
                volStep = Math.round((0.05f + p * 0.05f) * 100) / 100f;
                etVolStep.setText(String.format("%.2f", volStep));
                sp.edit().putFloat("volStep", volStep).apply();
            }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) { }
        });
        etVolStep.setOnEditorActionListener((v, actionId, e) -> {
            commitVolStep();
            return true;
        });
        etVolStep.setOnFocusChangeListener((v, has) -> {
            if (!has) commitVolStep();
        });

        /* —— 配置 / 关于 —— */
        LinearLayout ioRow = new LinearLayout(this);
        ioRow.setOrientation(LinearLayout.HORIZONTAL);
        ioRow.setPadding(0, dip(8), 0, dip(2));
        ioRow.addView(btn("⬇ 导出", v -> exportConfig()));
        ioRow.addView(btn("⬆ 导入", v -> importConfig()));
        ioRow.addView(btn("✕ 关闭", v -> togglePage("settings")));
        col.addView(ioRow);

        tvAbout = new TextView(this);
        tvAbout.setText("关于提词器 · v" + verName());
        tvAbout.setTextColor(Color.parseColor("#66707F"));
        tvAbout.setTextSize(11f);
        tvAbout.setPadding(0, dip(8), 0, dip(6));
        tvAbout.setOnClickListener(v -> onAboutClick());
        col.addView(tvAbout);

        panelScroll.addView(col);
        wrap.addView(panelScroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        return wrap;
    }

    private LinearLayout buildDebugPanel() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(Color.parseColor("#F70E1117"));
        wrap.setPadding(dip(12), dip(10), dip(12), dip(10));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = new TextView(this);
        t.setText("调试");
        t.setTextColor(Color.parseColor("#E8EDF6"));
        t.setTextSize(15);
        t.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        head.addView(t);
        head.addView(btn("✕", v -> togglePage("debug")));
        wrap.addView(head);

        ScrollView sv = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        col.addView(miniLabel("语音识别实测（不读稿，直接说话）"));
        LinearLayout asrRow = new LinearLayout(this);
        asrRow.setOrientation(LinearLayout.HORIZONTAL);
        asrRow.addView(btn("▶ 开始识别", v -> { startAsrTest(); refreshDebug(); }));
        asrRow.addView(btn("■ 停止", v -> { stopAsrTest(); refreshDebug(); }));
        asrRow.addView(btn("清空", v -> { resetAsrStats(); refreshDebug(); }));
        col.addView(asrRow);
        tvAsrStat = new TextView(this);
        tvAsrStat.setTextColor(Color.parseColor("#F2B429"));
        tvAsrStat.setTextSize(9.5f);
        tvAsrStat.setTypeface(Typeface.MONOSPACE);
        col.addView(tvAsrStat);
        tvAsrLive = new TextView(this);
        tvAsrLive.setTextColor(Color.parseColor("#BFE3FF"));
        tvAsrLive.setTextSize(9f);
        tvAsrLive.setTypeface(Typeface.MONOSPACE);
        tvAsrLive.setTextIsSelectable(true);
        col.addView(tvAsrLive);

        col.addView(miniLabel("状态（可读）"));
        tvState = new TextView(this);
        tvState.setTextColor(Color.parseColor("#9FE8B0"));
        tvState.setTextSize(9.5f);
        tvState.setTypeface(Typeface.MONOSPACE);
        tvState.setTextIsSelectable(true);
        col.addView(tvState);

        col.addView(miniLabel("日志（最近 200 条）"));
        tvLog = new TextView(this);
        tvLog.setTextColor(Color.parseColor("#B9C4D4"));
        tvLog.setTextSize(9f);
        tvLog.setTypeface(Typeface.MONOSPACE);
        tvLog.setTextIsSelectable(true);
        col.addView(tvLog);

        sv.addView(col);
        wrap.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));

        LinearLayout r1 = new LinearLayout(this);
        r1.setOrientation(LinearLayout.HORIZONTAL);
        r1.addView(btn("刷新", v -> refreshDebug()));
        r1.addView(btn("复制状态", v -> copy(DebugApi.stateText(this), "状态已复制")));
        r1.addView(btn("复制日志", v -> copy(Logger.tail(400), "日志已复制")));
        r1.addView(btn("清空", v -> {
            Logger.clear();
            refreshDebug();
        }));
        wrap.addView(r1);

        wrap.addView(miniLabel("测试按键"));
        GridLayout gk = new GridLayout(this);
        gk.setColumnCount(5);
        for (final PadConfig.Bind bind : pad) {
            Button b = btn(bind.keyName, v -> {
                boolean ok = key(bind.keyCode);
                tip(bind.keyName + " → " + PadConfig.labelOf(bind.action) + (ok ? "" : "（未处理）"));
                refreshDebug();
            });
            b.setTextSize(10.5f);
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = 0;
            lp.height = dip(34);
            lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            lp.setMargins(0, 0, dip(4), dip(4));
            b.setLayoutParams(lp);
            gk.addView(b);
        }
        wrap.addView(gk);

        wrap.addView(miniLabel("测试动作"));
        GridLayout ga = new GridLayout(this);
        ga.setColumnCount(3);
        for (final String a : actionList()) {
            Button b = btn(a, v -> {
                try {
                    tip(call(a, new JSONObject()));
                } catch (Exception e) {
                    tip("失败：" + e.getMessage());
                }
                refreshDebug();
            });
            b.setTextSize(10.5f);
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = 0;
            lp.height = dip(34);
            lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            lp.setMargins(0, 0, dip(4), dip(4));
            b.setLayoutParams(lp);
            ga.addView(b);
        }
        wrap.addView(ga);

        /* 任意动作：覆盖全部可调用接口，不必为每个动作都摆一个按钮 */
        wrap.addView(miniLabel("自定义动作（动作名 + JSON 参数）"));
        LinearLayout cr = new LinearLayout(this);
        cr.setOrientation(LinearLayout.HORIZONTAL);
        cr.setGravity(Gravity.CENTER_VERTICAL);
        final EditText ea = new EditText(this);
        ea.setHint("setCps");
        ea.setTextSize(11);
        ea.setTextColor(Color.parseColor("#E8EDF6"));
        ea.setHintTextColor(Color.parseColor("#5C6675"));
        ea.setSingleLine(true);
        ea.setBackground(roundBg("#1B2130", 6));
        final EditText ej = new EditText(this);
        ej.setHint("{\"value\":4}");
        ej.setTextSize(11);
        ej.setTextColor(Color.parseColor("#E8EDF6"));
        ej.setHintTextColor(Color.parseColor("#5C6675"));
        ej.setSingleLine(true);
        ej.setBackground(roundBg("#1B2130", 6));
        cr.addView(ea, new LinearLayout.LayoutParams(0, dip(32), 1f));
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0, dip(32), 1.3f);
        elp.leftMargin = dip(4);
        cr.addView(ej, elp);
        cr.addView(btn("执行", v -> {
            String act = ea.getText().toString().trim();
            if (act.isEmpty()) { tip("先填动作名"); return; }
            JSONObject arg = new JSONObject();
            try {
                String js = ej.getText().toString().trim();
                if (!js.isEmpty()) arg = new JSONObject(js);
            } catch (Exception e) {
                tip("参数不是 JSON");
                return;
            }
            try {
                tip(call(act, arg));
            } catch (Exception e) {
                tip("失败：" + e.getMessage());
            }
            refreshDebug();
        }));
        wrap.addView(cr);
        return wrap;
    }

    /* ==================== 小部件 ==================== */

    private TextView section(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(Color.parseColor("#F2B429"));
        t.setTextSize(11.5f);
        t.setPadding(0, dip(9), 0, dip(3));
        return t;
    }

    private TextView miniLabel(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(Color.parseColor("#7C879B"));
        t.setTextSize(10.5f);
        t.setPadding(0, dip(8), 0, dip(3));
        return t;
    }

    private SeekBar addSlider(LinearLayout parent, int max) {
        SeekBar sb = new SeekBar(this);
        sb.setMax(max);
        styleSlider(sb);
        parent.addView(sb, new LinearLayout.LayoutParams(-1, dip(34)));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (fromUser) onSliderChanged();
            }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) { }
        });
        return sb;
    }

    private TextView sliderLabel(LinearLayout parent) {
        TextView t = new TextView(this);
        t.setTextColor(Color.parseColor("#8FA0B8"));
        t.setTextSize(11.5f);
        t.setPadding(0, 0, 0, dip(4));
        parent.addView(t);
        return t;
    }

    /** 滑块 → 数值（唯一换算处，UI 与引擎不会跑偏） */
    private void onSliderChanged() {
        sizeSp = 20f + sbSize.getProgress();
        lhVal = 1.1f + sbLh.getProgress() / 10f;
        ayVal = 10f + sbAy.getProgress();
        axVal = 5f + sbAx.getProgress();

        lbSize.setText(String.format("%.0f sp", sizeSp));
        lbLh.setText(String.format("%.1f 倍", lhVal));
        lbAy.setText(String.format("%.0f%%", ayVal));
        lbAx.setText(String.format("%.0f%%", axVal));

        tv.setTextSizeSp(sizeSp);
        tv.setLineSpacing(lhVal);
        tv.setAnchor(axVal / 100f, ayVal / 100f);

        sp.edit().putFloat("size", sizeSp).putFloat("lh", lhVal)
                .putFloat("ay", ayVal).putFloat("ax", axVal).apply();
        updateHud();
    }

    /** 提词区左上角参数卡：只放速度 / 快进字数 / 调速步长 / 翻页器绑定 */
    private void updateHud() {
        if (hud == null || tv == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("速度 %.1f 字/秒    快进 %.2f 字    调速 %.2f",
                tv.getCps(), seekChars, volStep));
        if (pad != null && !pad.isEmpty()) {
            sb.append('\n').append("翻页器  ");
            for (int i = 0; i < pad.size(); i++) {
                PadConfig.Bind b = pad.get(i);
                if (i > 0) sb.append(" · ");
                sb.append(b.keyName).append('→')
                        .append(b.enabled ? PadConfig.labelOf(b.action) : "关");
            }
        }
        hud.setText(sb.toString());
        hud.setVisibility(View.VISIBLE);
    }

    private Button btn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13f);
        b.setTextColor(Color.parseColor("#E8EDF6"));
        b.setPadding(dip(10), 0, dip(10), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(dip(34));
        b.setBackground(roundBg("#232936", 8));
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dip(34));
        lp.rightMargin = dip(6);
        b.setLayoutParams(lp);
        if (l != null) b.setOnClickListener(l);
        return b;
    }

    private GradientDrawable roundBg(String color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.parseColor(color));
        g.setCornerRadius(dip(radiusDp));
        return g;
    }

    /** 网页版 .num：#16181d 底、#444 描边、7dp 圆角 */
    private GradientDrawable numBg() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.parseColor("#16181D"));
        g.setCornerRadius(dip(7));
        g.setStroke(dip(1), Color.parseColor("#444444"));
        return g;
    }

    /**
     * 网页版 input[type=range] 观感：蓝色 thumb（--accent #3da9fc）+ 深灰细轨。
     * 所有滑块共用，保证 app 内与网页端一致。
     */
    private void styleSlider(SeekBar sb) {
        /* 网页版观感：细浅灰轨道 + 蓝色小圆 thumb。
           用系统原生 SeekBar 加 tint 着色，比自己拼 LayerDrawable 稳（内缩会把轨道画没）。 */
        sb.setProgressTintList(android.content.res.ColorStateList.valueOf(
                Color.parseColor("#D8DADD")));
        sb.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(
                Color.parseColor("#555A66")));
        sb.setThumbTintList(android.content.res.ColorStateList.valueOf(
                Color.parseColor("#3DA9FC")));
        sb.setMinimumHeight(dip(30));
    }

    private static class Triple {
        SeekBar bar;
        EditText num;
    }

    /** 网页版同款「滑块 + 数字框 + 单位」三件套 */
    private Triple addTriple(LinearLayout parent, String title, int max, String unit) {
        parent.addView(section(title));
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        Triple t = new Triple();
        t.bar = new SeekBar(this);
        t.bar.setMax(max);
        styleSlider(t.bar);
        r.addView(t.bar, new LinearLayout.LayoutParams(0, dip(34), 1f));
        t.num = new EditText(this);
        t.num.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        t.num.setTextSize(13);
        t.num.setGravity(Gravity.CENTER);
        t.num.setTextColor(Color.parseColor("#FFFFFF"));
        t.num.setBackground(numBg());
        t.num.setPadding(dip(4), 0, dip(4), 0);
        r.addView(t.num, new LinearLayout.LayoutParams(dip(64), dip(30)));
        TextView u = new TextView(this);
        u.setText(" " + unit);
        u.setTextColor(Color.parseColor("#8FA0B8"));
        u.setTextSize(11.5f);
        r.addView(u);
        parent.addView(r);
        return t;
    }

    private int dip(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private void setBtnActive(Button b, boolean on) {
        if (b == null) return;
        b.setBackground(roundBg(on ? "#2F6FED" : "#232936", 8));
        b.setTextColor(on ? Color.WHITE : Color.parseColor("#E8EDF6"));
    }

    private void paintModeButtons() {
        setBtnActive(btnAuto, MODE_AUTO.equals(mode));
        setBtnActive(btnOnline, MODE_ONLINE.equals(mode));
        setBtnActive(btnOffline, MODE_OFFLINE.equals(mode));
        btnAuto.setText(MODE_AUTO.equals(mode) ? "⏸ 自动" : "▶ 自动");
        btnOnline.setText(MODE_ONLINE.equals(mode) ? "⏹ 在线" : "🎤 在线");
        btnOffline.setText(MODE_OFFLINE.equals(mode) ? "⏹ 离线" : "🎧 离线");
    }

    private void paintStatus(float frac, int line, int lineCount) {
        String m = modeLabel();
        StringBuilder sb = new StringBuilder();
        sb.append(m).append(" · ").append(Math.round(frac * 100)).append('%');
        if (lineCount > 0) sb.append("  (").append(line + 1).append('/').append(lineCount).append(" 行)");
        if (lastAsr.length() > 0 && (MODE_ONLINE.equals(mode) || MODE_OFFLINE.equals(mode))) {
            String s = lastAsr.length() > 16 ? lastAsr.substring(lastAsr.length() - 16) : lastAsr;
            sb.append("  「").append(s).append("」");
        }
        status.setText(sb.toString());
    }

    private String modeLabel() {
        switch (mode) {
            case MODE_AUTO: return "自动滚动";
            case MODE_ONLINE: return "在线跟读";
            case MODE_OFFLINE: return "离线跟读";
            default: return "待机";
        }
    }

    private void togglePage(String p) {
        if ("settings".equals(p)) {
            boolean open = panel.getVisibility() != View.VISIBLE;
            page = open ? "settings" : "main";
            panel.setVisibility(open ? View.VISIBLE : View.GONE);
            if (open) {
                panelScroll.scrollTo(0, 0);
                animatePanelIn();
            }
        } else if ("debug".equals(p)) {
            boolean open = debugPanel.getVisibility() != View.VISIBLE;
            page = open ? "debug" : "main";
            debugPanel.setVisibility(open ? View.VISIBLE : View.GONE);
            panel.setVisibility(View.GONE);
            if (open) refreshDebug();
        } else if ("close".equals(p)) {
            page = "main";
            panel.setVisibility(View.GONE);
            debugPanel.setVisibility(View.GONE);
        }
        Logger.i("ui", "page=" + page);
    }

    private void onAboutClick() {
        long now = System.currentTimeMillis();
        if (now - aboutFirstHit > 3000) { aboutHits = 0; aboutFirstHit = now; }
        aboutHits++;
        if (aboutHits >= 5) {
            aboutHits = 0;
            togglePage("debug");
            Logger.i("ui", "about x5 -> debug");
        } else if (aboutHits >= 3) {
            tip("再点 " + (5 - aboutHits) + " 次进入调试");
        }
    }

    /* ==================== 讲稿 ==================== */

    private void loadDemo() {
        try {
            InputStream in = getAssets().open("demo.docx");
            String text = ScriptParser.textFromDocx(in);
            in.close();
            setScript(text, "已载入演示稿");
        } catch (Exception e) {
            Logger.e("doc", "演示稿载入失败", e);
            setScript("请点「📂 打开」选择 docx / txt，或「📋 粘贴」输入讲稿。", "空讲稿");
        }
    }

    private void setScript(String text, String note) {
        ScriptParser.Doc d = ScriptParser.build(text);
        tv.setDoc(d);
        matcher = new Matcher(d);
        matcher.reset(0);
        mode = MODE_IDLE;
        lastAsr = "";
        paintModeButtons();
        paintStatus(0, 0, d.lines.size());
        Logger.i("doc", note + " lines=" + d.lines.size() + " chars=" + text.length()
                + " toks=" + d.toks.size());
        tip(note + " " + d.lines.size() + " 行");
    }

    private void openFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "text/plain", "application/octet-stream"});
        try {
            startActivityForResult(i, REQ_FILE);
            Logger.i("doc", "open picker");
        } catch (Exception e) {
            Logger.e("doc", "没有文件选择器", e);
            tip("找不到文件选择器");
        }
    }

    private void pasteDialog() {
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        et.setMinLines(10);
        et.setGravity(Gravity.TOP);
        et.setTextColor(Color.parseColor("#E8EDF6"));
        new AlertDialog.Builder(this)
                .setTitle("粘贴讲稿")
                .setView(et)
                .setPositiveButton("载入", (d, w) -> {
                    String t = et.getText() == null ? "" : et.getText().toString();
                    if (t.trim().isEmpty()) { tip("内容为空"); return; }
                    setScript(t, "已载入");
                })
                .setNegativeButton("取消", null)
                .show();
        Logger.i("ui", "paste dialog");
    }

    /* ==================== 模式 ==================== */

    /** 三模式统一入口：切换前把另一个引擎彻底停掉，麦克风不抢占 */
    private void setMode(String m) {
        Logger.i("mode", mode + " -> " + m);
        if (MODE_AUTO.equals(m)) {
            stopEngines();
            if (tv.charCount() == 0) { tip("还没有讲稿"); return; }
            tv.startAuto();
        } else if (MODE_ONLINE.equals(m)) {
            /*
             * 国内版 MIUI/HyperOS（如小米13）通常不带 Google 语音服务，
             * SpeechRecognizer.isRecognitionAvailable() 返回 false。
             * 以前这里只弹「本机没有在线识别」就把模式设回待机，不启动任何引擎，
             * 用户看到的就是「提示在线不可用、不跳离线、也识别不到语音」。
             * 改为：在线不可用 -> 自动回退离线 Vosk（内置模型，不依赖 Google 服务）。
             */
            if (!OnlineAsrEngine.available(this)) {
                Logger.w("asr", "online unavailable, auto fallback to offline");
                setMode(MODE_OFFLINE);   // 走统一入口；OFFLINE 分支不检查在线可用性，不会递归
                return;
            }
            stopEngines();
            if (tv.charCount() == 0) { tip("还没有讲稿"); return; }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                pendingMode = MODE_ONLINE;
                return;
            }
            startOnline();
        } else if (MODE_OFFLINE.equals(m)) {
            stopEngines();
            if (tv.charCount() == 0) { tip("还没有讲稿"); return; }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                pendingMode = MODE_OFFLINE;
                return;
            }
            if (!startOffline()) m = MODE_IDLE;
        } else {
            stopEngines();
            m = MODE_IDLE;
        }
        mode = m;
        lastAsr = "";
        paintModeButtons();
        int n = tv.charCount();
        paintStatus(n == 0 ? 0 : tv.posChar() / Math.max(1, n - 1),
                Math.max(0, activeLineOf()), tv.getDoc().lines.size());
    }

    private String pendingMode = MODE_IDLE;

    private void startOnline() {
        tv.startVoice();
        syncMatcher();
        online = new OnlineAsrEngine();
        online.start(this, new OnlineAsrEngine.Callback() {
            @Override public void onStatus(String s) {
                Logger.d("online", s);
            }
            @Override public void onPartial(String text) { feed(text, false); }
            @Override public void onFinal(String text) { feed(text, true); }
            @Override public void onError(String msg) {
                Logger.e("online", "fail: " + msg);
                tip("在线识别不可用，改用离线");
                stopEngines();
                mode = MODE_IDLE;
                paintModeButtons();
            }
        });
    }

    /** @return 是否真的开始识别（模型未就绪时先解压，返回 false） */
    private boolean startOffline() {
        if (!VoskEngine.ready(this)) {
            tip("首次准备语音模型…");
            setMode(MODE_IDLE);
            new Thread(() -> {
                try {
                    VoskEngine.extract(MainActivity.this);
                    Logger.i("vosk", "model extracted");
                } catch (final Exception e) {
                    Logger.e("vosk", "extract fail", e);
                    runOnUiThread(() -> tip("模型解压失败"));
                    return;
                }
                runOnUiThread(() -> {
                    tip("模型就绪");
                    setMode(MODE_OFFLINE);
                });
            }, "extract").start();
            return false;
        }
        tv.startVoice();
        syncMatcher();
        vosk = new VoskEngine();
        vosk.start(this, new VoskEngine.Callback() {
            @Override public void onStatus(String s) {
                Logger.d("vosk", s);
            }
            @Override public void onPartial(String text) { feed(text, false); }
            @Override public void onFinal(String text) { feed(text, true); }
            @Override public void onError(String msg) {
                Logger.e("vosk", "fail: " + msg);
                tip("离线识别中断");
                stopEngines();
                mode = MODE_IDLE;
                paintModeButtons();
            }
        });
        return true;
    }

    /**
     * 识别结果入口：对齐网页版 enqueueTranscript —— 先存最新一条，交给下一帧统一处理，
     * 一帧最多消费一次。这样 Vosk 高频 partial 不会条条冲击匹配器和画面。
     * 调试模式（asrTestOn）要逐条记录原文，直接走 asrTestAppend，不节流。
     */
    private void feed(String asrText, boolean isFinal) {
        if (asrText == null || asrText.isEmpty()) return;
        if (asrTestOn) {          /* 调试模式：只记录原文，不喂讲稿匹配（提词器不动） */
            asrTestAppend(asrText, isFinal);
            return;
        }
        pendingAsr = asrText;
        if (!asrFrameScheduled) {
            asrFrameScheduled = true;
            android.view.Choreographer.getInstance().postFrameCallback(asrFrameCb);
        }
    }

    /** 每帧消费一次最新识别结果（网页版 processPending 的等价实现） */
    private void consumeAsr(String asrText) {
        if (matcher == null) return;
        int c = matcher.feed(asrText);
        if (c >= 0) tv.setVoiceTarget(c);
        lastAsr = asrText;
        Logger.v("asr", asrText + " -> " + c);
    }

    /* ===== 语音识别实测（调试页用） ===== */

    private void resetAsrStats() {
        asrLinesBuf.setLength(0);
        asrLastMs = 0; asrGapSum = 0; asrGapMax = 0; asrGapMin = Long.MAX_VALUE;
        asrCnt = 0; asrCharSum = 0;
        asrTestStart = android.os.SystemClock.uptimeMillis();
        if (tvAsrLive != null) tvAsrLive.setText("（等待识别…）");
        if (tvAsrStat != null) tvAsrStat.setText("尚未收到识别结果");
    }

    /** 每条识别结果：时间戳、与上一条的间隔、字数、原文 */
    private void asrTestAppend(String t, boolean isFinal) {
        long now = android.os.SystemClock.uptimeMillis();
        long gap = asrLastMs > 0 ? now - asrLastMs : -1;
        asrLastMs = now;
        asrCnt++;
        asrCharSum += t.length();
        if (gap > 0) {
            asrGapSum += gap;
            if (gap < asrGapMin) asrGapMin = gap;
            if (gap > asrGapMax) asrGapMax = gap;
        }
        String ts = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                .format(new java.util.Date());
        asrLinesBuf.append(ts)
                .append(isFinal ? " 最终 " : " 中间 ")
                .append(gap > 0 ? String.format(java.util.Locale.US, "%5dms ", gap) : "   —    ")
                .append(String.format(java.util.Locale.US, "%2d字  ", t.length()))
                .append(t).append('\n');
        if (asrCnt > 24) {                       /* 只留最近 24 行 */
            int cut = asrLinesBuf.indexOf("\n");
            if (cut > 0) asrLinesBuf.delete(0, cut + 1);
        }
        if (tvAsrLive != null) tvAsrLive.setText(asrLinesBuf);
        if (tvAsrStat != null) {
            long dur = Math.max(1, now - asrTestStart);
            float cps = asrCharSum * 1000f / dur;
            tvAsrStat.setText(String.format(java.util.Locale.US,
                    "条数 %d · 字数 %d · 均间隔 %.0fms（%d~%d）· 出字 %.1f 字/秒",
                    asrCnt, asrCharSum,
                    asrCnt > 1 ? asrGapSum / (float) (asrCnt - 1) : 0f,
                    asrGapMin == Long.MAX_VALUE ? 0 : asrGapMin, asrGapMax, cps));
        }
    }

    private void startAsrTest() {
        asrTestOn = true;
        resetAsrStats();
        if (OnlineAsrEngine.available(this)) {
            startOnline();
            tip("识别测试：直接说话（在线引擎）");
        } else if (VoskEngine.ready(this)) {
            startOffline();
            tip("识别测试：直接说话（离线引擎）");
        } else {
            /* 在线不可用（国内版无 Google 服务）：等离线模型就绪后直接喂离线引擎 */
            if (VoskEngine.ready(this)) {
                startOffline();
                tip("识别测试：直接说话（离线引擎）");
            } else {
                tip("首次准备语音模型…");
                setMode(MODE_IDLE);
                new Thread(() -> {
                    try {
                        VoskEngine.extract(MainActivity.this);
                        Logger.i("vosk", "test: model extracted");
                    } catch (final Exception e) {
                        Logger.e("vosk", "test: extract fail", e);
                        runOnUiThread(() -> tip("模型解压失败"));
                        return;
                    }
                    runOnUiThread(() -> {
                        if (asrTestOn) {
                            startOffline();
                            tip("识别测试：直接说话（离线引擎）");
                        }
                    });
                }, "extract-test").start();
            }
        }
    }

    private void stopAsrTest() {
        asrTestOn = false;
        stopEngines();
        tip("识别测试已停止");
    }

    private void stopEngines() {
        /* 先撤掉待消费的识别结果：切走后若还有一帧回调，不能把旧结果喂回讲稿 */
        pendingAsr = null;
        if (asrFrameScheduled) {
            android.view.Choreographer.getInstance().removeFrameCallback(asrFrameCb);
            asrFrameScheduled = false;
        }
        if (online != null) { online.close(); online = null; }
        if (vosk != null) { vosk.close(); vosk = null; }
        if (tv.isAuto()) tv.stopAuto();
        if (tv.isVoice()) tv.stopVoice();
    }

    /** 位置被手动改变后，让识别游标跟上，免得把读者拉回旧位置 */
    private void syncMatcher() {
        if (matcher != null) matcher.reset((int) tv.posChar());
    }

    /* ==================== 按键（翻页器 / 蓝牙键盘） ==================== */

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (key(code)) return true;
        return super.onKeyDown(code, e);
    }

    /** 按键分发（调试页的测试按键走同一条路径） */
    @Override
    public boolean key(int code) {
        if (code == KeyEvent.KEYCODE_BACK && debugPanel.getVisibility() == View.VISIBLE) {
            togglePage("close");
            return true;
        }
        if (code == KeyEvent.KEYCODE_SPACE) {
            togglePlay();
            return true;
        }
        for (PadConfig.Bind b : pad) {
            if (b.keyCode != code) continue;
            if (!b.enabled) {
                Logger.i("pad", b.id + " disabled, ignore " + code);
                return false;
            }
            return runAction(b.action, b.id);
        }
        return false;
    }

    private boolean runAction(String action, String from) {
        Logger.i("pad", from + " -> " + action);
        switch (action) {
            case "seekFwd":
                tv.seekBy(seekChars);
                syncMatcher();
                return true;
            case "seekBack":
                tv.seekBy(-seekChars);
                syncMatcher();
                return true;
            case "speedUp":
                setCps(Math.min(7f, Math.round((tv.getCps() + volStep) * 100) / 100f));
                return true;
            case "speedDown":
                setCps(Math.max(2f, Math.round((tv.getCps() - volStep) * 100) / 100f));
                return true;
            case "togglePlay":
                togglePlay();
                return true;
            case "modeToggle":
                setMode(MODE_AUTO.equals(mode) ? MODE_OFFLINE : MODE_AUTO);
                return true;
            case "auto":
                setMode(MODE_AUTO);
                return true;
            case "follow":
                setMode(MODE_OFFLINE);
                return true;
            case "none":
            default:
                return false;
        }
    }

    private void togglePlay() {
        if (MODE_AUTO.equals(mode)) {
            setMode(MODE_IDLE);
        } else if (MODE_IDLE.equals(mode)) {
            setMode(MODE_AUTO);
        } else {
            // 跟读中按「开始/暂停」→ 暂停跟读回待机
            setMode(MODE_IDLE);
        }
    }

    private void setCps(float v) {
        v = Math.max(2f, Math.min(7f, v));
        tv.setCps(v);
        if (sbSpeed != null) sbSpeed.setProgress(Math.round((v - 2f) / 5f * 50f));
        if (etCps != null && !etCps.hasFocus()) etCps.setText(String.format("%.1f", v));
        save("cps", v);
        updateHud();
    }

    private void commitCpsInput() {
        try {
            float v = Float.parseFloat(etCps.getText().toString().trim());
            setCps(v);
            etCps.setText(String.format("%.1f", tv.getCps()));
            if (Math.abs(v - tv.getCps()) > 0.001f) tip("速度范围 2–7");
        } catch (Exception e) {
            etCps.setText(String.format("%.1f", tv.getCps()));
        }
    }

    private void commitSeekChars() {
        try {
            float n = Float.parseFloat(etSeekChars.getText().toString().trim());
            seekChars = Math.max(1f, Math.min(6f, Math.round(n / 0.05f) * 0.05f));
            seekChars = Math.round(seekChars * 100) / 100f;
        } catch (Exception ignored) { }
        etSeekChars.setText(String.format("%.2f", seekChars));
        sbSeekChars.setProgress(Math.round((seekChars - 1f) / 0.05f));
        sp.edit().putFloat("seekChars", seekChars).apply();
        updateHud();
    }

    private void commitVolStep() {
        try {
            float v = Float.parseFloat(etVolStep.getText().toString().trim());
            volStep = Math.max(0.05f, Math.min(1f, Math.round(v / 0.05f) * 0.05f));
            volStep = Math.round(volStep * 100) / 100f;
        } catch (Exception ignored) { }
        etVolStep.setText(String.format("%.2f", volStep));
        sbVolStep.setProgress(Math.round((volStep - 0.05f) / 0.05f));
        sp.edit().putFloat("volStep", volStep).apply();
        updateHud();
    }

    /* ==================== 配置 ==================== */

    private void applySettings() {
        float cps = sp.getFloat("cps", 3f);
        sizeSp = sp.getFloat("size", 32f);
        lhVal = sp.getFloat("lh", 1.45f);
        ayVal = sp.getFloat("ay", 42f);
        axVal = sp.getFloat("ax", 18f);
        // 老版本把字体索引误存成了 Float，直接 getInt 会 ClassCastException 导致二次启动闪退。
        // 这里兼容读取并迁移成 Integer。
        int savedFont = 0;
        try {
            savedFont = sp.getInt("font", 0);
        } catch (ClassCastException e) {
            try { savedFont = Math.round(sp.getFloat("font", 0f)); } catch (Exception ignored) { }
            sp.edit().putInt("font", savedFont).apply();
            Logger.i("cfg", "字体索引从 Float 迁移为 Integer：" + savedFont);
        }
        fontIdx = Math.max(0, Math.min(FONT_NAMES.length - 1, savedFont));
        boolean hl = sp.getBoolean("hl", true);
        // 老版本把 seekChars 存成了 Integer 且上限 120，兼容读取并迁移到 1~6 的 Float
        try { seekChars = sp.getFloat("seekChars", 3f); }
        catch (ClassCastException e) {
            try { seekChars = sp.getInt("seekChars", 3); } catch (Exception ignored) { seekChars = 3f; }
            sp.edit().putFloat("seekChars", seekChars).apply();
        }
        seekChars = Math.max(1f, Math.min(6f, Math.round(seekChars * 100) / 100f));
        try { volStep = sp.getFloat("volStep", 0.1f); }
        catch (ClassCastException e) { volStep = 0.1f; }
        volStep = Math.max(0.05f, Math.min(1f, volStep));

        sbSpeed.setProgress(Math.round((Math.max(2f, Math.min(7f, cps)) - 2f) / 5f * 50f));
        sbSize.setProgress(Math.round(sizeSp - 20f));
        sbLh.setProgress(Math.round((lhVal - 1.1f) * 10f));
        sbAy.setProgress(Math.round(ayVal - 10f));
        sbAx.setProgress(Math.round(axVal - 5f));
        sbSeekChars.setProgress(Math.round((seekChars - 1f) / 0.05f));
        etSeekChars.setText(String.format("%.2f", seekChars));
        sbVolStep.setProgress(Math.round((volStep - 0.05f) / 0.05f));
        etVolStep.setText(String.format("%.2f", volStep));
        spFont.setSelection(fontIdx);
        cbHl.setChecked(hl);

        tv.setCps(cps);
        tv.setHighlight(hl);
        tv.setTypeface(Typeface.create(FONT_FACES[fontIdx], Typeface.NORMAL));
        etCps.setText(String.format("%.1f", cps));
        onSliderChanged();
    }

    private void save(String k, float v) { sp.edit().putFloat(k, v).apply(); }

    private void saveBool(String k, boolean v) { sp.edit().putBoolean(k, v).apply(); }

    private void savePad() { sp.edit().putString("pad", PadConfig.toJson(pad)).apply(); }

    private void pickAction(final PadConfig.Bind bind, final Button target) {
        new AlertDialog.Builder(this)
                .setTitle(bind.keyName + " 的动作")
                .setSingleChoiceItems(PadConfig.ACTION_LABELS, PadConfig.indexOf(bind.action),
                        (d, which) -> {
                            bind.action = PadConfig.ACTION_KEYS[which];
                            target.setText(PadConfig.labelOf(bind.action));
                            savePad();
                            updateHud();
                            Logger.i("pad", bind.id + " action=" + bind.action);
                            d.dismiss();
                        })
                .show();
    }

    private JSONObject config() throws Exception {
        JSONObject o = new JSONObject();
        o.put("app", "teleprompter-native");
        o.put("version", 2);
        o.put("cps", tv.getCps());
        o.put("size", sizeSp);
        o.put("lineHeight", lhVal);
        o.put("anchorY", ayVal);
        o.put("anchorX", axVal);
        o.put("font", fontIdx);
        o.put("highlight", cbHl.isChecked());
        o.put("pad", new JSONArray(PadConfig.toJson(pad)));
        o.put("tapChars", seekChars);       // 与网页版配置键名一致，可互通
        o.put("volStep", volStep);
        return o;
    }

    private void exportConfig() {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        i.putExtra(Intent.EXTRA_TITLE, "提词器配置.json");
        try {
            startActivityForResult(i, REQ_EXPORT);
            Logger.i("cfg", "export picker");
        } catch (Exception e) {
            Logger.e("cfg", "export fail", e);
            tip("无法导出");
        }
    }

    private void importConfig() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_IMPORT);
            Logger.i("cfg", "import picker");
        } catch (Exception e) {
            Logger.e("cfg", "import fail", e);
            tip("无法导入");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try {
            if (req == REQ_FILE) {
                InputStream in = getContentResolver().openInputStream(uri);
                String name = String.valueOf(uri.getLastPathSegment()).toLowerCase();
                String text = name.endsWith(".txt")
                        ? ScriptParser.textFromTxt(in)
                        : ScriptParser.textFromDocx(in);
                in.close();
                if (text.trim().isEmpty()) { tip("没读到文字"); return; }
                setScript(text, "已载入");
            } else if (req == REQ_EXPORT) {
                OutputStream out = getContentResolver().openOutputStream(uri);
                out.write(config().toString(2).getBytes("UTF-8"));
                out.close();
                tip("配置已导出");
            } else if (req == REQ_IMPORT) {
                InputStream in = getContentResolver().openInputStream(uri);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                in.close();
                JSONObject o = new JSONObject(new String(bos.toByteArray(), "UTF-8"));
                if (o.has("cps")) sbSpeed.setProgress(Math.round(((float) o.getDouble("cps") - 2f) / 5f * 50f));
                if (o.has("size")) sbSize.setProgress(Math.round((float) o.getDouble("size")) - 20);
                if (o.has("lineHeight")) sbLh.setProgress(Math.round(((float) o.getDouble("lineHeight") - 1.1f) * 10));
                if (o.has("anchorY")) sbAy.setProgress(Math.round((float) o.getDouble("anchorY")) - 10);
                if (o.has("anchorX")) sbAx.setProgress(Math.round((float) o.getDouble("anchorX")) - 5);
                if (o.has("font")) spFont.setSelection(Math.max(0, Math.min(FONT_NAMES.length - 1, o.getInt("font"))));
                if (o.has("highlight")) cbHl.setChecked(o.getBoolean("highlight"));
                if (o.has("pad")) {
                    pad = PadConfig.fromJson(o.getJSONArray("pad").toString());
                    savePad();
                }
                if (o.has("tapChars")) {
                    float v = (float) o.getDouble("tapChars");
                    seekChars = Math.max(1f, Math.min(6f, Math.round(v / 0.05f) * 0.05f));
                    seekChars = Math.round(seekChars * 100) / 100f;
                    sbSeekChars.setProgress(Math.round((seekChars - 1f) / 0.05f));
                    etSeekChars.setText(String.format("%.2f", seekChars));
                    sp.edit().putFloat("seekChars", seekChars).apply();
                }
                if (o.has("volStep")) {
                    volStep = Math.max(0.05f, Math.min(1f, (float) o.getDouble("volStep")));
                    volStep = Math.round(volStep * 100) / 100f;
                    sbVolStep.setProgress(Math.round((volStep - 0.05f) / 0.05f));
                    etVolStep.setText(String.format("%.2f", volStep));
                    sp.edit().putFloat("volStep", volStep).apply();
                }
                if (o.has("cps")) tv.setCps((float) o.getDouble("cps"));
                etCps.setText(String.format("%.1f", tv.getCps()));
                onSliderChanged();
                tip("配置已导入");
            }
        } catch (Exception e) {
            Logger.e("cfg", "activity result fail", e);
            tip("操作失败");
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] p, int[] r) {
        if (req == REQ_MIC) {
            if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) {
                String m = pendingMode;
                pendingMode = MODE_IDLE;
                setMode(m);
            } else {
                Logger.w("mic", "permission denied");
                tip("麦克风未授权");
            }
        } else super.onRequestPermissionsResult(req, p, r);
    }

    @Override
    protected void onPause() {
        super.onPause();
        Logger.i("life", "pause mode=" + mode);
        stopEngines();
        mode = MODE_IDLE;
        paintModeButtons();
    }

    @Override
    protected void onDestroy() {
        stopEngines();
        Logger.i("life", "destroy");
        super.onDestroy();
    }

    /* ==================== 提示（唯一出口） ==================== */

    private void tip(String s) {
        Logger.i("tip", s);
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void copy(String text, String note) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("teleprompter", text));
        tip(note);
    }

    /* ==================== 调试通道（DebugApi.Host） ==================== */

    private void refreshDebug() {
        tvState.setText(DebugApi.stateText(this));
        tvLog.setText(Logger.tail(200));
    }

    @Override
    public JSONObject state() throws Exception {
        JSONObject o = new JSONObject();
        o.put("mode", mode);
        o.put("page", page);
        o.put("posChar", Math.round(tv.posChar() * 10) / 10.0);
        o.put("charCount", tv.charCount());
        o.put("progress", tv.charCount() == 0 ? 0
                : Math.round(tv.posChar() / Math.max(1, tv.charCount() - 1) * 1000) / 1000.0);
        o.put("lines", tv.getDoc().lines.size());
        o.put("tokens", tv.getDoc().toks.size());
        o.put("activeLine", activeLineOf());
        o.put("cps", tv.getCps());
        o.put("seekChars", seekChars);
        o.put("volStep", volStep);
        o.put("sizeSp", sizeSp);
        o.put("lineSpacing", lhVal);
        o.put("anchorX", axVal);
        o.put("anchorY", ayVal);
        o.put("font", FONT_NAMES[fontIdx]);
        o.put("highlight", cbHl.isChecked());
        o.put("onlineAvailable", OnlineAsrEngine.available(this));
        o.put("onlineRunning", online != null);
        o.put("voskReady", VoskEngine.ready(this));
        o.put("voskRunning", vosk != null);
        o.put("micGranted", checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED);
        o.put("lastAsr", lastAsr);
        o.put("logCount", Logger.count());

        JSONArray pa = new JSONArray();
        for (PadConfig.Bind b : pad) {
            JSONObject j = new JSONObject();
            j.put("id", b.id);
            j.put("key", b.keyName);
            j.put("keyCode", b.keyCode);
            j.put("action", b.action);
            j.put("enabled", b.enabled);
            pa.put(j);
        }
        o.put("pad", pa);
        return o;
    }

    private int activeLineOf() {
        try {
            return ScriptParser.lineOfChar(tv.getDoc(), (int) Math.floor(tv.posChar()));
        } catch (Exception e) {
            return -1;
        }
    }

    @Override
    public String[] actionList() {
        return new String[]{
                "state", "probe", "auto", "online", "offline", "stop",
                "seekFwd", "seekBack", "speedUp", "speedDown",
                "setCps", "setSize", "setLine", "setAnchor", "font", "highlight",
                "setSeekChars", "setVolStep",
                "togglePlay", "modeToggle", "jump10", "jump90",
                "settings", "close", "logtest", "dragTest"
        };
    }

    @Override
    public void page(String page) {
        switch (page) {
            case "file": openFile(); break;
            case "paste": pasteDialog(); break;
            case "export": exportConfig(); break;
            case "import": importConfig(); break;
            default: togglePage(page);
        }
    }

    @Override
    public String call(String action, JSONObject args) throws Exception {
        JSONObject a = args == null ? new JSONObject() : args;
        switch (action) {
            case "state":
                return "pos=" + Math.round(tv.posChar()) + "/" + tv.charCount()
                        + " mode=" + mode + " cps=" + tv.getCps() + " | " + tv.debugAnchor();
            /*
             * 锚点行为采样：一次调用内自己跑自动滚动并连续记录读数。
             * 外部逐次发 state 会被系统的 pause/resume 打断滚动，测不出漂移。
             */
            case "dragTest": {
                float w = Math.max(1, tv.getWidth()), h = Math.max(1, tv.getHeight());
                String r = tv.debugDragAnchor(
                        (float) a.optDouble("x1", w * 0.3),
                        (float) a.optDouble("y1", h * 0.5),
                        (float) a.optDouble("x2", w * 0.2),
                        (float) a.optDouble("y2", h * 0.5));
                Logger.i("debug", "dragTest " + r);
                return r;
            }
            case "probe": {
                final int n = Math.max(3, Math.min(40, a.optInt("times", 10)));
                final int gap = Math.max(100, Math.min(2000, a.optInt("gap", 400)));
                if (!MODE_AUTO.equals(mode)) setMode(MODE_AUTO);
                Logger.i("probe", "start n=" + n + " gap=" + gap + " " + tv.debugAnchor());
                for (int i = 0; i < n; i++) {
                    final int k = i;
                    uiHandler.postDelayed(() -> {
                        Logger.i("probe", k + "/" + n + " " + tv.debugAnchor());
                        if (k == n - 1) {
                            setMode(MODE_IDLE);
                            Logger.i("probe", "done");
                        }
                    }, (long) i * gap);
                }
                return "probe " + n + " 次 · 间隔 " + gap + "ms";
            }
            case "auto":
                setMode(MODE_AUTO);
                return "自动滚动";
            case "online":
                setMode(MODE_ONLINE);
                return "在线跟读" + (MODE_ONLINE.equals(mode) ? "" : "未启动");
            case "offline":
                setMode(MODE_OFFLINE);
                return "离线跟读" + (MODE_OFFLINE.equals(mode) ? "" : "未启动");
            case "stop":
                setMode(MODE_IDLE);
                return "待机";
            case "seekFwd":
                float dc = (float) a.optDouble("chars", seekChars);
                tv.seekBy(dc);
                syncMatcher();
                return "快进 " + String.format("%.2f", dc) + " 字";
            case "seekBack":
                float back = (float) a.optDouble("chars", seekChars);
                tv.seekBy(-back);
                syncMatcher();
                return "快退 " + String.format("%.2f", back) + " 字";
            case "speedUp":
                setCps(tv.getCps() + volStep);
                return String.format("%.2f 字/秒", tv.getCps());
            case "speedDown":
                setCps(tv.getCps() - volStep);
                return String.format("%.2f 字/秒", tv.getCps());
            case "setSeekChars":
                float v = (float) a.optDouble("value", seekChars);
                seekChars = Math.max(1f, Math.min(6f, Math.round(v / 0.05f) * 0.05f));
                seekChars = Math.round(seekChars * 100) / 100f;
                sbSeekChars.setProgress(Math.round((seekChars - 1f) / 0.05f));
                etSeekChars.setText(String.format("%.2f", seekChars));
                sp.edit().putFloat("seekChars", seekChars).apply();
                return "快进 " + String.format("%.2f", seekChars) + " 字";
            case "setVolStep":
                volStep = Math.max(0.05f, Math.min(1f, (float) a.optDouble("value", volStep)));
                volStep = Math.round(volStep * 100) / 100f;
                sbVolStep.setProgress(Math.round((volStep - 0.05f) / 0.05f));
                etVolStep.setText(String.format("%.2f", volStep));
                sp.edit().putFloat("volStep", volStep).apply();
                return "步长 " + String.format("%.2f", volStep);
            case "togglePlay":
                togglePlay();
                return "模式 " + mode;
            case "modeToggle":
                setMode(MODE_AUTO.equals(mode) ? MODE_OFFLINE : MODE_AUTO);
                return "模式 " + mode;
            case "setCps":
                setCps((float) a.optDouble("value", tv.getCps()));
                return String.format("%.1f 字/秒", tv.getCps());
            case "setSize":
                sbSize.setProgress(Math.round((float) a.optDouble("value", sizeSp)) - 20);
                onSliderChanged();
                return String.format("%.0f sp", sizeSp);
            case "setLine":
                sbLh.setProgress(Math.round(((float) a.optDouble("value", lhVal) - 1.1f) * 10));
                onSliderChanged();
                return String.format("%.1f 倍", lhVal);
            case "setAnchor":
                sbAx.setProgress(Math.round((float) a.optDouble("x", axVal)) - 5);
                sbAy.setProgress(Math.round((float) a.optDouble("y", ayVal)) - 10);
                onSliderChanged();
                return String.format("x=%.0f%% y=%.0f%%", axVal, ayVal);
            case "font":
                int fi = Math.max(0, Math.min(FONT_NAMES.length - 1, a.optInt("value", fontIdx)));
                spFont.setSelection(fi);
                return "字体 " + FONT_NAMES[fi];
            case "highlight":
                cbHl.setChecked(a.optBoolean("value", true));
                return "高亮 " + cbHl.isChecked();
            case "jump":
                tv.jumpToChar(a.optInt("char", 0));
                syncMatcher();
                return "跳到 " + a.optInt("char", 0);
            case "jump10":
                tv.seekToRatio(0.1f);
                syncMatcher();
                return "10%";
            case "jump90":
                tv.seekToRatio(0.9f);
                syncMatcher();
                return "90%";
            case "bind":
                for (PadConfig.Bind b : pad) {
                    if (b.id.equals(a.optString("id"))) {
                        b.action = a.optString("action", b.action);
                        savePad();
                        return b.id + "=" + b.action;
                    }
                }
                throw new Exception("没有这个键 id");
            case "page":
                page(a.optString("name", "settings"));
                return "页面 " + page;
            case "tip":
                tip(a.optString("text", "测试提示"));
                return "已提示";
            case "settings":
                togglePage("settings");
                return "设置面板 " + (panel.getVisibility() == View.VISIBLE ? "开" : "关");
            case "close":
                togglePage("close");
                return "已关闭面板";
            case "logtest":
                Logger.i("debug", "logtest " + tstamp());
                return "已写日志";
            default:
                throw new Exception("未知动作 " + action);
        }
    }

    private String tstamp() {
        return new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date());
    }

    /** 版本号只从清单读取，界面文字不会和 versionName 不同步 */
    private String verName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }
}
