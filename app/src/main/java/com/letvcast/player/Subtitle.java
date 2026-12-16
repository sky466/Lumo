package com.letvcast.player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 极简字幕解析器：SRT / WebVTT / ASS(SSA)。
 *
 * 为什么自己解析而不是用 ijkplayer 的字幕轨道：
 * 0.8.8 的 java 层没有 addTimedTextSource（只有 native 有），拿不到轨道；
 * 自己解析 + 自己渲染反而能同时支持「系统解码」引擎，字幕位置/大小也好调。
 *
 * ASS 只取 Dialogue 行的纯文本（去掉 {\...} 样式标签、\N 换行、\h 硬空格），
 * 不做特效排版。格式判定看文件头结构（[Script Info]/[Events]/WEBVTT），
 * SRT 台词里出现 "Dialogue:" 不会误判成 ASS。
 */
public final class Subtitle {

    /** 单行长度上限：超长行截断，防恶意字幕拖垮解析/渲染 */
    private static final int MAX_LINE = 4096;
    /** 条数上限 */
    private static final int MAX_CUES = 20000;

    public static class Cue {
        public final long start;
        public final long end;
        public final String text;

        Cue(long start, long end, String text) {
            this.start = start;
            this.end = end;
            this.text = text;
        }
    }

    private Subtitle() {
    }

    public static List<Cue> parse(String content) {
        List<Cue> cues = new ArrayList<Cue>();
        if (content == null || content.trim().isEmpty()) return cues;
        String text = content.replace("\r\n", "\n").replace('\r', '\n');
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        if (looksLikeAss(text)) {
            parseAss(text, cues);
        } else {
            parseSrt(text, cues);
        }
        Collections.sort(cues, new Comparator<Cue>() {
            @Override
            public int compare(Cue a, Cue b) {
                return a.start < b.start ? -1 : (a.start > b.start ? 1 : 0);
            }
        });
        return cues;
    }

    /**
     * 按文件头结构判 ASS：头部（前 8KB）出现 [Script Info] / [V4+ Styles] /
     * [Events] 段头才算。SRT/VTT 台词里写了 Dialogue: 不触发。
     */
    private static boolean looksLikeAss(String text) {
        String head = text.length() > 8192 ? text.substring(0, 8192) : text;
        String lower = head.toLowerCase(Locale.ROOT);
        if (lower.startsWith("webvtt")) return false;
        return lower.contains("[script info]")
                || lower.contains("[v4+ styles]")
                || lower.contains("[v4 styles]")
                || lower.contains("[events]");
    }

