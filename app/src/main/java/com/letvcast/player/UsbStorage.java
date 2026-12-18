package com.letvcast.player;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * U 盘 / 移动存储检测（v1.40 重写判定逻辑）。
 *
 * <p>老版本靠「目录名字像 U 盘就叫 U 盘」兜底，结果电视固件开机就建好
 * {@code /mnt/udisk}、{@code /mnt/usb}、{@code /mnt/sda} 这类空挂载点，
 * 里面什么都没有却也被当成了 U 盘，主界面一直挂着一张假的 U 盘卡片。
 *
 * <p>现在的判定只有一条硬标准：<b>这个目录是不是真的挂着东西</b>。
 * <ol>
 *   <li>主力来源 {@code /proc/mounts}：只有文件系统是 U 盘格式（vfat/exfat/ntfs/udf/iso9660…）
 *       或设备节点是 {@code /dev/block/vold/...}（vold 挂载＝可移动介质）的条目才算数；</li>
 *   <li>挂载表里没有的路径直接丢弃，不管它叫不叫 udisk；</li>
 *   <li>只有在完全读不到挂载表的机器上，才用「StatFs 和父目录不一样」兜底
 *       （挂载点必然和父目录不是同一个文件系统，空壳目录则完全一样）。</li>
 * </ol>
 * 内部存储（/storage/emulated、/mnt/sdcard、/data 等）在挂载表阶段就排除了。
 */
public class UsbStorage {

    public static class Volume {
        public String label = "U 盘";
        public String path = "";
        /** 文件系统类型（vfat / exfat / ntfs…），诊断日志用 */
        public String fs = "";
        public long total = -1;
        public long free = -1;

        public String sizeText() {
            if (total <= 0) return "";
            return "剩余 " + human(free) + " / 共 " + human(total);
        }
    }

    /** 本地存储（内部存储）：常驻入口，推影片/下载的文件都在这里 */
    public static Volume internalVolume() {
        Volume v = new Volume();
        v.label = "本地存储";
        try {
            File root = Environment.getExternalStorageDirectory();
            v.path = root.getAbsolutePath();
            StatFs fs = new StatFs(v.path);
            v.total = (long) fs.getBlockCount() * fs.getBlockSize();
            v.free = (long) fs.getAvailableBlocks() * fs.getBlockSize();
        } catch (Throwable t) {
            v.path = "/storage/emulated/0";
        }
        return v;
    }

    /** 移动存储的文件系统白名单（各家固件叫法不同，全列上） */
    private static final String[] REMOVABLE_FS = {
            "vfat", "fat", "fat32", "msdos", "exfat", "texfat", "sdfat", "tntfs",
            "ntfs", "ntfs3", "fuseblk", "fuse.exfat", "fuse.ntfs", "udf", "iso9660", "cdfs"
    };

    /** 伪文件系统：永远不是移动存储，设备来源再像也不算 */
    private static final String[] PSEUDO_FS = {
            "tmpfs", "ramfs", "devtmpfs", "rootfs", "overlay", "proc", "sysfs",
            "devpts", "cgroup", "selinuxfs", "debugfs", "tracefs", "configfs", "binder",
            "squashfs"
    };

    /** 内部存储常见文件系统：设备来源不明确时不算移动存储；
     *  但 sda/vold 设备上的 ext4 U 盘靠设备来源判定先行通过 */
    private static final String[] INTERNAL_FS = {
            "ext2", "ext3", "ext4", "f2fs", "yaffs2", "yaffs", "ubifs"
    };

    /** 这些路径下的东西永远不是「用户插进来的 U 盘」 */
    private static final String[] DENY_PREFIX = {
            "/proc", "/sys", "/dev", "/acct", "/data", "/cache", "/system",
            "/vendor", "/oem", "/product", "/mnt/secure", "/mnt/asec", "/mnt/obb",
            "/mnt/runtime", "/mnt/shell", "/mnt/user", "/mnt/expand", "/mnt/sdcard",
            "/storage/emulated", "/storage/self"
    };

    private static final class Mount {
        String path;
        String fs;
        String dev;
    }

