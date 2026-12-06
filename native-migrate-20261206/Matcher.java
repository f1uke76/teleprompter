package com.f1uke76.teleprompter;

import java.util.ArrayList;

/**
 * 语音识别结果 → 讲稿位置 的匹配器。
 *
 * 与网页版 v0.22 的 findTokenMatch 同一套策略（原来这里是字符级后缀匹配，
 * 短串允许前跳 14 字、长串 140 字，同音词一撞就跳到别的句子上去）：
 *
 *  1) 长锚点（6~30 词）：局部窗口 [cursor-m-4, cursor+40] 精确匹配，有前进立即采用；
 *  2) 中锚点（3~5 词）：同窗口；
 *  3) 短锚点（1~2 词）：**只允许紧邻**（cursor-1 ~ cursor+3），绝不跨句跳；
 *  4) 全局重同步：只有连续 ≥10 词强匹配才允许大跳（真跳读/漏读）；
 *  5) 全失败时用字符级兜底，但窗口收紧到 ±30 字，且最短 4 字 —— 宁可不跟，也不乱跳。
 *
 * 词元切分沿用 ScriptParser：汉字一字一词，英文/数字连续成词，标点不算。
 */
public class Matcher {

    private final ScriptParser.Doc doc;

    private String[] tokText = new String[0];   // 每个词元的归一化文本
    private int tokCursor = 0;                  // 下一个待匹配的词元（单调前进）
    private int lastTok = -1;                   // 上次确认到的词元
    private String lastFed = "";                // 上次喂进来的识别文本（去重）

    /* 字符级兜底用的归一化全文 */
    private String nText = "";
    private int[] nMap = new int[0];

    public Matcher(ScriptParser.Doc d) {
        doc = d == null ? new ScriptParser.Doc() : d;
        build();
    }

    public void reset(int c) {
        int n = doc.text.length();
        int cc = Math.max(0, Math.min(n, c));
        lastFed = "";
        lastTok = -1;
        tokCursor = tokIndexOfChar(cc);
        if (tokCursor < 0) tokCursor = 0;
    }

    public int cursor() {
        return lastTok >= 0 && lastTok < doc.toks.size() ? doc.toks.get(lastTok).s : 0;
    }

    private void build() {
        int tn = doc.toks.size();
        tokText = new String[tn];
        for (int i = 0; i < tn; i++) {
            ScriptParser.Token t = doc.toks.get(i);
            tokText[i] = norm(doc.text.substring(t.s, t.e));
        }
        StringBuilder sb = new StringBuilder();
        int cnt = 0;
        for (int i = 0; i < doc.text.length(); i++) if (keep(doc.text.charAt(i))) cnt++;
        nMap = new int[cnt];
        int k = 0;
        for (int i = 0; i < doc.text.length(); i++) {
            char c = doc.text.charAt(i);
            if (keep(c)) { sb.append(Character.toLowerCase(c)); nMap[k++] = i; }
        }
        nText = sb.toString();
    }