    /** SRT 与 VTT 共用一个解析：靠 "-->" 定位，时间分隔符兼容 "," 和 "." */
    private static void parseSrt(String text, List<Cue> out) {
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length && out.size() < MAX_CUES; i++) {
            String line = lines[i].trim();
            if (!line.contains("-->")) continue;
            int arrow = line.indexOf("-->");
            long start = parseTime(line.substring(0, arrow).trim());
            String rest = line.substring(arrow + 3).trim();
            int sp = rest.indexOf(' ');
            String endStr = sp > 0 ? rest.substring(0, sp) : rest;
            long end = parseTime(endStr);
            StringBuilder sb = new StringBuilder();
            int j = i + 1;
            while (j < lines.length && !lines[j].trim().isEmpty()) {
                String cleaned = stripTags(truncate(lines[j]));
                if (!cleaned.isEmpty()) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(cleaned);
                }
                j++;
            }
            i = j;
            if (end > start && sb.length() > 0) out.add(new Cue(start, end, sb.toString()));
        }
    }

    private static void parseAss(String text, List<Cue> out) {
        String[] lines = text.split("\n");
        // [Events] 段的 Format 行决定字段顺序，默认标准顺序
        int startIdx = 1, endIdx = 2, textIdx = 9, fieldCount = 10;
        boolean inEvents = false;
        for (String raw : lines) {
            if (out.size() >= MAX_CUES) break;
            String line = truncate(raw).trim();
            String lower = line.toLowerCase(Locale.ROOT);
            if (line.startsWith("[")) {
                inEvents = lower.equals("[events]");
                continue;
            }
            if (inEvents && lower.startsWith("format:")) {
                String[] fields = line.substring("format:".length()).split(",");
                fieldCount = fields.length;
                for (int i = 0; i < fields.length; i++) {
                    String f = fields[i].trim().toLowerCase(Locale.ROOT);
                    if (f.equals("start")) startIdx = i;
                    else if (f.equals("end")) endIdx = i;
                    else if (f.equals("text")) textIdx = i;
                }
                continue;
            }
            if (!line.startsWith("Dialogue:")) continue;
            String body = line.substring("Dialogue:".length());
            // Text 是最后一个字段且可含逗号：按 fieldCount 切，Text 之后的不再切
            String[] parts = splitLimit(body, ',', fieldCount);
            if (parts.length <= Math.max(textIdx, Math.max(startIdx, endIdx))) continue;
            long start = parseTime(parts[startIdx].trim());
            long end = parseTime(parts[endIdx].trim());
            String content = cleanAssText(parts[textIdx]);
            if (end > start && !content.trim().isEmpty()) {
                out.add(new Cue(start, end, content.trim()));
            }
        }
    }

    /** 按分隔符切成至多 limit 段（最后一段保留剩余全部内容） */
    private static String[] splitLimit(String s, char sep, int limit) {
        List<String> parts = new ArrayList<String>();
        int from = 0;
        while (parts.size() < limit - 1) {
            int idx = s.indexOf(sep, from);
            if (idx < 0) break;
            parts.add(s.substring(from, idx));
            from = idx + 1;
        }
        parts.add(s.substring(from));
        return parts.toArray(new String[parts.size()]);
    }

    private static String cleanAssText(String s) {
        String t = stripTags(s);
        t = t.replace("\\N", "\n").replace("\\n", "\n");
        t = t.replace("\\h", " ");
        return decodeEntities(t);
    }

    /**
     * 线性扫描剥标签：<...> 与 {...}。不用正则，避免无闭合符超长行的回溯。
     * 无闭合的 < 或 { 保留原样（台词里可能真有小于号）。
     */
    private static String stripTags(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '<' || c == '{') {
                char close = c == '<' ? '>' : '}';
                int end = s.indexOf(close, i + 1);
                // 标签不能跨太长，太长说明不是标签
                if (end > i && end - i <= 200) {
                    i = end + 1;
                    continue;
                }
            }
            sb.append(c);
            i++;
        }
        return decodeEntities(sb.toString()).trim();
    }

    /** 基本 HTML 实体：&amp; &lt; &gt; &quot; &apos; &nbsp; 与数字实体 */
    private static String decodeEntities(String s) {
        if (s == null || s.indexOf('&') < 0) return s == null ? "" : s;
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '&') {
                int semi = s.indexOf(';', i + 1);
                if (semi > i && semi - i <= 10) {
                    String ent = s.substring(i + 1, semi);
                    String decoded = null;
                    if (ent.equals("amp")) decoded = "&";
                    else if (ent.equals("lt")) decoded = "<";
                    else if (ent.equals("gt")) decoded = ">";
                    else if (ent.equals("quot")) decoded = "\"";
                    else if (ent.equals("apos")) decoded = "'";
                    else if (ent.equals("nbsp")) decoded = " ";
                    else if (ent.startsWith("#x") || ent.startsWith("#X")) {
                        try {
                            decoded = String.valueOf((char) Integer.parseInt(ent.substring(2), 16));
                        } catch (Exception ignored) {
                        }
                    } else if (ent.startsWith("#")) {
                        try {
                            decoded = String.valueOf((char) Integer.parseInt(ent.substring(1)));
                        } catch (Exception ignored) {
                        }
                    }
                    if (decoded != null) {
                        sb.append(decoded);
                        i = semi + 1;
                        continue;
                    }
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() > MAX_LINE ? s.substring(0, MAX_LINE) : s;
    }

    /** 支持 00:01:02,500 / 0:01:02.50 / 01:02.5 */
    static long parseTime(String s) {
        if (s == null) return 0;
        String t = s.trim().replace(',', '.');
        String[] hms = t.split(":");
        try {
            if (hms.length == 3) {
                return (long) (Double.parseDouble(hms[0]) * 3600000
                        + Double.parseDouble(hms[1]) * 60000
                        + Double.parseDouble(hms[2]) * 1000);
            } else if (hms.length == 2) {
                return (long) (Double.parseDouble(hms[0]) * 60000
                        + Double.parseDouble(hms[1]) * 1000);
            }
            return 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 找到当前时间对应的字幕；重叠时取最新开始的一句；找不到返回 null */
    public static String textAt(List<Cue> cues, long positionMs) {
        if (cues == null || cues.isEmpty()) return null;
        String best = null;
        for (int i = 0; i < cues.size(); i++) {
            Cue c = cues.get(i);
            if (positionMs < c.start) break;
            if (positionMs <= c.end) best = c.text;   // 后开始的覆盖先开始的
        }
        return best;
    }
}
