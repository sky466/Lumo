package com.letvcast.player;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 配置持久化：保存当前连接配置 + 历史地址列表（SharedPreferences 存储，覆盖安装不丢失）
 */
public class Config {

    private static final String PREFS = "letv_player_config";
    private static final String KEY_MODE = "mode";
    private static final String KEY_HOST = "host";
    private static final String KEY_NAME = "name";
    private static final String KEY_SHARE = "share";
    private static final String KEY_USER = "user";
    private static final String KEY_PASS = "pass";
    private static final String KEY_HISTORY = "history";
    private static final String KEY_ENGINE = "engine";
    private static final String KEY_IN_PLAYBACK = "in_playback";
    private static final String KEY_ENGINE_SCHEMA = "engine_schema";
    private static final String KEY_INTRO_SKIP = "intro_skip_ms";
    private static final String KEY_OUTRO_SKIP = "outro_skip_ms";
    private static final String KEY_AUTO_CONNECT = "auto_connect";
    private static final String KEY_AUTO_CONNECT_ID = "auto_connect_id";
    private static final String KEY_HISTORY_BACKUP = "history_backup_corrupt";
    private static final String KEY_HISTORY_CORRUPT = "history_corrupt";
    private static final String KEY_RESUME_INDEX = "resume_index";
    private static final String KEY_PLAYBACK_ABNORMAL = "playback_abnormal";
    private static final String KEY_STORAGE_ASKED = "storage_permission_asked";
    private static final int RESUME_MAX = 200;
    private static final String KEY_SORT_KEY = "sort_key";
    private static final String KEY_SORT_DESC = "sort_desc";
    // v1.47 比例改成「适应屏幕 / 16:9 / 4:3 / 原始像素」（都不裁切），换 key 让老取值一律回到「适应屏幕」
    private static final String KEY_ASPECT = "aspect_v3";
    private static final String KEY_SUB_SIZE = "sub_size";
    private static final String KEY_SUB_POS = "sub_pos";
    private static final String KEY_SMB_PROTO = "smb_proto";
    private static final String KEY_THEME = "theme";
    private static final String KEY_THUMBS = "thumbs";
    // v1.43 语义变了（0=自动/1=总是Texture/2=总是Surface），换 key 免得把老值读成反义
    private static final String KEY_RENDER_MODE = "render_mode_v2";
    /** 引擎列表变更版本：变更时把用户的引擎选择重置到默认（最优）引擎 */
    public static final int ENGINE_SCHEMA = 145;

    /**
     * 播放引擎共 5 种（v1.44 恢复 VideoView 后定型）：
     * ijk 硬解 / ijk 软解 / 系统解码 / 系统解码+VideoView / ijk 软解 RGB32。
     * 编号只是历史顺序，不代表降级顺序；自动降级走 {@link #nextEngine(int)} 的单向链。
     */
    /** 引擎编号（历史顺序，勿按编号大小理解降级） */
    public static final int ENGINE_IJK_HW = 0;        // ijkplayer 硬解（mediacodec）
    public static final int ENGINE_IJK_SW = 1;        // ijkplayer 软解（全格式）
    public static final int ENGINE_MP = 2;            // 系统 MediaPlayer（可旋转/缩放）
    public static final int ENGINE_VIDEOVIEW = 3;     // 系统 MediaPlayer + VideoView（老电视最省，不能旋转）
    public static final int ENGINE_IJK_RV32 = 4;      // ijkplayer 软解 + RGB32 叠加层
    public static final int ENGINE_COUNT = 5;

    /** 引擎名（v1.48 精简）：只留「实际是什么」，不写优缺点，长按菜单里也只显示这一串 */
    public static final String[] ENGINE_NAMES = {
            "ijkplayer 硬解",
            "ijkplayer 软解",
            "系统解码",
            "系统解码 + VideoView",
            "ijkplayer 软解 RGB32"
    };