    /** 列出所有可浏览的移动存储（U 盘 / SD 卡）；没插就返回空表 */
    public static List<Volume> list(Context ctx) {
        Map<String, Volume> found = new LinkedHashMap<String, Volume>();
        Map<String, Mount> mounts = readMounts();

        fromMounts(found, mounts);
        fromStorageManager(ctx, found);
        // 兜底：极少数固件把 U 盘挂成奇怪的文件系统名，挂在 /mnt/usb、/mnt/udisk 这类
        // 名字很像挂载点的目录上。这里再补一遍，但必须同时满足「名字像可移动介质」
        // 且「确实和父目录不是同一个文件系统」——固件预留的空壳目录两条都不满足。
        scanDirs(found, mounts);

        List<Volume> out = new ArrayList<Volume>();
        String primary = primaryStorage();
        Set<String> seenCanon = new HashSet<String>();
        for (Volume v : found.values()) {
            if (v.path == null || v.path.isEmpty()) continue;
            File f = new File(v.path);
            if (!f.isDirectory() || !f.canRead()) continue;
            String canon = canonical(f);
            if (canon == null) continue;
            if (!seenCanon.add(canon)) continue;      // 同一卷的多个入口只留一个
            if (primary != null && canon.equals(primary)) continue;
            if (isDeniedPath(canon)) continue;
            fillSpace(v);
            out.add(v);
        }
        // 有容量的（真 U 盘）排前面
        Collections.sort(out, new Comparator<Volume>() {
            @Override
            public int compare(Volume a, Volume b) {
                if ((a.total > 0) != (b.total > 0)) return a.total > 0 ? -1 : 1;
                return a.path.compareTo(b.path);
            }
        });
        return out;
    }

    // ==================== 挂载表 ====================

    private static Map<String, Mount> readMounts() {
        Map<String, Mount> out = new LinkedHashMap<String, Mount>();
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader("/proc/mounts"));
            String line;
            while ((line = br.readLine()) != null) {
                String[] p = line.split("\\s+");
                if (p.length < 3) continue;
                Mount m = new Mount();
                m.dev = p[0];
                m.path = unescape(p[1]);
                m.fs = p[2].toLowerCase(Locale.ROOT);
                if (m.path == null || m.path.isEmpty()) continue;
                m.path = absolute(new File(m.path));
                out.put(m.path, m);
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }

    /**
     * 只从挂载表里挑「真·移动存储」。
     * 判据：文件系统是 U 盘格式，或者设备节点是 vold 挂的可移动介质。
     */
    private static void fromMounts(Map<String, Volume> found, Map<String, Mount> mounts) {
        StringBuilder skipped = new StringBuilder();
        for (Mount m : mounts.values()) {
            if (!isRemovableMount(m)) {
                // 名字像 U 盘却没被采纳 —— 记进诊断日志，真机上遇到不认识的固件能直接看出原因
                String name = m.path.substring(m.path.lastIndexOf('/') + 1);
                if (looksLikeRemovable(name) && skipped.length() < 300) {
                    skipped.append(m.path).append("[fs=").append(m.fs)
                            .append(",dev=").append(m.dev).append("] ");
                }
                continue;
            }
            if (isDeniedPath(canonical(new File(m.path)))) continue;
            // /mnt/media_rw/XXXX 一般应用读不到，对应可读路径是 /storage/XXXX
            if (m.path.startsWith("/mnt/media_rw/")) {
                String name = m.path.substring("/mnt/media_rw/".length());
                if (name.indexOf('/') < 0) add(found, "/storage/" + name, null, m.fs);
            }
            add(found, m.path, null, m.fs);
        }
        if (skipped.length() > 0) {
            LogBus.mark("USB", "未被采纳的可疑挂载点：" + skipped);
        }
    }

    private static boolean isInternalFs(String fs) {
        String f = fs == null ? "" : fs;
        for (String internal : INTERNAL_FS) {
            if (internal.equals(f)) return true;
        }
        for (String pseudo : PSEUDO_FS) {
            if (pseudo.equals(f)) return true;
        }
        return false;
    }

    /** 设备来源是否明确为可移动介质：vold 挂载、sd[a-z] 磁盘、mmcblk1+ 卡槽 */
    private static boolean isRemovableDevice(String dev) {
        if (dev == null || dev.isEmpty()) return false;
        String d = dev.toLowerCase(Locale.ROOT);
        if (d.startsWith("/dev/block/vold/")) return true;
        String name = d.substring(d.lastIndexOf('/') + 1);
        // sda/sdb/.../sdz 及分区 sda1（mmcblk0 是机内 eMMC，不算；mmcblk1 起是卡槽）
        if (name.length() >= 3 && name.startsWith("sd")
                && name.charAt(2) >= 'a' && name.charAt(2) <= 'z') {
            return true;
        }
        if (name.startsWith("mmcblk") && name.length() > 6) {
            char digit = name.charAt(6);
            if (digit >= '1' && digit <= '9') return true;
        }
        return false;
    }

