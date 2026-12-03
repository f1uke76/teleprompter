package com.f1uke76.teleprompter;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 讲稿解析与排版：docx/txt 取文本 → 断句 → 短句拼行 → 词元切分。
 *
 * 排版约定与网页版一致：
 *  - 按句末标点断句，一句话独占一行、不换行；
 *  - 过短的句子（词元 < 20）与下一句拼成一行（最多 3 句 / 34 词元，不跨段）；
 *  - 词元：中文按单字、英文/数字按词；标点不算词元，但**字符位置仍算**（横向滚动按字符）。
 */
public class ScriptParser {

    public static class Token {
        public int s, e;      // 在全文中的字符区间 [s, e)
        public int line;
    }

    public static class Line {
        public int s, e;          // 字符区间
        public int t0, t1;        // 词元下标区间 [t0, t1]
        public float[] cx;        // 行内每个字符左边缘的 x（相对行首）
        public float w;           // 行宽（px）
        public float tx;          // 当前横向偏移（px），使 anchorX = tx + cx[i]
        public float txT;         // 目标横向偏移：tx 每帧朝它滑过去，换行“滑回锚点”而不是瞬跳
        public boolean pending;   // tx 还没走到 txT
        public int sentences;     // 本行拼了几句
        public int para;          // 段落下标
    }

    public static class Doc {
        public String text = "";
        public final ArrayList<Token> toks = new ArrayList<>();
        public final ArrayList<Line> lines = new ArrayList<>();
        public int[] lineOfChar = new int[0];   // 字符 → 行（供点击/跟读反查）
    }

    /* ================= docx / txt ================= */

