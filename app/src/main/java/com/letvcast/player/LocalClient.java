package com.letvcast.player;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 本地文件客户端（U 盘 / SD 卡 / 内部存储）。
 *
 * 和 SMB / WebDAV 走同一套 FileItem 模型，所以 BrowseActivity 只要把 mode 换成 2
 * 就能直接浏览 U 盘，播放器也能复用同一套播放列表 / 字幕逻辑。
 *
 * 安全：read 只读普通文件（拒 FIFO/设备文件，读 FIFO 会无限阻塞）、带大小上限；
 * list 带 root 时用 canonical 路径校验目录与子项不逃出 root（符号链接也不能）。
 */
public class LocalClient {

    /** read() 默认上限（字幕/图片用；视频走文件路径播放，不整读） */
    public static final long DEFAULT_READ_LIMIT = 32L * 1024 * 1024;

    /** 列目录（隐藏文件跳过，避免满屏 .thumbnails / .trash） */
    public static List<FileItem> list(String dir) {
        return list(dir, null);
    }

    /**
     * 列目录并约束在 root 内：dir 的 canonical 路径必须在 root 内，
     * 子项 canonical 逃出 root 的（符号链接指向外部）直接跳过。
     * root 为 null 时不做约束（兼容旧调用）。
     */
    public static List<FileItem> list(String dir, String root) {
        List<FileItem> items = new ArrayList<FileItem>();
        if (dir == null) dir = "/";
        File d = new File(dir);
        String canonRoot = null;
        if (root != null && !root.isEmpty()) {
            canonRoot = canonical(new File(root));
            String canonDir = canonical(d);
            if (canonRoot == null || canonDir == null || !isWithin(canonDir, canonRoot)) {
                throw new IllegalStateException("目录不在允许范围内：" + dir);
            }
        }
        File[] children = d.listFiles();
        if (children == null) {
            // U 盘没挂好 / 没有存储权限时，明确报错比显示「空目录」更有用
            throw new IllegalStateException("无法读取目录：" + dir + "（可能没有存储权限或已拔出）");
        }
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        for (File f : children) {
            String name = f.getName();
            if (name == null || name.isEmpty()) continue;
            if (name.startsWith(".")) continue;
            if (canonRoot != null) {
                String canon = canonical(f);
                if (canon == null || !isWithin(canon, canonRoot)) continue;
            }
            boolean isDir;
            try {
                isDir = f.isDirectory();
            } catch (Throwable t) {
                isDir = false;
            }
            // 非目录又不是普通文件（FIFO/设备/socket）不列，避免点开挂死
            if (!isDir && !f.isFile()) continue;
            long size = isDir ? 0 : f.length();
            String modified = "";
            try {
                modified = fmt.format(new Date(f.lastModified()));
            } catch (Throwable ignored) {
            }
            items.add(new FileItem(name, f.getAbsolutePath(), isDir, size, modified));
        }
        return items;
    }

    private static String canonical(File f) {
        try {
            return f.getCanonicalPath();
        } catch (Throwable t) {
            return null;
        }
    }

    /** path 是否等于 root 或在 root 之下（按路径段比较，/mnt/usb2 不冒充 /mnt/usb） */
    static boolean isWithin(String path, String root) {
        if (path == null || root == null) return false;
        String r = root;
        while (r.length() > 1 && r.endsWith("/")) r = r.substring(0, r.length() - 1);
        if ("/".equals(r)) return path.startsWith("/");
        return path.equals(r) || path.startsWith(r + "/");
    }

    /** 播放器直接用绝对路径播放本地文件，不需要代理 */
    public static String fileUrl(String path) {
        return path;
    }

    public static boolean exists(String path) {
        try {
            return path != null && new File(path).isFile();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 读整个文件（字幕 / 图片用），默认上限 32MB */
    public static byte[] read(String path) throws Exception {
        return read(path, DEFAULT_READ_LIMIT);
    }

    /** 读整个普通文件，流式计数封顶；非普通文件（FIFO/设备/目录）直接拒绝。 */
    public static byte[] read(String path, long maxBytes) throws Exception {
        if (path == null) throw new Exception("路径为空");
        File f = new File(path);
        if (!f.isFile()) {
            throw new Exception("不是普通文件：" + path);
        }
        long len = f.length();
        if (len > maxBytes) {
            throw new Exception("文件过大（>" + (maxBytes / 1024 / 1024) + "MB）");
        }
        InputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(
                    (int) Math.min(Math.max(len, 8192), 4L * 1024 * 1024));
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new Exception("文件过大（>" + (maxBytes / 1024 / 1024) + "MB）");
                }
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            try {
                in.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** 目录大小概览（主界面 U 盘卡片用） */
    public static int countMedia(String dir) {
        List<FileItem> items;
        try {
            items = list(dir);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        for (FileItem f : items) {
            if (f.isDirectory) continue;
            String lower = f.name.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".avi")
                    || lower.endsWith(".mov") || lower.endsWith(".ts") || lower.endsWith(".rmvb")
                    || lower.endsWith(".rm") || lower.endsWith(".flv") || lower.endsWith(".wmv")
                    || lower.endsWith(".m4v") || lower.endsWith(".webm") || lower.endsWith(".mpg")
                    || lower.endsWith(".mpeg") || lower.endsWith(".3gp")) {
                n++;
            }
        }
        return n;
    }
}