    private static boolean isRemovableMount(Mount m) {
        String fs = m.fs == null ? "" : m.fs;
        // 1) 伪文件系统永远不算
        for (String pseudo : PSEUDO_FS) {
            if (pseudo.equals(fs)) return false;
        }
        // 2) 设备来源先行：vold/sd[a-z]/mmcblk1+ 上的 ext4 U 盘也要能识别
        if (isRemovableDevice(m.dev)) return true;
        // 3) 再看文件系统白名单
        for (String ok : REMOVABLE_FS) {
            if (ok.equals(fs)) return true;
        }
        if (fs.startsWith("fuse.")) return true;
        // 4) 内部文件系统且设备来源不明确：不算
        return false;
    }

    // ==================== StorageManager（API 24+，全反射） ====================
    // 不直接引用 StorageVolume 类：API18 上类不存在，直接引用有 VerifyError 风险，
    // 全部走反射，SDK<24 直接跳过。

    private static void fromStorageManager(Context ctx, Map<String, Volume> found) {
        if (Build.VERSION.SDK_INT < 24 || ctx == null) return;
        try {
            Object sm = ctx.getSystemService(Context.STORAGE_SERVICE);
            if (sm == null) return;
            Method getVolumes = sm.getClass().getMethod("getStorageVolumes");
            Object volsObj = getVolumes.invoke(sm);
            if (!(volsObj instanceof List)) return;
            for (Object sv : (List<?>) volsObj) {
                if (sv == null) continue;
                boolean removable = false;
                try {
                    Object r = sv.getClass().getMethod("isRemovable").invoke(sv);
                    removable = Boolean.TRUE.equals(r);
                } catch (Throwable ignored) {
                }
                if (!removable) continue;
                String state = null;
                try {
                    Object st = sv.getClass().getMethod("getState").invoke(sv);
                    if (st instanceof String) state = (String) st;
                } catch (Throwable ignored) {
                }
                if (state != null && !"mounted".equalsIgnoreCase(state)) continue;
                String path = volumePath(sv);
                String desc = null;
                try {
                    Object d = sv.getClass()
                            .getMethod("getDescription", Context.class).invoke(sv, ctx);
                    if (d instanceof String) desc = (String) d;
                } catch (Throwable ignored) {
                }
                add(found, path, desc, "");
            }
        } catch (Throwable ignored) {
        }
    }

