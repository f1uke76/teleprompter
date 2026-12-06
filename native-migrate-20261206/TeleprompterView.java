package com.f1uke76.teleprompter;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.os.SystemClock;
import android.os.Vibrator;
import android.view.Choreographer;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

/**
 * 提词器核心视图：原生绘制「每句一行 + 行内连续左滑 + 纵向平滑上移」。
 *
 * 位置模型：posChar 是「浮点字符下标」，所有模式（自动滚动 / 语音跟读 / 快进滑行）
 * 都只改这一个量，渲染从它派生 —— 所以三种方式观感完全一致，不会一格一格跳。
 */
public class TeleprompterView extends View implements Choreographer.FrameCallback {

    public interface Listener {
        void onTick(float frac, int line, int lineCount);   // 进度
        void onAutoEnd();
        void onTextSizeChanged(float sizeSp);               // 双指捏合改字号
        void onAnchorChanged(float xRatio, float yRatio);   // 拖锚点
        void onAnchorDragStart();                           // 长按进入拖锚点（震动+准星）
    }

    private ScriptParser.Doc doc = new ScriptParser.Doc();

    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pHl = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pNext = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBar = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pAnchor = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rTmp = new RectF();

    /* —— 触控 —— */
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private final Vibrator vibrator;
    private boolean anchorDrag;      // 长按高亮后进入：拖动改锚点
    private boolean scaling;

    private float textSizePx;
    private float lineSpacing = 1.45f;
    private int lastActiveLine = -1;      // 上一帧的出列行，换行时恢复左对齐
    private int dragAxis;                 // 0 未定 1 横向（句内进度）2 纵向（按句滑动）
    private float dragStartScroll, dragAccumY;
    private float anchorDownX, anchorDownY, anchorBaseX, anchorBaseY;  // 长按起点 → 锚点基准（相对拖动，不瞬移）
    private boolean dragPausedAuto, dragWasAuto;
    private float anchorXRatio = 0.18f;
    private float anchorYRatio = 0.42f;
    private boolean highlightOn = true;
    private Typeface typeface = Typeface.create("sans-serif", Typeface.NORMAL);

    /* —— 运行状态 —— */
    private float posChar = 0f;
    private float desiredChar = 0f;
    private float scrollPos = 0f;
    private int activeLine, activeTok = -1;
    private boolean autoScroll, voiceOn;
    private float cps = 3.0f;
    private long lastFrameNs;
    private boolean looping;

    /* —— 跟读推进（对齐网页版 v0.3 跟随引擎：匀速自由轮 + 识别只做缓慢纠偏）——
       旧写法每来一次识别结果就让 posChar 猛追目标，追到就停，于是「冲一下、停一下」，
       这正是网页版注释里说的那种一顿一顿。改成按估算语速匀速走，识别只用来纠偏。 */
    private float rateCps;        // 语速估计（字/秒），由识别推进速率低通而来
    private float vDrive;         // 驱动速度（字/秒），限幅变化率后跟随 rateCps
    private float vApplied;       // 实际施加速度（再低通一次，纠偏不冲击画面）
    private long lastAdvMs;       // 最近一次识别推进的时刻（停顿判定）
    private long lastVoiceLog;    // 跟读诊断日志节流

    private Seek seek;                     // 快进/快退滑行
    private Listener listener;
    private float lastReported = -1;

    private static class Seek {
        float from, to;
        long t0;
        long dur;
        boolean done;
    }

    public TeleprompterView(Context c) {
        super(c);
        textSizePx = sp(32);
        setBackgroundColor(Color.parseColor("#0E1117"));
        pText.setColor(Color.parseColor("#E8EDF6"));
        pText.setTypeface(typeface);
        pText.setTextSize(textSizePx);
        pHl.setColor(Color.parseColor("#66F2B429"));
        pNext.setColor(Color.parseColor("#2A8AA9FF"));
        pBar.setColor(Color.parseColor("#FFF2B429"));
        pAnchor.setColor(Color.parseColor("#3DA9FC"));
        pAnchor.setStrokeWidth(2f);

        vibrator = (Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE);
        scaleDetector = new ScaleGestureDetector(c, scaleListener);
        gestureDetector = new GestureDetector(c, gestureListener);
        setKeepScreenOn(true);
    }

    private float sp(float v) { return v * getResources().getDisplayMetrics().scaledDensity; }

    /* ================= 对外 API ================= */

    public void setListener(Listener l) { listener = l; }

    public void setDoc(ScriptParser.Doc d) {
        doc = d == null ? new ScriptParser.Doc() : d;
        posChar = 0; desiredChar = 0; scrollPos = 0; activeLine = 0; activeTok = -1;
        lastActiveLine = -1;
        seek = null; autoScroll = false; voiceOn = false;
        relayout();              // 内部已重算当前行锚点与词元
        invalidate();
        report(true);
    }

