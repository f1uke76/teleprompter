package com.f1uke76.teleprompter;

/**
 * 语音识别结果 → 讲稿位置 的匹配器。
 *
 * 策略（与网页版同一套思路，改动过的地方在注释里）：
 *  - 讲稿侧先做「去标点归一化」，得到 nText 与 norm→原文下标表，识别文本同样归一化；
 *  - 只允许**向前**匹配：在 [当前位置-4, 当前位置+240] 的窗口里找；
 *  - 从最长的后缀开始试（最多 14 字），命中即推进；越长越可靠；
 *  - 单字兜底只允许紧邻 ≤4 字，避免同字跨句乱跳。
 */
public class Matcher {

    private final ScriptParser.Doc doc;
    private String nText = "";
    private int[] nMap = new int[0];
    private int cursor = 0;                 // 已确认到的「原文」字符位置
    private String lastFed = "";             // 上一句喂进来的（避免重复推进）

    public Matcher(ScriptParser.Doc d) {
        doc = d;
        buildNorm();
    }

    public void reset(int c) { cursor = Math.max(0, Math.min(doc.text.length(), c)); lastFed = ""; }

    public int cursor() { return cursor; }

    private void buildNorm() {
        String t = doc.text;
        StringBuilder sb = new StringBuilder(t.length());
        int cnt = 0;
        for (int i = 0; i < t.length(); i++) if (keep(t.charAt(i))) cnt++;
        nMap = new int[cnt];
        int k = 0;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (keep(c)) {
                sb.append(Character.toLowerCase(c));
                nMap[k++] = i;
            }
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

    /** 原文下标 → 归一化下标（找不到就返回最近的） */
    private int normPosOf(int orig) {
        int lo = 0, hi = nMap.length - 1, ans = 0;
        while (lo <= hi) {
            int m = (lo + hi) >>> 1;
            if (nMap[m] <= orig) { ans = m; lo = m + 1; } else hi = m - 1;
        }
        return ans;
    }

    /**
     * 喂入一次识别结果。
     * @return 匹配到的新位置（原文字符下标，可直接喂给 TeleprompterView.setVoiceTarget）；
     *         没匹配到返回 -1。
     */
    public int feed(String asrText) {
        String s = norm(asrText);
        if (s.length() < 2 || nText.isEmpty()) return -1;
        if (s.equals(lastFed)) return -1;        // 同一句重复上报（part 未变）：不再推进
        lastFed = s;

        int cNorm = normPosOf(cursor);

        int maxLen = Math.min(s.length(), 14);
        for (int len = maxLen; len >= 3; len--) {
            // 越短越容易撞车：短串只允许紧邻前跳，长串放宽
            int maxAhead = len >= 8 ? 140 : (len >= 5 ? 45 : 14);
            int to = Math.min(nText.length(), cNorm + maxAhead);
            // 起点放到「只为让位置前进」的最靠后处：累积式识别结果（今天→今天天气→…）
            // 的后缀本来就覆盖当前位置，若仍从 cNorm-3 起扫，长句一过 17 字就会永远扫不到。
            int fromL = Math.max(0, cNorm - len + 1);
            // 从 fromL 往后扫，第一个命中就是「离当前位置最近」的那处
            int idx = indexOf(s.substring(s.length() - len), fromL, to);
            if (idx >= 0) {
                cursor = nMap[idx + len - 1] + 1;
                return cursor - 1;
            }
        }
        /*
         * 模糊定位：识别里有错字/漏字时，上面按后缀精确匹配会整段失效
         *（实测 10% 错字只跟到 62%）。这里在前进窗口内找「最像」的位置：
         * 10 字容 2 处不同、6 字容 1 处不同，取相似度最高且最靠前的一处。
         */
        int[] qs = {10, 6};
        int[] tol = {2, 1};
        for (int t = 0; t < qs.length; t++) {
            int qlen = qs[t];
            if (s.length() < qlen) break;
            String q = s.substring(s.length() - qlen);
            int fromF = Math.max(0, cNorm - qlen + 1);
            int toF = Math.min(nText.length() - qlen, cNorm + (qlen >= 10 ? 60 : 20));
            int bestIdx = -1, bestHit = -1;
            for (int i = fromF; i <= toF; i++) {
                int hit = 0;
                for (int k = 0; k < qlen; k++) {
                    if (nText.charAt(i + k) == q.charAt(k)) hit++;
                }
                if (hit > bestHit) { bestHit = hit; bestIdx = i; }
                if (hit == qlen) break;
            }
            if (bestIdx >= 0 && bestHit >= qlen - tol[t]) {
                cursor = nMap[bestIdx + qlen - 1] + 1;
                return cursor - 1;
            }
        }

        // 两字：只认紧邻
        int to2 = Math.min(nText.length(), cNorm + 10);
        int i2 = indexOf(s.substring(s.length() - 2), Math.max(0, cNorm - 1), to2);
        if (i2 >= 0) {
            cursor = nMap[i2 + 1] + 1;
            return cursor - 1;
        }        // 单字兜底：只认紧邻
        int to1 = Math.min(nText.length(), cNorm + 6);
        int i1 = indexOf(s.substring(s.length() - 1), Math.max(0, cNorm), to1);
        if (i1 >= 0) {
            cursor = nMap[i1] + 1;
            return cursor - 1;
        }
        return -1;
    }

    private int indexOf(String needle, int from, int to) {
        if (needle.isEmpty() || to <= from) return -1;
        int last = Math.min(to, nText.length()) - needle.length();
        for (int i = from; i <= last; i++) {
            if (nText.startsWith(needle, i)) return i;
        }
        return -1;
    }
}