    public static String textFromDocx(InputStream in) {
        String xml = null;
        try {
            ZipInputStream zis = new ZipInputStream(in);
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if ("word/document.xml".equals(e.getName())) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = zis.read(buf)) > 0) bos.write(buf, 0, n);
                    xml = new String(bos.toByteArray(), "UTF-8");
                    break;
                }
            }
            zis.close();
        } catch (Exception ignored) {
        }
        if (xml == null) return "";
        // 按段落切开，每段里的 <w:t> 文本拼起来
        StringBuilder sb = new StringBuilder();
        String[] paras = xml.split("</w:p>");
        for (String para : paras) {
            // 注意：必须写成 <w:t> 或 <w:t 属性>，否则会误匹配 <w:tabs>/<w:tc> 之类标签
            Matcher m = Pattern.compile("<w:t(?:\\s[^>]*)?>(.*?)</w:t>", Pattern.DOTALL).matcher(para);
            StringBuilder line = new StringBuilder();
            while (m.find()) line.append(unescape(m.group(1)));
            if (line.length() > 0) {
                sb.append(line).append('\n');
            } else {
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    public static String textFromTxt(InputStream in) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            String s = new String(bos.toByteArray(), "UTF-8");
            if (s.indexOf('\uFFFD') >= 0) s = new String(bos.toByteArray(), "GBK");
            return s;
        } catch (Exception e) {
            return "";
        }
    }

    private static String unescape(String s) {
        if (s.indexOf('&') < 0) return s;
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&amp;", "&");
    }

    /* ================= 排版 ================= */

    private static boolean isCJK(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0xF900 && c <= 0xFAFF);
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '\'';
    }

    private static boolean isSentenceEnd(char c) {
        return c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == '；'
                || c == ';' || c == '…' || c == '\n';
    }

    private static boolean isClosing(char c) {
        return c == '”' || c == '’' || c == '」' || c == '』' || c == '）' || c == ')' || c == '】';
    }

    public static Doc build(String raw) {
        Doc d = new Doc();
        String text = raw == null ? "" : raw.replace("\r\n", "\n").replace('\r', '\n')
                .replace('\u00A0', ' ').trim();
        d.text = text;
        if (text.isEmpty()) return d;

        // 1) 断句（保留标点）
        ArrayList<int[]> sents = new ArrayList<>();      // [start,end)
        ArrayList<Integer> paraOf = new ArrayList<>();
        int para = 0, s = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                if (i > s) { sents.add(new int[]{s, i}); paraOf.add(para); }
                para++;
                s = i + 1;
                continue;
            }
            if (isSentenceEnd(c)) {
                int e = i + 1;
                while (e < text.length() && (isClosing(text.charAt(e)) || text.charAt(e) == '。')) e++;
                // 过长的句子（>140 字）在逗号处再切一次，避免一行宽到离谱
                if (e - s > 140) {
                    int cut = -1;
                    for (int k = s + 100; k < e; k++) {
                        char cc = text.charAt(k);
                        if (cc == '，' || cc == ',' || cc == '、') cut = k + 1;
                        if (cut > 0) break;
                    }
                    if (cut > s) { sents.add(new int[]{s, cut}); paraOf.add(para); s = cut; }
                }
                if (e > s) { sents.add(new int[]{s, e}); paraOf.add(para); }
                s = e;
                i = e - 1;
            }
        }
        if (s < text.length()) { sents.add(new int[]{s, text.length()}); paraOf.add(para); }

        // 2) 短句拼接成行
        ArrayList<int[]> lineRanges = new ArrayList<>();
        ArrayList<Integer> linePara = new ArrayList<>();
        ArrayList<Integer> lineSent = new ArrayList<>();
        int i = 0;
        while (i < sents.size()) {
            int st = sents.get(i)[0], en = sents.get(i)[1];
            int p = paraOf.get(i);
            int used = 1;
            while (used < 3 && i + used < sents.size()
                    && paraOf.get(i + used) == p
                    && countTokens(text, st, en) < 20
                    && countTokens(text, st, en) + countTokens(text, sents.get(i + used)[0], sents.get(i + used)[1]) <= 34) {
                en = sents.get(i + used)[1];
                used++;
            }
            lineRanges.add(new int[]{st, en});
            linePara.add(p);
            lineSent.add(used);
            i += used;
        }

        // 3) 词元 + 行结构
        d.lineOfChar = new int[text.length()];
        int tokIdx = 0;
        for (int li = 0; li < lineRanges.size(); li++) {
            Line ln = new Line();
            ln.s = lineRanges.get(li)[0];
            ln.e = lineRanges.get(li)[1];
            ln.para = linePara.get(li);
            ln.sentences = lineSent.get(li);
            ln.t0 = d.toks.size();
            for (int k = ln.s; k < ln.e; ) {
                char c = text.charAt(k);
                int ns;
                if (isCJK(c)) {
                    ns = k + 1;
                } else if (isWordChar(c)) {
                    ns = k + 1;
                    while (ns < ln.e && isWordChar(text.charAt(ns)) && !isCJK(text.charAt(ns))) ns++;
                } else {
                    k++;
                    continue;               // 标点/空格：不算词元
                }
                Token t = new Token();
                t.s = k; t.e = ns; t.line = li;
                d.toks.add(t);
                k = ns;
            }
            ln.t1 = d.toks.size() - 1;
            if (ln.t1 < ln.t0) {            // 整行没有词元（纯标点）：塞一个占位
                ln.t1 = ln.t0;
            }
            for (int c = ln.s; c < ln.e; c++) d.lineOfChar[c] = li;
            d.lines.add(ln);
            tokIdx = d.toks.size();
        }
        return d;
    }

    private static int countTokens(String text, int s, int e) {
        int n = 0;
        for (int k = s; k < e; ) {
            char c = text.charAt(k);
            if (isCJK(c)) { n++; k++; }
            else if (isWordChar(c)) {
                n++;
                k++;
                while (k < e && isWordChar(text.charAt(k)) && !isCJK(text.charAt(k))) k++;
            } else k++;
        }
        return n;
    }

    /** 字符位置 → 行号（越界夹紧） */
    public static int lineOfChar(Doc d, int c) {
        if (d.lineOfChar.length == 0) return 0;
        if (c < 0) c = 0;
        if (c >= d.lineOfChar.length) c = d.lineOfChar.length - 1;
        return d.lineOfChar[c];
    }

    /** 字符位置 → 词元下标（取 ≤c 的最后一个词元，找不到返回 -1） */
    public static int tokenAtOrBefore(Doc d, int c) {
        int lo = 0, hi = d.toks.size() - 1, ans = -1;
        while (lo <= hi) {
            int m = (lo + hi) >>> 1;
            if (d.toks.get(m).s <= c) { ans = m; lo = m + 1; } else hi = m - 1;
        }
        return ans;
    }
}