    public ScriptParser.Doc getDoc() { return doc; }

    public void relayout() {
        pText.setTypeface(typeface);
        pText.setTextSize(textSizePx);
        float aX = anchorXpx();
        for (ScriptParser.Line ln : doc.lines) {
            int len = ln.e - ln.s;
            ln.cx = new float[len + 1];
            float acc = 0;
            for (int k = 0; k < len; k++) {
                ln.cx[k] = acc;
                acc += pText.measureText(doc.text, ln.s + k, ln.s + k + 1);
            }
            ln.cx[len] = acc;
            ln.w = acc;
            ln.tx = aX;                 // 未读到的行：行首对齐锚点
            ln.txT = aX;
            ln.pending = false;
        }
        /* 网页版 applyAnchor()：重排后当前行要由当前字符重算，高亮词重新贴回锚点。
           否则字号/锚点/旋转一变，当前行就退回行首对齐，锚点看起来「没固定」。 */
        updateActive(true);
        invalidate();
    }

    public void setTextSizeSp(float v) {
        textSizePx = sp(v);
        pText.setTextSize(textSizePx);
        relayout();
    }

    public void setLineSpacing(float v) { lineSpacing = v; invalidate(); }

    public void setAnchor(float xRatio, float yRatio) {
        anchorXRatio = clamp(xRatio, 0.05f, 0.6f);
        anchorYRatio = clamp(yRatio, 0.1f, 0.85f);
        relayout();
    }

    public void setHighlight(boolean on) { highlightOn = on; invalidate(); }

    public void setCps(float v) { cps = clamp(v, 0.5f, 20f); }

    public float getCps() { return cps; }

    public void setTypeface(Typeface tf) { typeface = tf; relayout(); }

    public boolean isAuto() { return autoScroll; }

    public boolean isVoice() { return voiceOn; }

    public float posChar() { return posChar; }

    public int charCount() { return doc.text.length(); }

    /* ---- 自动滚动 ---- */
    public void startAuto() {
        if (doc.text.isEmpty()) return;
        if (posChar >= doc.text.length() - 1) posChar = 0;
        desiredChar = posChar;
        autoScroll = true;
        voiceOn = false;
        seek = null;
        rateCps = 0f; vDrive = 0f; vApplied = 0f; lastAdvMs = 0;
        ensureLoop();
    }

    public void stopAuto() { autoScroll = false; }

    /* ---- 语音跟读 ---- */
    public void startVoice() {
        if (doc.text.isEmpty()) return;
        voiceOn = true;
        autoScroll = false;
        seek = null;
        desiredChar = posChar;
        /* 跟读从静止起步：语速未知，先按自动滚动速度起，等识别推进再纠正 */
        rateCps = 0f;
        vDrive = 0f;
        vApplied = 0f;
        lastAdvMs = 0;
        ensureLoop();
    }

    public void stopVoice() { voiceOn = false; }

    /**
     * 识别结果 → 目标位置（字符下标）。
     * 这里只记「读到哪了」，并顺手估算语速；画面由 doFrame 按估算速度匀速推进，
     * 不直接追这个值（直追就会一冲一停，网页版 v0.3 已经踩过）。
     */
    public void setVoiceTarget(int charIdx) {
        if (!voiceOn || seek != null) return;
        int n = doc.text.length();
        if (charIdx < 0) return;
        if (charIdx >= n) charIdx = n - 1;
        if (charIdx <= desiredChar) return;          // 只前进，别被识别抖动拉回去

        long now = SystemClock.uptimeMillis();
        if (lastAdvMs > 0) {
            float dt = (now - lastAdvMs) / 1000f;
            if (dt > 0.06f && dt < 5f) {
                float inst = (charIdx - desiredChar) / dt;
                if (inst >= 0.6f && inst <= 16f) {   // 过滤不可能的跳变（对齐网页版 updateRate 上限）
                    /* 第一次估到语速就直接采用：从 0 慢慢爬会让画面头几秒明显偏慢，
                       越落越多，看起来像「不跟读」 */
                    if (rateCps <= 0f) { rateCps = inst; vDrive = inst; }
                    /* 网页版 sensParams().tauRate = 3.0 - 2.5*sens，sens=0.30 → 2.25s */
                    else rateCps += (inst - rateCps) * (1f - (float) Math.exp(-dt / 2.25f));
                }
            }
        }
        lastAdvMs = now;
        desiredChar = charIdx;
    }

    /* ---- 位置控制 ---- */
    public void jumpToChar(int c) {
        int n = doc.text.length();
        if (n == 0) return;
        c = Math.max(0, Math.min(n - 1, c));
        posChar = c;
        desiredChar = c;
        seek = null;
        updateActive(true);             // 立刻把该行横向归位（不然停在行首）
        scrollPos = targetScroll();
        invalidate();
        report(true);
    }