    /** 最近一次播放界面记录的屏幕信息（供诊断报告用） */
    public static volatile String lastScreenInfo = "-";

    /**
     * 没存过引擎时的默认值（v1.45）。
     *
     * 4K 面板 + 老芯片上，视频层每帧要处理的像素是 1080p 的 4 倍，
     * 实测「系统解码 + VideoView」（控件自己管 Surface，不走 View 合成）最稳，
     * 所以 4K 屏默认就用它；1080p 及以下仍然用 ijk 硬解（格式最全、最流畅）。
     */
    public static int defaultEngine(Context ctx) {
        try {
            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            if (Math.max(dm.widthPixels, dm.heightPixels) >= 2560) {
                return ENGINE_VIDEOVIEW;
            }
        } catch (Throwable ignored) {
        }
        return ENGINE_IJK_HW;
    }

    /**
     * 单向降级链（不环绕）：硬解→系统解码→VideoView；软解→RGB32→系统解码→VideoView。
     * VideoView 已是最省/最兼容的一档，失败返回 -1 表示无可降级。
     */
    public static int nextEngine(int cur) {
        switch (cur) {
            case ENGINE_IJK_HW: return ENGINE_MP;
            case ENGINE_IJK_SW: return ENGINE_IJK_RV32;
            case ENGINE_IJK_RV32: return ENGINE_MP;
            case ENGINE_MP: return ENGINE_VIDEOVIEW;
            case ENGINE_VIDEOVIEW:
            default: return -1;
        }
    }