    private static boolean keep(char c) {
        if (Character.isLetterOrDigit(c)) return true;
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF);
    }

    public static String norm(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (keep(c)) b.append(Character.toLowerCase(c));
        }
        return b.toString();
    }

    /** 识别文本 → 词元序列（与 ScriptParser 同一套切分） */
    private static ArrayList<String> tokenize(String s) {
        ArrayList<String> out = new ArrayList<>();
        int i = 0, n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (keep(c)) {
                if (isCJK(c)) { out.add(String.valueOf(Character.toLowerCase(c))); i++; }
                else {
                    int j = i + 1;
                    while (j < n && keep(s.charAt(j)) && !isCJK(s.charAt(j))) j++;
                    out.add(s.substring(i, j).toLowerCase());
                    i = j;
                }
            } else i++;
        }
        return out;
    }

    private static boolean isCJK(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF);
    }

    private int tokIndexOfChar(int c) {
        int lo = 0, hi = doc.toks.size() - 1, ans = -1;
        while (lo <= hi) {
            int m = (lo + hi) >>> 1;
            if (doc.toks.get(m).s <= c) { ans = m; lo = m + 1; } else hi = m - 1;
        }
        return ans;
    }

    private int normPosOf(int orig) {
        int lo = 0, hi = nMap.length - 1, ans = 0;
        while (lo <= hi) {
            int m = (lo + hi) >>> 1;
            if (nMap[m] <= orig) { ans = m; lo = m + 1; } else hi = m - 1;
        }
        return ans;
    }

    private boolean matchAt(int s, ArrayList<String> seq) {
        int m = seq.size();
        if (s < 0 || s + m > tokText.length) return false;
        for (int k = 0; k < m; k++) {
            if (!seq.get(k).equals(tokText[s + k])) return false;
        }
        return true;
    }

    private ArrayList<String> tail(ArrayList<String> t, int m) {
        return new ArrayList<>(t.subList(t.size() - m, t.size()));
    }

    /**
     * 喂入一次识别结果。
     * @return 匹配到的原文位置（该词的首字下标）；没匹配到返回 -1。
     */
    public int feed(String asrText) {
        if (asrText == null) return -1;
        String raw = asrText.trim();
        if (raw.isEmpty()) return -1;
        if (raw.equals(lastFed)) return -1;      // 结果没变：不重复推进
        lastFed = raw;

        ArrayList<String> t = tokenize(raw);
        if (t.isEmpty() || tokText.length == 0) return -1;

        int N = tokText.length, L = t.size();

        int cur = -1, matched = 0;

        /* ① 长锚点 6~30 词：局部窗口精确匹配，有前进立即采用 */
        for (int m = Math.min(30, L); m >= 6 && cur < 0; m--) {
            ArrayList<String> seq = tail(t, m);
            int from = Math.max(0, tokCursor - m - 4);
            int to = Math.min(N - 1, tokCursor + 40);
            int behind = -1;
            for (int s = from; s + m - 1 <= to; s++) {
                if (matchAt(s, seq)) {
                    if (s + m > tokCursor) { cur = s + m - 1; matched = m; break; }
                    behind = s + m - 1;               // 没前进：记最靠后的一处
                }
            }
            if (cur < 0 && behind >= 0) { cur = behind; matched = m; }
        }

        /* ② 中锚点 3~5 词：同窗口 */
        for (int m = Math.min(5, L); m >= 3 && cur < 0; m--) {
            ArrayList<String> seq = tail(t, m);
            int from = Math.max(0, tokCursor - m - 4);
            int to = Math.min(N - 1, tokCursor + 40);
            for (int s = from; s + m - 1 <= to; s++) {
                if (matchAt(s, seq)) { cur = s + m - 1; matched = m; break; }
            }
        }

        /* ③ 单/双词：只允许紧邻前进（最多 +3 词），绝不跨句跳 */
        for (int m = Math.min(2, L); m >= 1 && cur < 0; m--) {
            ArrayList<String> seq = tail(t, m);
            int lo = Math.max(0, tokCursor - 1), hi = Math.min(N - 1, tokCursor + 3);
            for (int s = lo; s + m - 1 <= hi; s++) {
                if (matchAt(s, seq)) { cur = s + m - 1; matched = m; break; }
            }
        }

        /* ④ 全局重同步：只有连续 ≥10 词强匹配才允许大跳 */
        if (cur < 0 && L >= 10) {
            for (int m = Math.min(24, L); m >= 10 && cur < 0; m--) {
                ArrayList<String> seq = tail(t, m);
                for (int s = Math.max(0, tokCursor); s + m - 1 < N; s++) {
                    if (matchAt(s, seq)) { cur = s + m - 1; matched = m; break; }
                }
                if (cur < 0) {
                    for (int s = 0; s + m - 1 < N; s++) {
                        if (matchAt(s, seq)) { cur = s + m - 1; matched = m; break; }
                    }
                }
            }
        }

        /* ⑤ 字符级兜底：窗口 ±30 字、最短 4 字，宁可不跟也不乱跳 */
        if (cur < 0) {
            String s = norm(raw);
            if (s.length() >= 4) {
                int cNorm = normPosOf(lastTok >= 0 ? doc.toks.get(lastTok).s : 0);
                int qlen = Math.min(10, s.length());
                String q = s.substring(s.length() - qlen);
                int from = Math.max(0, cNorm - 30);
                int to = Math.min(nText.length() - qlen, cNorm + 30);
                for (int i = from; i <= to; i++) {
                    if (nText.startsWith(q, i)) {
                        int k = tokIndexAtNorm(i + qlen - 1);
                        if (k >= 0) { cur = k; matched = 4; }
                        break;
                    }
                }
            }
        }

        if (cur < 0) return -1;

        /* 只允许前进；强匹配（≥10 词）才接受回退，避免同音词来回跳 */
        if (lastTok >= 0 && cur < lastTok - 1 && matched < 10) return -1;
        if (cur == lastTok) return -1;

        lastTok = cur;
        tokCursor = Math.max(tokCursor, cur + 1);
        return doc.toks.get(cur).s;
    }

    /** 归一化下标 → 词元下标 */
    private int tokIndexAtNorm(int nIdx) {
        if (nIdx < 0 || nIdx >= nMap.length) return -1;
        return tokIndexOfChar(nMap[nIdx]);
    }
}