    /** 快进/快退：按字符滑过去（缓入缓出），三种模式下都能用 */
    /** 快进/快退：按字符滑过去（支持 0.05 精度的小字数） */
    public void seekBy(float chars) {
        int n = doc.text.length();
        if (n == 0) return;
        float to = clamp(posChar + chars, 0, n - 1);
        float d = Math.abs(to - posChar);
        if (d < 0.01f) return;
        Seek s = new Seek();
        s.from = posChar;
        s.to = to;
        s.t0 = System.currentTimeMillis();
        s.dur = (long) Math.max(340, Math.min(1400, 340 + d * 16));
        seek = s;
        autoScroll = false;
        if (voiceOn) desiredChar = to;
        ensureLoop();
    }

    public void seekToRatio(float ratio) {
        int c = (int) (clamp(ratio, 0, 1) * (doc.text.length() - 1));
        jumpToChar(c);
    }

    /* ================= 循环 ================= */

    private void ensureLoop() {
        if (looping) return;
        looping = true;
        lastFrameNs = 0;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override
    public void doFrame(long frameTimeNs) {
        looping = false;
        float dt = lastFrameNs == 0 ? 0.016f : (frameTimeNs - lastFrameNs) / 1e9f;
        lastFrameNs = frameTimeNs;
        if (dt > 0.1f) dt = 0.1f;

        int n = doc.text.length();
        boolean active = n > 0 && (autoScroll || voiceOn || seek != null);
        if (active) {
            if (seek != null) {
                float t = (System.currentTimeMillis() - seek.t0) / (float) seek.dur;
                if (t >= 1f) { t = 1f; seek.done = true; }
                float e = t * t * (3 - 2 * t);          // smoothstep：两端速度为 0
                posChar = seek.from + (seek.to - seek.from) * e;
                if (seek.done) {
                    posChar = seek.to;
                    desiredChar = seek.to;
                    seek = null;
                }
            } else if (autoScroll && n > 0) {
                posChar += cps * dt;
                if (posChar >= n - 1) {
                    posChar = n - 1;
                    autoScroll = false;
                    if (listener != null) listener.onAutoEnd();
                }
                desiredChar = posChar;
            } else if (voiceOn) {
                /*
                 * 跟读推进 = 网页版 v0.22「离线跟读」那套 advancePrediction，整段迁移过来。
                 * 网页版顺滑的关键不是「追识别结果」，而是：
                 *   ① 预滚：画面目标 = 实测位置 + leadSec 秒 × 语速（约领先 3 字），
                 *      识别哪怕慢半拍，画面也在匀速走 —— 这是 App 原来缺的核心一环；
                 *   ② 匀速自由轮：按估算语速走，不逐条追 partial；
                 *   ③ 缓慢纠偏：v = drive + err*gain，速度再低通 τ≈1.24s；
                 *   ④ 软拉兜底：落后/超前过多用 0.35 系数软拉，不硬夹位（不瞬移）。
                 * 保留两条 App 实测必要的离线适配（离线 Vosk 的 partial 比 Web Speech 稀疏）：
                 *   - 首次估到语速直接采用（否则起步爬升太慢，头几秒明显落后）；
                 *   - 停顿判定放宽到 2.5s，且已追平才停车（1.2s 会让画面几乎不动）。
                 */
                long now = SystemClock.uptimeMillis();
                float targetV = clamp(rateCps > 0 ? rateCps : cps, 0.8f, 12f);
                vDrive = targetV;

                /* 网页版 leadTokens() = min(14, rateTok*leadSec)、leadSec=0.65 */
                float lead = Math.min(14f, rateCps * 0.65f);
                float goal = Math.min(n - 1, desiredChar + lead);
                float err = goal - posChar;

                boolean idle = lastAdvMs > 0 && (now - lastAdvMs) > 2500;
                /* lastAdvMs==0 = 还没收到任何识别结果：人还没开口时画面不能自己跑 */
                float drive = (lastAdvMs == 0 || (idle && err < 0.5f)) ? 0f : vDrive;

                /* 网页版 v = drive + err*gain（sens=0.30 → gain≈0.465），限幅 0~2×vDrive */
                float gain = 0.465f;
                float v = drive > 0 ? drive + err * gain : 0f;
                if (v < 0) v = 0;
                float vmax = 2f * Math.max(vDrive, 0.5f);
                /* 追赶余量保底：识别一次跳 3~4 字时，2×vDrive 可能不够，留 drive+3 的下限 */
                vmax = Math.max(vmax, drive + 3f);
                if (v > vmax) v = vmax;

                /* 网页版速度低通 τ = 1.6 - 1.2*sens（sens=0.30 → 1.24s） */
                if (drive <= 0) vApplied = 0f;
                else {
                    float tau = 1.24f;
                    vApplied += (v - vApplied) * (1f - (float) Math.exp(-dt / tau));
                }
                posChar += vApplied * dt;

                /* 网页版软拉：lo = actual-1、hi = max(goal,actual)+3，系数 0.35 */
                float lo = Math.max(0f, desiredChar - 1.0f);
                if (posChar < lo) posChar += (lo - posChar) * 0.35f;
                float hi = Math.min(n - 1, Math.max(goal, desiredChar) + 3.0f);
                if (posChar > hi) posChar += (hi - posChar) * 0.35f;

                /* 诊断日志（0.5s 一行）：含预滚量，跟读不动时看这行就知道卡在哪一环 */
                if (now - lastVoiceLog > 500) {
                    lastVoiceLog = now;
                    Logger.i("voice", String.format(java.util.Locale.US,
                            "rate=%.1f lead=%.1f goal=%.0f drive=%.1f v=%.2f err=%.1f pos=%.1f des=%.0f idle=%b",
                            rateCps, lead, goal, drive, vApplied, err, posChar, desiredChar, idle));
                }
            }
            posChar = clamp(posChar, 0, Math.max(0, n - 1));

            // 纵向平滑（一阶低通，约 90ms 到位，连续不跳行）
            float target = targetScroll();
            float a = Math.min(1f, dt / 0.09f);
            scrollPos += (target - scrollPos) * a;

            updateActive();
            report(false);
        }

        /* 各行 tx 朝目标滑过去（换行“滑回锚点”，对齐网页版 stepHorizontal） */
        stepHorizontal(dt);

        invalidate();
        if (autoScroll || voiceOn || seek != null || hasPending()) {
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    /**
     * 横向平滑：每行 tx 朝 txT 一阶趋近（τ≈45ms）。
     * 换行后上一行是「滑回」锚点、字号/锚点变化也是滑过去，不会瞬跳一下。
     * 限速取 8000px/s：手机字号大（一个汉字可能 100~420px），网页版那个 900px/s
     * 在高语速下会让 tx 追不上目标、画面像卡住，这里必须放宽，只用来挡极端跳变。
     */
    private void stepHorizontal(float dt) {
        float a = Math.min(1f, dt / 0.045f);
        float maxStep = 8000f * dt;
        for (int i = 0; i < doc.lines.size(); i++) {
            ScriptParser.Line ln = doc.lines.get(i);
            if (!ln.pending) continue;
            float d = ln.txT - ln.tx;
            if (Math.abs(d) < 0.1f) {
                ln.tx = ln.txT;
                ln.pending = false;
            } else {
                float step = d * a;
                if (Math.abs(step) > maxStep) step = (step > 0 ? 1f : -1f) * maxStep;
                ln.tx += step;
            }
        }
    }

    private boolean hasPending() {
        for (int i = 0; i < doc.lines.size(); i++) if (doc.lines.get(i).pending) return true;
        return false;
    }

    /** 每帧重算当前行、当前词元、各行的横向偏移 */
    private void updateActive() { updateActive(false); }

    /** @param immediate true = 直接到位（跳转/重排/拖锚点）；false = 交给 stepHorizontal 滑过去 */
    private void updateActive(boolean immediate) {
        if (doc.lines.isEmpty()) return;
        int c = (int) Math.floor(posChar);
        int li = ScriptParser.lineOfChar(doc, c);
        activeLine = clampInt(li, 0, doc.lines.size() - 1);
        /*
         * 排版规则（与网页版 v0.22 一致）：句子默认左边对齐锚点，
         * 只有「正在滚动」的这一句出列向左走；一旦滚过换到下一句，立刻恢复左对齐，
         * 和还没滚到的句子长得一样。之前只设当前行、从不复位，读过的句子会一直歪着。
         * 复位也走平滑（网页版改 txT 由 stepHorizontal 滑回去），否则换行瞬间会“跳一下”。
         */
        if (lastActiveLine >= 0 && lastActiveLine != activeLine
                && lastActiveLine < doc.lines.size()) {
            ScriptParser.Line prev = doc.lines.get(lastActiveLine);
            prev.txT = anchorXpx();
            if (immediate) { prev.tx = prev.txT; prev.pending = false; }
            else prev.pending = true;
        }
        lastActiveLine = activeLine;
        ScriptParser.Line ln = doc.lines.get(activeLine);
        /*
         * 锚点固定（对齐网页版 anchorWordX）：把「当前浮点字符位置」的 x 平移到锚点。
         * 之前误把 fracInLine() 的 0..1 比例传进 xAt()（它要的是 0..len 字符下标），
         * 结果永远只取第一个字宽插值，高亮词根本不贴锚点 —— 核心功能丢失。
         */
        float inLine = posChar - ln.s;
        ln.txT = anchorXpx() - xAt(ln, inLine);
        if (immediate) {
            ln.tx = ln.txT;
            ln.pending = false;
        } else {
            /* 跟读时 posChar 每帧连续变化，目标跟着连续变，平滑几乎不产生滞后；
               换行那一下的目标跳变会被它吸收成一次滑动，而不是瞬跳 */
            ln.pending = true;
        }
        int ti = ScriptParser.tokenAtOrBefore(doc, c);
        /* 光标正好落在词边界（吸附到句首就是这样）：取本行的下一个词，
           否则会取到上一行最后一个词，导致高亮整行不显示 */
        if (ti >= 0 && ti + 1 < doc.toks.size()) {
            ScriptParser.Token nx = doc.toks.get(ti + 1);
            if (nx.line == activeLine) {
                ScriptParser.Token cur = doc.toks.get(ti);
                if (cur.e <= c) ti++;
            }
        }
        activeTok = ti;
    }

    private float fracInLine(ScriptParser.Line ln) {
        int len = ln.e - ln.s;
        if (len <= 0) return 0;
        return clamp((posChar - ln.s) / len, 0, 1);
    }

    private float targetScroll() {
        if (doc.lines.isEmpty()) return 0;
        float lineH = lineHeight();
        int c = (int) Math.floor(posChar);
        int li = ScriptParser.lineOfChar(doc, c);
        li = clampInt(li, 0, doc.lines.size() - 1);
        float frac = fracInLine(doc.lines.get(li));
        return li * lineH + frac * lineH;
    }

    /* ================= 绘制 ================= */

    private float lineHeight() {
        return pText.getFontSpacing() * lineSpacing;
    }

    private float anchorXpx() { return getWidth() * anchorXRatio; }

    private float anchorYpx() { return getHeight() * anchorYRatio; }

    /** 行内浮点字符位置 c（0..len）对应的 x（相对行首）—— 与网页版 xAt() 同一算法：字符左边界插值 */
    private float xAt(ScriptParser.Line ln, float c) {
        int len = ln.e - ln.s;
        if (len <= 0 || ln.cx == null) return 0;
        float cc = clamp(c, 0, len);
        int i0 = (int) Math.floor(cc);
        int i1 = Math.min(i0 + 1, len);
        float f = cc - i0;
        return ln.cx[i0] + (ln.cx[i1] - ln.cx[i0]) * f;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (doc.lines.isEmpty() || doc.text.isEmpty()) {
            pText.setColor(Color.parseColor("#8892A6"));
            canvas.drawText("点上面「打开」选 docx/txt，或「粘贴」输入讲稿", 40,
                    getHeight() * 0.42f, pText);
            pText.setColor(Color.parseColor("#E8EDF6"));
            return;
        }
        if ((activeTok < 0 && !doc.toks.isEmpty()) || activeLine < 0 || activeLine >= doc.lines.size()) updateActive();

        float lineH = lineHeight();
        float baseY = anchorYpx();
        float asc = pText.ascent(), desc = pText.descent();
        int first = Math.max(0, (int) ((scrollPos - baseY - lineH) / lineH));
        int last = Math.min(doc.lines.size() - 1, (int) ((scrollPos + getHeight() - baseY) / lineH) + 1);
        if (first < 0) first = 0;

        for (int i = first; i <= last; i++) {
            ScriptParser.Line ln = doc.lines.get(i);
            float cy = baseY + i * lineH - scrollPos;
            if (cy < -lineH * 2 || cy > getHeight() + lineH * 2) continue;
            float baseline = cy - (asc + desc) * 0.5f;
            float x = ln.tx;

            boolean isActive = (i == activeLine);
            /*
             * 当前词高亮（与网页版 v0.19 一致）：高亮块贴在**当前词**上，随文字一起走。
             * 它的作用是「跟读时提示现在识别到哪个词」，所以必须跟着词移动，不能钉在锚点上。
             * 锚点是另一回事：文字行按当前字符对齐锚点（见 updateActive），由 tx 负责。
             */
            if (highlightOn && isActive && activeTok >= 0 && activeTok < doc.toks.size()) {
                ScriptParser.Token t = doc.toks.get(activeTok);
                if (t.line == i) {
                    int a = t.s - ln.s, b = t.e - ln.s, len = ln.e - ln.s;
                    if (a >= 0 && b <= len && ln.cx != null) {
                        float x1 = x + ln.cx[a];
                        float x2 = x + ln.cx[b];
                        float pad = textSizePx * 0.08f;
                        rTmp.set(x1 - pad, cy - lineH * 0.5f + 2, x2 + pad, cy + lineH * 0.5f - 2);
                        canvas.drawRoundRect(rTmp, textSizePx * 0.16f, textSizePx * 0.16f, pHl);
                        // 下沿色条：暗色背景上比纯底色更好认
                        canvas.drawRect(x1 - pad * 0.5f, rTmp.bottom - textSizePx * 0.10f,
                                x2 + pad * 0.5f, rTmp.bottom, pBar);
                    }
                }
            }

            pText.setColor(isActive ? Color.parseColor("#FFFFFF") : Color.parseColor("#7C879B"));
            canvas.drawText(doc.text, ln.s, ln.e, x, baseline, pText);

            // 行末渐隐，提示后面还有内容
            if (isActive) {
                pText.setColor(Color.parseColor("#0E1117"));
            }
        }
        pText.setColor(Color.parseColor("#E8EDF6"));

        /* 长按高亮后进入锚点调整：给一个可见的十字准星反馈 */
        if (anchorDrag) {
            float d = getResources().getDisplayMetrics().density;
            float ax = anchorXpx(), ay = anchorYpx();
            float r = 12f * d, arm = 26f * d;
            pAnchor.setStyle(Paint.Style.STROKE);
            canvas.drawCircle(ax, ay, r, pAnchor);
            canvas.drawLine(ax - arm, ay, ax + arm, ay, pAnchor);
            canvas.drawLine(ax, ay - arm, ax, ay + arm, pAnchor);
        }
    }

    /* ================= 触摸手势 ================= */

    /** 双指捏合：缩放字号 */
    private final ScaleGestureDetector.SimpleOnScaleGestureListener scaleListener =
            new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScaleBegin(ScaleGestureDetector d) {
                    scaling = true;
                    anchorDrag = false;
                    return true;
                }

                @Override
                public boolean onScale(ScaleGestureDetector d) {
                    float sizeSp = textSizePx / getResources().getDisplayMetrics().scaledDensity;
                    sizeSp = clamp(sizeSp * d.getScaleFactor(), 20f, 140f);
                    setTextSizeSp(sizeSp);
                    if (listener != null) listener.onTextSizeChanged(sizeSp);
                    return true;
                }

                @Override
                public void onScaleEnd(ScaleGestureDetector d) {
                    scaling = false;
                }
            };

    /** 单击跳转 / 拖动改进度 / 长按高亮进入锚点拖动 */
    private final GestureDetector.SimpleOnGestureListener gestureListener =
            new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onSingleTapUp(MotionEvent e) {
                    if (anchorDrag || scaling) return true;
                    int c = charAtPoint(e.getX(), e.getY());
                    if (c >= 0) jumpToChar(c);
                    return true;
                }

                @Override
                public void onLongPress(MotionEvent e) {
                    if (scaling) return;
                    /* 长按当前行任意位置即可进入「拖锚点」：震动 + 十字准星给出反馈。
                       直接拖动不会先触发长按（有位移就取消），所以不会误改锚点。 */
                    int c = charAtPoint(e.getX(), e.getY());
                    if (c < 0 || ScriptParser.lineOfChar(doc, c) != activeLine) {
                        Logger.d("touch", "长按不在当前行，忽略 c=" + c + " active=" + activeLine);
                        return;
                    }
                    anchorDrag = true;
                    anchorDownX = e.getX(); anchorDownY = e.getY();
                    /* 拖动期间不让父容器（外面可能还有可滚容器）抢走 MOVE，
                       否则会收到 CANCEL，锚点只动一下就断 */
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    anchorBaseX = anchorXpx(); anchorBaseY = anchorYpx();
                    buzz();
                    invalidate();
                    if (listener != null) listener.onAnchorDragStart();
                }

                @Override
                public boolean onScroll(MotionEvent e1, MotionEvent e2,
                                        float distanceX, float distanceY) {
                    if (scaling) return true;
                    if (anchorDrag) return true;   // 锚点拖动由 onTouchEvent 直接处理（长按后 GestureDetector 不再回调本方法）
                    /* 第一次移动时判定主轴：横 → 句内进度；纵 → 按句滑动 */
                    if (dragAxis == 0) {
                        float ax = Math.abs(distanceX), ay = Math.abs(distanceY);
                        if (ax > ay * 1.2f) dragAxis = 1;
                        else if (ay > ax * 1.2f) dragAxis = 2;
                        else return true;
                        dragStartScroll = scrollPos;
                        dragAccumY = 0;
                        if (dragAxis == 2 && !dragPausedAuto) {
                            dragWasAuto = autoScroll;
                            autoScroll = false;      // 手动滑动期间暂停自动滚动，松手再续
                            dragPausedAuto = true;
                        }
                    }
                    if (dragAxis == 1) dragProgress(distanceX, distanceY);
                    else slideLines(distanceY);
                    return true;
                }
            };

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int act = e.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN) dragAxis = 0;
        scaleDetector.onTouchEvent(e);
        gestureDetector.onTouchEvent(e);
        /*
         * 锚点拖动必须在这里自己处理 MOVE：
         * GestureDetector 一旦回调 onLongPress，内部就置 mInLongPress = true，
         * 之后所有 ACTION_MOVE 都被它跳过、不再回调 onScroll。
         * 之前把拖动写在 onScroll 里，所以「有提示、有震动，但拖不动」。
         */
        if (anchorDrag && act == MotionEvent.ACTION_MOVE && e.getPointerCount() == 1) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            dragAnchorTo(e.getX(), e.getY());
            return true;
        }
        if (act == MotionEvent.ACTION_POINTER_DOWN) anchorDrag = false;   // 双指捏合优先
        if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
            if (anchorDrag) {
                anchorDrag = false;
                invalidate();
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                Logger.i("touch", "锚点拖动结束 x=" + Math.round(anchorXRatio * 100f) + "%");
            }
            if (dragAxis == 2) snapToLine();
            dragAxis = 0;
        }
        return true;
    }

    /** 是否点在当前行（高亮所在行）的文字范围里 */
    private boolean isOnActiveLine(float x, float y) {
        int c = charAtPoint(x, y);
        return c >= 0 && ScriptParser.lineOfChar(doc, c) == activeLine;
    }

    @SuppressWarnings("deprecation")
    private void buzz() {
        if (vibrator == null) return;
        try { vibrator.vibrate(35); } catch (Throwable ignored) { }
    }

    /**
     * 上下拖动：文字跟手上下走（像歌词一样整屏滑动），松手吸附到整句句首。
     * 之后自动滚动就从这一句开头继续 —— 「滑到哪句就从哪句开始」。
     */
    private void slideLines(float dy) {
        if (doc.lines.isEmpty()) return;
        dragAccumY += dy;
        float lineH = lineHeight();
        float max = Math.max(0, (doc.lines.size() - 1) * lineH);
        scrollPos = clamp(dragStartScroll + dragAccumY, 0, max);
        int li = clampInt(Math.round(scrollPos / lineH), 0, doc.lines.size() - 1);
        if (listener != null) {
            float frac = doc.text.isEmpty() ? 0
                    : doc.lines.get(li).s / Math.max(1f, doc.text.length() - 1);
            listener.onTick(frac, li, doc.lines.size());
        }
        invalidate();
    }

    /** 松手：吸附到最近一句的句首，并从这里继续 */
    private void snapToLine() {
        if (doc.lines.isEmpty()) return;
        float lineH = lineHeight();
        int li = clampInt(Math.round(scrollPos / lineH), 0, doc.lines.size() - 1);
        ScriptParser.Line ln = doc.lines.get(li);
        posChar = ln.s;
        desiredChar = posChar;
        seek = null;
        updateActive(true);
        scrollPos = li * lineH;
        invalidate();
        report(true);
        if (dragPausedAuto) {
            autoScroll = dragWasAuto;
            dragPausedAuto = false;
            if (autoScroll) ensureLoop();
        }
        Logger.i("touch", "吸附到第 " + (li + 1) + " 句首，继续=" + autoScroll);
    }

    /** 左右拖 = 行内进度；上下拖 = 按句滑动后吸附。直接跟手，不叠滑行动画 */
    private void dragProgress(float dx, float dy) {
        int n = doc.text.length();
        if (n == 0 || activeLine < 0 || activeLine >= doc.lines.size()) return;
        ScriptParser.Line ln = doc.lines.get(activeLine);
        int len = ln.e - ln.s;
        float charW = len > 0 ? ln.w / len : textSizePx;
        // GestureDetector 的 distanceX/Y 是「起点 - 终点」：向左/向上滑为正，应让进度前进
        float dChars = dx / Math.max(1f, charW)
                + (dy / lineHeight()) * Math.max(1f, len);
        posChar = clamp(posChar + dChars, 0, n - 1);
        desiredChar = posChar;
        seek = null;
        updateActive(true);
        scrollPos = targetScroll();
        invalidate();
        report(true);
    }

    /**
     * 拖动锚点：锚点跟着手指平移，保持「长按点 ↔ 锚点」的相对位置，
     * 所以不会一按下去锚点就瞬移到手指下面。
     */
    private void dragAnchorTo(float x, float y) {
        float nx = anchorBaseX + (x - anchorDownX);
        float ny = anchorBaseY + (y - anchorDownY);
        anchorXRatio = clamp(nx / Math.max(1, getWidth()), 0.05f, 0.6f);
        anchorYRatio = clamp(ny / Math.max(1, getHeight()), 0.1f, 0.85f);
        reanchor();
        if (listener != null) listener.onAnchorChanged(anchorXRatio, anchorYRatio);
    }

    /** 只按新锚点重设各行 tx（拖动时每帧重排太慢，字宽数组不用重建） */
    private void reanchor() {
        float aX = anchorXpx();
        for (int i = 0; i < doc.lines.size(); i++) {
            ScriptParser.Line ln = doc.lines.get(i);
            ln.tx = aX;
            ln.txT = aX;
            ln.pending = false;      // 拖锚点要跟手，不能滞后
        }
        updateActive(true);          // 当前行由当前字符重新贴到新锚点
        invalidate();
    }

    @Override
    public boolean performClick() { return super.performClick(); }

    /** 调试：模拟「长按 (x1,y1) 后拖到 (x2,y2)」，走与真实拖动相同的代码路径 */
    public String debugDragAnchor(float x1, float y1, float x2, float y2) {
        anchorDownX = x1; anchorDownY = y1;
        anchorBaseX = anchorXpx(); anchorBaseY = anchorYpx();
        anchorDrag = true;
        dragAnchorTo(x2, y2);
        anchorDrag = false;
        return String.format(java.util.Locale.US, "ax=%.0f%% ay=%.0f%% | %s",
                anchorXRatio * 100f, anchorYRatio * 100f, debugAnchor());
    }

    /** 屏幕坐标 → 字符下标（点空白处返回 -1） */
    public int charAtPoint(float x, float y) {
        if (doc.lines.isEmpty()) return -1;
        float lineH = lineHeight();
        int i = Math.round((y - anchorYpx() + scrollPos) / lineH);
        if (i < 0 || i >= doc.lines.size()) {
            // 允许点在相邻行附近的空白：按最近行算
            i = clampInt(i, 0, doc.lines.size() - 1);
        }
        ScriptParser.Line ln = doc.lines.get(i);
        float lx = x - ln.tx;
        if (lx < -textSizePx || lx > ln.w + textSizePx) return -1;
        int len = ln.e - ln.s;
        int best = 0;
        float bd = Float.MAX_VALUE;
        for (int k = 0; k < len; k++) {
            float cx = (ln.cx[k] + ln.cx[k + 1]) * 0.5f;
            float d = Math.abs(cx - lx);
            if (d < bd) { bd = d; best = k; }
        }
        if (bd > textSizePx * 1.2f) return -1;
        return ln.s + best;
    }

    /* ================= 杂项 ================= */

    private void report(boolean force) {
        float frac = doc.text.isEmpty() ? 0 : posChar / Math.max(1, doc.text.length() - 1);
        if (!force && Math.abs(frac - lastReported) < 0.002f) return;
        lastReported = frac;
        if (listener != null) listener.onTick(frac, activeLine, doc.lines.size());
    }

    /** 锚点调试读数：锚点比例/像素、当前行偏移、高亮块位置（块跟随当前词） */
    public String debugAnchor() {
        ScriptParser.Line ln = (activeLine >= 0 && activeLine < doc.lines.size())
                ? doc.lines.get(activeLine) : null;
        float hlX = -1, hlW = -1, charX = -1;
        if (ln != null && ln.cx != null && activeTok >= 0 && activeTok < doc.toks.size()) {
            ScriptParser.Token t = doc.toks.get(activeTok);
            if (t.line == activeLine) {
                int a = Math.max(0, Math.min(ln.cx.length - 1, t.s - ln.s));
                int b = Math.max(0, Math.min(ln.cx.length - 1, t.e - ln.s));
                hlX = ln.tx + ln.cx[a];
                hlW = ln.cx[b] - ln.cx[a];
            }
            int ci = Math.max(0, Math.min(ln.cx.length - 1, (int) Math.floor(posChar) - ln.s));
            charX = ln.tx + ln.cx[ci];
        }
        return String.format(java.util.Locale.US,
                "anchorX=%.0f%%(%.0fpx) viewW=%d pos=%.1f line=%d s=%d inLine=%.1f tx=%.1f charX=%.1f hlX=%.1f hlW=%.1f drift=%.1f xAt=%.1f cx[c]=%.1f",
                anchorXRatio * 100f, anchorXpx(), getWidth(), posChar, activeLine,
                ln == null ? -1 : ln.s,
                ln == null ? -1f : (posChar - ln.s), ln == null ? 0f : ln.tx, charX, hlX, hlW,
                charX < 0 ? 0f : (charX - anchorXpx()),
                ln == null ? -1f : xAt(ln, posChar - ln.s),
                ln == null || ln.cx == null ? -1f
                        : ln.cx[Math.max(0, Math.min(ln.cx.length - 1, (int) Math.floor(posChar) - ln.s))]);
    }

    private static float clamp(float v, float a, float b) { return v < a ? a : (v > b ? b : v); }

    private static int clampInt(int v, int a, int b) { return v < a ? a : (v > b ? b : v); }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        relayout();
    }
}