    public static int getEngine(Context ctx) {
        int def = defaultEngine(ctx);
        int e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_ENGINE, def);
        if (e < 0 || e >= ENGINE_COUNT) e = def;
        return e;
    }

    public static void setEngine(Context ctx, int engine) {
        if (engine < 0 || engine >= ENGINE_COUNT) engine = ENGINE_IJK_HW;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_ENGINE, engine).commit();
    }

    public static int getEngineSchema(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_ENGINE_SCHEMA, 0);
    }

    public static void setEngineSchema(Context ctx, int v) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_ENGINE_SCHEMA, v).apply();
    }

    /* ==================== 片头/片尾：按文件夹生效 ====================
     * 同一个文件夹（同一部剧/同一批番）共用一套片头片尾；换文件夹互不影响。
     * key 用「文件夹相对路径」的 SHA-256 截断，避免中文长路径直接当 prefs key。
     */
    /** SHA-256 截断做 key：旧 hashCode+长度会碰撞串扰（v1.51 换 key，旧续播点/片头片尾重置一次） */
    private static String shaKey(String kind, String value) {
        String v = value == null ? "" : value;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest((kind + "\0" + v).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(kind).append('_');
            for (int i = 0; i < 16 && i < d.length; i++) {
                sb.append(Character.forDigit((d[i] >> 4) & 0xf, 16));
                sb.append(Character.forDigit(d[i] & 0xf, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return kind + "_" + Integer.toHexString(v.hashCode()) + "_" + v.length();
        }
    }

    private static String folderKey(String kind, String folder) {
        return shaKey(kind, folder == null ? "" : folder.trim());
    }

    public static long getIntroSkipMs(Context ctx, String folder) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(folderKey("trim_in", folder), 0L);
    }

    public static void setIntroSkipMs(Context ctx, String folder, long ms) {
        if (ms < 0) ms = 0;
        if (ms > 10 * 60 * 1000L) ms = 10 * 60 * 1000L;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(folderKey("trim_in", folder), ms).apply();
    }

    public static long getOutroSkipMs(Context ctx, String folder) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(folderKey("trim_out", folder), 0L);
    }

    public static void setOutroSkipMs(Context ctx, String folder, long ms) {
        if (ms < 0) ms = 0;
        if (ms > 10 * 60 * 1000L) ms = 10 * 60 * 1000L;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(folderKey("trim_out", folder), ms).apply();
    }

    /* ==================== 断点续播（按文件） ==================== */
    private static String resumeKey(String url) {
        return shaKey("resume", url == null ? "" : url);
    }

    public static long getResumeMs(Context ctx, String url) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(resumeKey(url), 0L);
    }

    /** ms<=0 表示清除该文件的续播点；条目封顶 RESUME_MAX，超出淘汰最旧的 */
    public static synchronized void setResumeMs(Context ctx, String url, long ms) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String key = resumeKey(url);
        List<String> index = new ArrayList<String>();
        String raw = sp.getString(KEY_RESUME_INDEX, "");
        if (raw != null && !raw.isEmpty()) {
            for (String k : raw.split("\n")) if (!k.isEmpty() && !k.equals(key)) index.add(k);
        }
        SharedPreferences.Editor e = sp.edit();
        if (ms <= 0) {
            e.remove(key);
        } else {
            e.putLong(key, ms);
            index.add(0, key);
            while (index.size() > RESUME_MAX) {
                e.remove(index.remove(index.size() - 1));
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String k : index) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(k);
        }
        e.putString(KEY_RESUME_INDEX, sb.toString());
        e.apply();
    }

    /* ==================== 继续观看（v1.45） ====================
     * 存最近播放的几条（文件名 / 地址 / 进度 / 总时长），主界面直接给一张卡片续播。
     * 用 JSON 数组存 prefs：条数很少（8 条封顶），不需要数据库。
     */
    private static final String KEY_CONTINUE = "continue_watch";
    private static final String KEY_CONTINUE_ENABLED = "continue_enabled";
    private static final String KEY_HIDE_LOCAL = "hide_local";
    private static final int CONTINUE_MAX = 8;

    public static class ContinueItem {
        public String url = "";
        public String name = "";
        public String host = "";       // 服务器地址（展示用）
        public String share = "";
        public String user = "";
        public String pass = "";
        public int mode;               // 0=SMB 1=WebDAV 2=本地
        public long pos;               // 看到哪儿
        public long dur;               // 总长（0 表示未知）
        public long at;                // 更新时间戳

        public String progressText() {
            return fmt(pos) + (dur > 0 ? " / " + fmt(dur) : "");
        }

        public int percent() {
            if (dur <= 0) return 0;
            int p = (int) (pos * 100 / dur);
            return p < 0 ? 0 : (p > 100 ? 100 : p);
        }

        private static String fmt(long ms) {
            if (ms < 0) ms = 0;
            long t = ms / 1000;
            long h = t / 3600, m = (t % 3600) / 60, sec = t % 60;
            if (h > 0) return String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, sec);
            return String.format(java.util.Locale.ROOT, "%02d:%02d", m, sec);
        }
    }

    /** 记录/更新一条「继续观看」；pos<=0 或者已播到 95% 以上自动从列表里移除 */
    /** 主界面「继续观看」卡片开关（设置里可关） */
    public static boolean isContinueEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_CONTINUE_ENABLED, true);
    }

    public static void setContinueEnabled(Context ctx, boolean v) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_CONTINUE_ENABLED, v).apply();
    }

    /** 隐藏本地存储：首页卡片 + 后端选片本地源一起隐藏（设置里可关） */
    public static boolean isLocalHidden(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_HIDE_LOCAL, false);
    }

    public static void setLocalHidden(Context ctx, boolean v) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_HIDE_LOCAL, v).apply();
    }

    public static synchronized void recordContinue(Context ctx, ContinueItem it) {
        if (it == null || it.url == null || it.url.isEmpty()) return;
        try {
            List<ContinueItem> list = getContinue(ctx, CONTINUE_MAX);
            // 先删掉旧记录（同一个地址只留一条）
            for (int i = list.size() - 1; i >= 0; i--) {
                if (it.url.equals(list.get(i).url)) list.remove(i);
            }
            boolean finished = it.dur > 0 && it.pos >= it.dur * 95 / 100;
            if (!finished && it.pos > 3000) {
                it.at = System.currentTimeMillis();
                list.add(0, it);
            }
            while (list.size() > CONTINUE_MAX) list.remove(list.size() - 1);
            saveContinue(ctx, list);
        } catch (Throwable ignored) {
        }
    }

    public static synchronized void removeContinue(Context ctx, String url) {
        try {
            List<ContinueItem> list = getContinue(ctx, CONTINUE_MAX);
            for (int i = list.size() - 1; i >= 0; i--) {
                if (list.get(i).url.equals(url)) list.remove(i);
            }
            saveContinue(ctx, list);
        } catch (Throwable ignored) {
        }
    }

    public static List<ContinueItem> getContinue(Context ctx, int limit) {
        List<ContinueItem> out = new ArrayList<ContinueItem>();
        try {
            String raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_CONTINUE, "");
            if (raw == null || raw.isEmpty()) return out;
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length() && out.size() < limit; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                ContinueItem it = new ContinueItem();
                it.url = o.optString("url", "");
                it.name = o.optString("name", "");
                it.host = o.optString("host", "");
                it.share = o.optString("share", "");
                it.user = o.optString("user", "");
                it.pass = o.optString("pass", "");
                it.mode = o.optInt("mode", 0);
                it.pos = o.optLong("pos", 0);
                it.dur = o.optLong("dur", 0);
                it.at = o.optLong("at", 0);
                if (!it.url.isEmpty()) out.add(it);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void saveContinue(Context ctx, List<ContinueItem> list) {
        try {
            JSONArray arr = new JSONArray();
            for (ContinueItem it : list) {
                JSONObject o = new JSONObject();
                o.put("url", it.url);
                o.put("name", it.name);
                o.put("host", it.host);
                o.put("share", it.share);
                o.put("user", it.user);
                o.put("pass", it.pass);
                o.put("mode", it.mode);
                o.put("pos", it.pos);
                o.put("dur", it.dur);
                o.put("at", it.at);
                arr.put(o);
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_CONTINUE, arr.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    private static final String KEY_HOLD_SPEED = "hold_speed";

    /** 长按屏幕加速的倍速，可选 2 / 3 / 4 倍，默认 3 */
    public static float getHoldSpeed(Context ctx) {
        float v = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(KEY_HOLD_SPEED, 3f);
        return (v == 2f || v == 3f || v == 4f) ? v : 3f;
    }

    public static void setHoldSpeed(Context ctx, float v) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat(KEY_HOLD_SPEED, v).apply();
    }

    /** 在 2× / 3× / 4× 之间轮换 */
    public static float nextHoldSpeed(Context ctx) {
        float v = getHoldSpeed(ctx);
        if (v == 2f) return 3f;
        if (v == 3f) return 4f;
        return 2f;
    }

    private static final String KEY_RESUME_ENABLED = "resume_enabled";

    /** 是否记忆播放进度（断点续播），默认开 */
    public static boolean isResumeEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_RESUME_ENABLED, true);
    }

    public static void setResumeEnabled(Context ctx, boolean v) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_RESUME_ENABLED, v).apply();
    }

    private static final String KEY_LAST_AUTO_CONNECT = "last_auto_connect_at";

    /** 上次「启动自动进服务器」的时间戳，用于防止返回主界面后又被自动弹进去 */
    public static long getLastAutoConnectAt(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_LAST_AUTO_CONNECT, 0L);
    }

    public static void setLastAutoConnectAt(Context ctx, long when) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(KEY_LAST_AUTO_CONNECT, when).apply();
    }

    /** 启动时自动连接指定服务器（默认关；目标按稳定 id 存，删目标自动关） */
    /** 手机后端（选片/推影片/装应用/日志）开关，默认开 */
    public static boolean isBackendEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("backend_enabled", true);
    }

    public static void setBackendEnabled(Context ctx, boolean v) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("backend_enabled", v).apply();
    }

    public static boolean isAutoConnect(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_CONNECT, false);
    }

    public static void setAutoConnect(Context ctx, boolean v) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        SharedPreferences.Editor e = sp.edit().putBoolean(KEY_AUTO_CONNECT, v);
        if (v && sp.getString(KEY_AUTO_CONNECT_ID, "").isEmpty()) {
            List<HistoryItem> list = getHistory(ctx);
            if (!list.isEmpty()) e.putString(KEY_AUTO_CONNECT_ID, list.get(0).id);
        }
        e.commit();
    }

    public static String getAutoConnectTargetId(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_AUTO_CONNECT_ID, "");
    }

    public static void setAutoConnectTargetId(Context ctx, String id) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_AUTO_CONNECT_ID, id == null ? "" : id).commit();
    }

    /** 存储权限是否已经问过（被拒后不要每次启动都弹） */
    public static boolean wasStoragePermissionAsked(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_STORAGE_ASKED, false);
    }

    public static boolean wasWritePermissionAsked(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean("write_perm_asked", false);
    }

    public static void markWritePermissionAsked(Context ctx) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("write_perm_asked", true).apply();
    }

    public static void markStoragePermissionAsked(Context ctx) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_STORAGE_ASKED, true).apply();
    }

    /** 字幕字号（sp）与位置（0 底部 1 中间 2 顶部） */
    public static float getSubtitleSize(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(KEY_SUB_SIZE, 26f);
    }

    public static void setSubtitleSize(Context ctx, float sp) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat(KEY_SUB_SIZE, sp).apply();
    }

    public static int getSubtitlePos(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_SUB_POS, 0);
    }

    public static void setSubtitlePos(Context ctx, int pos) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_SUB_POS, pos).apply();
    }

    /* ==================== 目录排序（全局一套设置） ==================== */
    public static final int SORT_NAME = 0;
    public static final int SORT_DATE = 1;
    public static final int SORT_SIZE = 2;
    public static final String[] SORT_NAMES = {"名称", "日期", "大小"};

    public static int getSortKey(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_SORT_KEY, SORT_NAME);
    }

    public static boolean isSortDesc(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SORT_DESC, false);
    }

    public static void setSort(Context ctx, int key, boolean desc) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_SORT_KEY, key).putBoolean(KEY_SORT_DESC, desc).apply();
    }

    public static String sortLabel(Context ctx) {
        int k = getSortKey(ctx);
        if (k < 0 || k >= SORT_NAMES.length) k = SORT_NAME;
        return SORT_NAMES[k] + (isSortDesc(ctx) ? " ↓" : " ↑");
    }

    /* ==================== 画面比例 / 旋转（记住上次选择） ==================== */
    /**
     * 画面比例（v1.47）：四档都是「先按本机屏幕算画面框，再把视频等比完整装进去」，
     * 任何一档都不裁切、不变形、不超出屏幕。
     * <ul>
     *   <li>0 适应屏幕（默认）：画面框 = 整块屏幕</li>
     *   <li>1 16:9：画面框 = 屏幕内能放下的最大 16:9 矩形（4:3 的设备上会上下加黑）</li>
     *   <li>2 4:3：画面框 = 屏幕内能放下的最大 4:3 矩形（16:9 设备上会左右加黑）</li>
     *   <li>3 原始像素：1:1 像素，屏幕装不下才等比缩小</li>
     * </ul>
     */
    public static final int ASPECT_FIT = 0;
    public static final int ASPECT_16_9 = 1;
    public static final int ASPECT_4_3 = 2;
    public static final int ASPECT_PIXEL = 3;
    public static final String[] ASPECT_NAMES = {"适应屏幕", "16:9", "4:3", "原始像素"};
    public static int getAspect(Context ctx) {
        int a = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_ASPECT, ASPECT_FIT);
        return (a < 0 || a >= ASPECT_NAMES.length) ? ASPECT_FIT : a;
    }

    public static void setAspect(Context ctx, int a) {
        if (a < 0 || a >= ASPECT_NAMES.length) a = ASPECT_FIT;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_ASPECT, a).apply();
    }

    /* ==================== 界面版本（用于一次性迁移旧偏好） ==================== */
    private static final String KEY_UI_SCHEMA = "ui_schema";
    /** 126：主界面改为「服务器卡片 + U 盘」布局，自动连接默认关闭 */
    public static final int UI_SCHEMA = 126;

    public static int getUiSchema(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_UI_SCHEMA, 0);
    }

    public static void setUiSchema(Context ctx, int v) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_UI_SCHEMA, v).apply();
    }

    /** 按稳定 id 替换某条服务器记录（编辑用）；记录已被删返回 false，不复活 */
    public static synchronized boolean updateHistoryById(Context ctx, String id, String name, int mode,
                                            String host, String share, String user, String pass) {
        if (id == null || id.isEmpty()) return false;
        List<HistoryItem> list = getHistory(ctx);
        int at = -1;
        for (int i = 0; i < list.size(); i++) {
            if (id.equals(list.get(i).id)) { at = i; break; }
        }
        if (at < 0) return false;
        HistoryItem item = new HistoryItem();
        item.id = id;
        item.mode = mode;
        item.name = name == null ? "" : name.trim();
        item.host = host == null ? "" : host;
        item.share = share == null ? "" : share;
        item.user = user == null ? "" : user;
        item.pass = pass == null ? "" : pass;
        list.remove(at);
        for (int i = list.size() - 1; i >= 0; i--) {
            HistoryItem h = list.get(i);
            if (h.mode == item.mode && eq(h.host, item.host)
                    && eq(h.share, item.share) && eq(h.user, item.user)) {
                list.remove(i);
            }
        }
        list.add(0, item);
        return writeHistory(ctx, list);
    }

    /** 按稳定 id 删除一条历史/服务器记录；删的正是自动连接目标时一并关掉自动连接 */
    public static synchronized void removeHistoryById(Context ctx, String id) {
        if (id == null || id.isEmpty()) return;
        List<HistoryItem> list = getHistory(ctx);
        for (int i = list.size() - 1; i >= 0; i--) {
            if (id.equals(list.get(i).id)) list.remove(i);
        }
        writeHistory(ctx, list);
        if (id.equals(getAutoConnectTargetId(ctx))) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_AUTO_CONNECT, false)
                    .putString(KEY_AUTO_CONNECT_ID, "").commit();
        }
    }

    public static HistoryItem findHistory(Context ctx, String id) {
        if (id == null || id.isEmpty()) return null;
        for (HistoryItem h : getHistory(ctx)) {
            if (id.equals(h.id)) return h;
        }
        return null;
    }

    public static boolean historyExists(Context ctx, String id) {
        return findHistory(ctx, id) != null;
    }

    public static String getEngineName(Context ctx) {
        return ENGINE_NAMES[getEngine(ctx)];
    }

    /** SMB 协议偏好文案（设置里一行点按切换） */
    public static final String[] SMB_PROTO_NAMES = {"自动", "SMB2/3", "SMB1"};

    public static int getSmbProtocol(Context ctx) {
        int v = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_SMB_PROTO, 0);
        return (v < 0 || v > 2) ? 0 : v;
    }

    /** 主题：0 = 深色（影院），1 = 浅色（白天） */
    /* ==================== 视频渲染方式 ====================
     * 0 = 自动：平常 SurfaceView，旋转/缩放时切 TextureView
     * 1 = 总是 TextureView；2 = 总是 SurfaceView（最省，不能旋转/缩放）
     */
    public static final int RENDER_AUTO = 0;       // 平常 SurfaceView（硬件叠加，最流畅），旋转/缩放时自动切 TextureView
    public static final int RENDER_TEXTURE = 1;    // 始终 TextureView（所有机型统一，但 4K 面板上合成开销大）
    public static final int RENDER_SURFACE = 2;    // 始终 SurfaceView（最省 GPU，不能旋转/缩放）

    public static final String[] RENDER_NAMES = {"自动", "TextureView", "SurfaceView"};

    public static int getRenderMode(Context ctx) {
        int v = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_RENDER_MODE, RENDER_AUTO);
        return (v < 0 || v > 2) ? RENDER_AUTO : v;
    }

    public static void setRenderMode(Context ctx, int v) {
        if (v < 0 || v > 2) v = RENDER_AUTO;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_RENDER_MODE, v).apply();
    }

    public static int getTheme(Context ctx) {
        int v = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_THEME, 0);
        return v == 1 ? 1 : 0;
    }

    public static void setTheme(Context ctx, int v) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_THEME, v == 1 ? 1 : 0).apply();
    }

    public static void setSmbProtocol(Context ctx, int v) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_SMB_PROTO, v).apply();
        SmbClient.protocolPreference = v;
    }

    /**
     * 播放中标志：进入播放前置 true，正常退出置 false。
     * 若应用重启时发现还是 true，说明上一次播放进程是被杀死/闪退的，
     * 这时自动切到下一个播放引擎（自愈式降级）。
     */
    public static boolean isInPlayback(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_IN_PLAYBACK, false);
    }

    public static void setInPlayback(Context ctx, boolean v) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_IN_PLAYBACK, v).commit();
    }

    /** 播放中后台线程异常标志：下次启动自愈判定用（判定后清除） */
    public static boolean isPlaybackAbnormal(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_PLAYBACK_ABNORMAL, false);
    }

    public static void setPlaybackAbnormal(Context ctx, boolean v) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_PLAYBACK_ABNORMAL, v).commit();
    }

    public static class HistoryItem {
        /** 稳定 id：编辑/删除/自动连接目标都按它认，不按列表下标 */
        public String id = "";
        public int mode;       // 0=SMB, 1=WebDAV
        /** 用户给这台服务器起的名字（可空，空了就显示地址） */
        public String name;
        public String host;
        public String share;
        public String user;
        public String pass;
    }

    public static void saveCurrent(Context ctx, int mode, String host, String share, String user, String pass) {
        saveCurrent(ctx, "", mode, host, share, user, pass);
    }

    public static void saveCurrent(Context ctx, String name, int mode, String host, String share,
                                   String user, String pass) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit()
                .putInt(KEY_MODE, mode)
                .putString(KEY_HOST, host)
                .putString(KEY_NAME, name == null ? "" : name.trim())
                .putString(KEY_SHARE, share == null ? "" : share)
                .putString(KEY_USER, user == null ? "" : user)
                .putString(KEY_PASS, pass == null ? "" : pass)
                .apply();
    }

    public static int getMode(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_MODE, 1);
    }

    public static String getName(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_NAME, "");
    }

    public static String getHost(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_HOST, "");
    }

    public static String getShare(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SHARE, "");
    }

    public static String getUser(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_USER, "");
    }

    public static String getPass(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PASS, "");
    }

    /**
     * 连接成功后，把当前配置加入历史（去重，最新的放最前，最多保留 20 条）
     */
    public static synchronized void addHistory(Context ctx, int mode, String host, String share, String user, String pass) {
        addHistory(ctx, "", mode, host, share, user, pass);
    }

    /** 加入历史并返回记录 id；同 mode+host+share+user 已存在则复用其 id 并挪到最前 */
    public static synchronized String addHistory(Context ctx, String name, int mode, String host, String share,
                                    String user, String pass) {
        List<HistoryItem> list = getHistory(ctx);
        String reuseId = "";
        for (int i = list.size() - 1; i >= 0; i--) {
            HistoryItem h = list.get(i);
            if (h.mode == mode && eq(h.host, host) && eq(h.share, share)
                    && eq(h.user, user == null ? "" : user)) {
                reuseId = h.id == null ? "" : h.id;
                // 重加同一服务器时名称/密码留空不覆盖已存值
                if ((name == null || name.trim().isEmpty())
                        && h.name != null && !h.name.isEmpty()) name = h.name;
                if ((pass == null || pass.isEmpty())
                        && h.pass != null && !h.pass.isEmpty()) pass = h.pass;
                list.remove(i);
            }
        }
        HistoryItem item = new HistoryItem();
        item.id = reuseId.isEmpty() ? UUID.randomUUID().toString() : reuseId;
        item.mode = mode;
        item.name = name == null ? "" : name.trim();
        item.host = host;
        item.share = share == null ? "" : share;
        item.user = user == null ? "" : user;
        item.pass = pass == null ? "" : pass;
        list.add(0, item);
        while (list.size() > 20) list.remove(list.size() - 1);
        writeHistory(ctx, list);
        return item.id;
    }

    public static List<HistoryItem> getHistory(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String json = sp.getString(KEY_HISTORY, "");
        List<HistoryItem> list = new ArrayList<HistoryItem>();
        if (json == null || json.isEmpty()) return list;
        try {
            JSONArray arr = new JSONArray(json);
            boolean migrated = false;
            java.util.HashMap<String, Integer> seen = new java.util.HashMap<String, Integer>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                HistoryItem h = new HistoryItem();
                h.id = o.optString("id", "");
                h.mode = o.optInt("mode", 1);
                h.name = o.optString("name", "");
                h.host = o.optString("host", "");
                h.share = o.optString("share", "");
                h.user = o.optString("user", "");
                h.pass = o.optString("pass", "");
                if (h.id.isEmpty()) {
                    String base = h.mode + "|" + h.host + "|" + h.share + "|" + h.user;
                    Integer n = seen.get(base);
                    int occ = n == null ? 0 : n.intValue();
                    seen.put(base, occ + 1);
                    h.id = shaKey("hist", base + "|" + occ);
                    migrated = true;
                }
                list.add(h);
            }
            if (migrated) writeHistory(ctx, list);
        } catch (Exception e) {
            // 顶层 JSON 损坏：原样备份并打标记，禁止之后用空列表回写覆盖
            try {
                if (!json.equals(sp.getString(KEY_HISTORY_BACKUP, ""))) {
                    sp.edit().putString(KEY_HISTORY_BACKUP, json)
                            .putBoolean(KEY_HISTORY_CORRUPT, true).commit();
                } else if (!sp.getBoolean(KEY_HISTORY_CORRUPT, false)) {
                    sp.edit().putBoolean(KEY_HISTORY_CORRUPT, true).commit();
                }
            } catch (Throwable ignored) {
            }
            return new ArrayList<HistoryItem>();
        }
        return list;
    }

    /**
     * 写历史。损坏标记在时拒绝空列表回写（那正是把损坏数据冲掉的路径）；
     * 用户明确新增/编辑出非空列表时允许写入并清标记，备份仍保留。
     */
    private static boolean writeHistory(Context ctx, List<HistoryItem> list) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (list.isEmpty() && sp.getBoolean(KEY_HISTORY_CORRUPT, false)) return false;
        SharedPreferences.Editor e = sp.edit().putString(KEY_HISTORY, toJson(list));
        if (!list.isEmpty()) e.putBoolean(KEY_HISTORY_CORRUPT, false);
        e.apply();
        return true;
    }

    private static String toJson(List<HistoryItem> list) {
        JSONArray arr = new JSONArray();
        for (HistoryItem h : list) {
            JSONObject o = new JSONObject();
            try {
                o.put("id", h.id == null ? "" : h.id);
                o.put("mode", h.mode);
                o.put("name", h.name == null ? "" : h.name);
                o.put("host", h.host);
                o.put("share", h.share);
                o.put("user", h.user);
                o.put("pass", h.pass);
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        return arr.toString();
    }

    private static boolean eq(String a, String b) {
        if (a == null) a = "";
        if (b == null) b = "";
        return a.equals(b);
    }
}