    private static String volumePath(Object sv) {
        // API 30+：getDirectory()
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Object d = sv.getClass().getMethod("getDirectory").invoke(sv);
                if (d instanceof File) return ((File) d).getAbsolutePath();
            } catch (Throwable ignored) {
            }
        }
        // API 24~29 的隐藏 API：getPathFile() / getPath()
        try {
            Object o = sv.getClass().getMethod("getPathFile").invoke(sv);
            if (o instanceof File) return ((File) o).getAbsolutePath();
        } catch (Throwable ignored) {
        }
        try {
            Object o = sv.getClass().getMethod("getPath").invoke(sv);
            if (o instanceof String) return (String) o;
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ==================== 兜底（仅在读不到挂载表时使用） ====================

    private static void scanDirs(Map<String, Volume> found, Map<String, Mount> mounts) {
        scanOne(new File("/storage"), found, mounts);
        scanOne(new File("/mnt"), found, mounts);
    }

    private static void scanOne(File base, Map<String, Volume> found, Map<String, Mount> mounts) {
        File[] kids = base.listFiles();
        if (kids == null) return;
        String baseAbs = absolute(base);
        for (File f : kids) {
            String name = f.getName();
            if (name == null || name.isEmpty()) continue;
            if (!f.isDirectory()) continue;
            String abs = absolute(f);
            String canon = canonical(f);
            if (canon == null || isDeniedPath(canon)) continue;
            // 名字不像可移动介质，或者只是固件预留的空目录 —— 都不算 U 盘
            if (!looksLikeRemovable(name)) continue;
            if (!isDistinctFileSystem(abs, baseAbs)) continue;
            Mount m = mounts.get(abs);
            if (m == null) m = mounts.get(canon);
            if (m != null && isInternalFs(m.fs)) continue;   // tmpfs 之类的假挂载点
            add(found, abs, null, m == null ? "" : m.fs);
        }
    }

    private static boolean looksLikeRemovable(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.matches("[0-9a-f]{4}-[0-9a-f]{4}")) return true;   // FAT 卷 UUID
        if (n.length() >= 3 && n.startsWith("sd")
                && n.charAt(2) >= 'a' && n.charAt(2) <= 'z') return true;
        return n.contains("usb") || n.contains("udisk") || n.contains("extsd")
                || n.contains("sdcard1") || n.contains("removable") || n.contains("exfat")
                || n.contains("ntfs") || n.contains("mmcblk1");
    }

    /**
     * 挂载点和父目录必然不是同一个文件系统；固件预留的空壳目录则和父目录完全相同。
     * 用 StatFs 的块大小 + 总块数比对（不含可用块数，避免边写边变的抖动）。
     */
    private static boolean isDistinctFileSystem(String path, String parentPath) {
        long[] a = statsOf(path);
        long[] b = statsOf(parentPath);
        if (a == null || b == null) return false;
        return a[0] != b[0] || a[1] != b[1];
    }

    private static long[] statsOf(String path) {
        try {
            StatFs sf = new StatFs(path);
            return new long[]{sf.getBlockSize(), sf.getBlockCount()};
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 工具 ====================

    private static boolean isDeniedPath(String abs) {
        if (abs == null || abs.isEmpty() || "/".equals(abs)) return true;
        for (String p : DENY_PREFIX) {
            if (abs.equals(p) || abs.startsWith(p + "/")) return true;
        }
        return false;
    }

    private static void add(Map<String, Volume> found, String path, String label, String fs) {
        if (path == null || path.isEmpty()) return;
        File f = new File(path);
        String abs = absolute(f);
        String canon = canonical(f);
        if (canon == null || isDeniedPath(canon)) return;
        // 以 canonical 路径去重（/storage/XXXX 与 /mnt/media_rw/XXXX 是同一卷），
        // 但保留先加入的可读路径作展示/访问路径
        Volume v = found.get(canon);
        if (v == null) {
            v = new Volume();
            v.path = abs;
            found.put(canon, v);
        }
        if (fs != null && !fs.isEmpty()) v.fs = fs;
        if (label != null && !label.trim().isEmpty()) {
            v.label = label.trim();
        } else if (v.label == null || "U 盘".equals(v.label)) {
            v.label = guessLabel(f);
        }
    }

    /** 卷名尽量短：卡片本来就窄，长名字会被截断 */
    private static String guessLabel(File f) {
        String name = f.getName();
        if (name == null || name.isEmpty() || "/".equals(name)) return "U 盘";
        if (name.matches("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")) {
            return "U 盘 " + name.substring(name.length() - 4);
        }
        if (name.length() > 8) name = name.substring(0, 8);
        return "U 盘（" + name + "）";
    }

    private static void fillSpace(Volume v) {
        try {
            StatFs sf = new StatFs(v.path);
            long block = sf.getBlockSize();
            v.total = (long) sf.getBlockCount() * block;
            v.free = (long) sf.getAvailableBlocks() * block;
        } catch (Throwable ignored) {
        }
    }

    private static String primaryStorage() {
        try {
            File f = Environment.getExternalStorageDirectory();
            return f == null ? null : canonical(f);
        } catch (Throwable t) {
            return null;
        }
    }

    /** canonical 路径（解析符号链接与 ..），失败返回 null；尾斜杠去掉（根除外） */
    private static String canonical(File f) {
        try {
            String p = f.getCanonicalPath();
            if (p == null || p.isEmpty()) return null;
            while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
            return p;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String absolute(File f) {
        try {
            return f.getAbsolutePath().replaceAll("/+$", "");
        } catch (Throwable t) {
            return "";
        }
    }

    /** /proc/mounts 里的空格等字符是八进制转义（\040 表示空格） */
    private static String unescape(String s) {
        if (s == null || s.indexOf('\\') < 0) return s;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 3 < s.length()) {
                try {
                    sb.append((char) Integer.parseInt(s.substring(i + 1, i + 4), 8));
                    i += 3;
                    continue;
                } catch (Exception ignored) {
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    public static String human(long bytes) {
        if (bytes < 0) return "-";
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024L * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0);
        return String.format(Locale.US, "%.1f GB", bytes / 1024.0 / 1024.0 / 1024.0);
    }
}
