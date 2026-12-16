package com.letvcast.player;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * 局域网后端（手机浏览器打开电视地址即可用）：
 *  1. 推链接 —— smb:// / http(s):// / 本地路径，推到电视直接播放；
 *  2. 导入安装包 —— 手机上传 APK，电视弹出系统安装界面；
 *  3. 日志 —— 实时看 LogBus 日志，可复制/清空。
 *
 * 无鉴权：和 Flux 推送页一样按「局域网自用」设计，端口固定 8426。
 * 只绑局域网使用，不要把端口映射到公网。
 */
public final class PushServer {

    public static final int PORT = 8426;
    private static final long MAX_APK_BYTES = 512L * 1024 * 1024;
    private static final int MAX_HEADER_BYTES = 64 * 1024;

    private static volatile boolean running = false;
    private static ServerSocket serverSocket;
    private static Context appCtx;
    private static final Semaphore CONN_LIMIT = new Semaphore(6);

    private PushServer() {
    }

    public static synchronized void start(Context ctx) {
        if (running) return;
        appCtx = ctx.getApplicationContext();
        if (!Config.isBackendEnabled(appCtx)) {
            LogBus.mark("PUSH", "backend disabled in settings");
            return;
        }
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                serve();
            }
        }, "push-server");
        t.setDaemon(true);
        t.start();
    }

    public static synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (Throwable ignored) {
            }
            serverSocket = null;
        }
    }

    public static boolean isRunning() {
        return running && serverSocket != null && !serverSocket.isClosed();
    }

    /** 本机局域网地址（优先私网 IPv4） */
    public static String localIp() {
        String fallback = null;
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip.startsWith("192.168.") || ip.startsWith("10.")
                            || ip.matches("172\\.(1[6-9]|2[0-9]|3[01])\\..*")) {
                        return ip;
                    }
                    if (fallback == null) fallback = ip;
                }
            }
        } catch (Throwable ignored) {
        }
        return fallback == null ? "127.0.0.1" : fallback;
    }

    public static String url() {
        return "http://" + localIp() + ":" + PORT + "/";
    }

    private static void serve() {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            serverSocket = new ServerSocket(PORT);
            LogBus.mark("PUSH", "backend listening " + url());
            while (running) {
                final Socket s;
                try {
                    s = serverSocket.accept();
                } catch (IOException e) {
                    if (running) LogBus.mark("PUSH", "accept fail: " + e);
                    break;
                }
                if (!CONN_LIMIT.tryAcquire()) {
                    closeQuietly(s);
                    continue;
                }
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            handle(s);
                        } catch (Throwable t) {
                            LogBus.mark("PUSH", "handle fail: " + t);
                        } finally {
                            CONN_LIMIT.release();
                            closeQuietly(s);
                        }
                    }
                });
            }
        } catch (Throwable t) {
            LogBus.mark("PUSH", "backend start fail: " + t);
        } finally {
            running = false;
            pool.shutdown();
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (Throwable ignored) {
        }
    }

    // ==================== HTTP 处理 ====================

    private static void handle(Socket s) throws Exception {
        s.setSoTimeout(120000);
        BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 16384);
        OutputStream out = new BufferedOutputStream(s.getOutputStream(), 16384);

        String requestLine = readLine(in, 8192);
        if (requestLine == null) return;
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) {
            respond(out, 400, "text/plain; charset=utf-8", "bad request");
            return;
        }
        String method = parts[0];
        String rawPath = parts[1];
        String path = rawPath;
        String query = "";
        int q = rawPath.indexOf('?');
        if (q >= 0) {
            path = rawPath.substring(0, q);
            query = rawPath.substring(q + 1);
        }
        Map<String, String> headers = new HashMap<>();
        int headerBytes = 0;
        String line;
        while ((line = readLine(in, 8192)) != null && !line.isEmpty()) {
            headerBytes += line.length();
            if (headerBytes > MAX_HEADER_BYTES) {
                respond(out, 431, "text/plain; charset=utf-8", "headers too large");
                return;
            }
            int c = line.indexOf(':');
            if (c > 0) {
                headers.put(line.substring(0, c).trim().toLowerCase(java.util.Locale.US),
                        line.substring(c + 1).trim());
            }
        }
        long contentLength = parseLong(headers.get("content-length"), 0);

        if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
            respond(out, 200, "text/html; charset=utf-8", PAGE);
        } else if ("GET".equals(method) && "/api/status".equals(path)) {
            respond(out, 200, "application/json; charset=utf-8",
                    "{\"ok\":true,\"app\":\"Lumo\",\"url\":\"" + url() + "\"}");
        } else if ("GET".equals(method) && "/api/logs".equals(path)) {
            int n = (int) parseLong(param(query, "n"), 300);
            if (n < 10) n = 10;
            if (n > 2000) n = 2000;
            String text = LogBus.tail(n);
            if (text == null || text.trim().isEmpty()) {
                text = "(暂无日志)";
            }
            respond(out, 200, "text/plain; charset=utf-8", text);
        } else if ("POST".equals(method) && "/api/logs/clear".equals(path)) {
            drain(in, contentLength);
            LogBus.clearAbnormal();
            LogBus.mark("PUSH", "logs cleared from web backend");
            respond(out, 200, "application/json; charset=utf-8", "{\"ok\":true}");
        } else if ("POST".equals(method) && "/api/push".equals(path)) {
            if (contentLength > 65536) {
                respond(out, 413, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"内容过大\"}");
                return;
            }
            String body = new String(readN(in, (int) contentLength), "UTF-8");
            Map<String, String> form = parseForm(body);
            String msg = play(form.get("url"), form.get("name"),
                    form.get("user"), form.get("pass"));
            if (msg == null) {
                respond(out, 200, "application/json; charset=utf-8", "{\"ok\":true}");
            } else {
                respond(out, 200, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"" + jsonEsc(msg) + "\"}");
            }
        } else if ("POST".equals(method) && "/api/upload".equals(path)) {
            String ctype = headers.get("content-type");
            String boundary = boundaryOf(ctype);
            if (boundary == null || contentLength <= 0) {
                respond(out, 400, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"不是 multipart 上传\"}");
                return;
            }
            if (contentLength > MAX_APK_BYTES + 1024 * 1024) {
                respond(out, 413, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"安装包超过 512MB\"}");
                return;
            }
            File apk = receiveApk(in, boundary, contentLength);
            if (apk == null) {
                respond(out, 200, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"没收到 .apk 文件\"}");
                return;
            }
            String msg = install(apk);
            if (msg == null) {
                respond(out, 200, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已在电视上弹出安装界面\"}");
            } else {
                respond(out, 200, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"" + jsonEsc(msg) + "\"}");
            }
        } else {
            respond(out, 404, "text/plain; charset=utf-8", "not found");
        }
        out.flush();
    }

    private static String readLine(InputStream in, int max) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int c;
        boolean any = false;
        while ((c = in.read()) >= 0) {
            any = true;
            if (c == '\n') break;
            if (c != '\r') {
                bos.write(c);
                if (bos.size() > max) throw new IOException("line too long");
            }
        }
        if (!any && bos.size() == 0) return null;
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) break;
            off += r;
        }
        if (off == n) return buf;
        byte[] out = new byte[off];
        System.arraycopy(buf, 0, out, 0, off);
        return out;
    }

    private static void drain(InputStream in, long n) throws IOException {
        byte[] buf = new byte[8192];
        long left = n;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) break;
            left -= r;
        }
    }

    private static void respond(OutputStream out, int code, String type, String body)
            throws IOException {
        byte[] data = body.getBytes("UTF-8");
        String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "ERR") + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(data);
        out.flush();
    }

    private static long parseLong(String s, long dflt) {
        try {
            return s == null ? dflt : Long.parseLong(s.trim());
        } catch (Exception e) {
            return dflt;
        }
    }

    private static String param(String query, String key) {
        if (query == null) return null;
        for (String kv : query.split("&")) {
            int e = kv.indexOf('=');
            if (e > 0 && kv.substring(0, e).equals(key)) {
                try {
                    return URLDecoder.decode(kv.substring(e + 1), "UTF-8");
                } catch (Exception ignored) {
                    return kv.substring(e + 1);
                }
            }
        }
        return null;
    }

    private static Map<String, String> parseForm(String body) {
        Map<String, String> m = new HashMap<>();
        if (body == null) return m;
        for (String kv : body.split("&")) {
            int e = kv.indexOf('=');
            if (e <= 0) continue;
            try {
                m.put(URLDecoder.decode(kv.substring(0, e), "UTF-8"),
                        URLDecoder.decode(kv.substring(e + 1), "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return m;
    }

    private static String jsonEsc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").replace("\r", " ");
    }

    // ==================== 推链接播放 ====================

    /** @return null 成功；非 null 是给手机看的错误说明 */
    private static String play(String rawUrl, String name, String user, String pass) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return "链接为空";
        String u = rawUrl.trim();
        // 有些分享链接带引号/空格，容错剥掉
        if ((u.startsWith("\"") && u.endsWith("\"")) || (u.startsWith("'") && u.endsWith("'"))) {
            u = u.substring(1, u.length() - 1).trim();
        }
        Intent intent = new Intent(appCtx, PlayerActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        String lower = u.toLowerCase(java.util.Locale.US);
        try {
            if (lower.startsWith("smb://")) {
                String[] cred = stripUserInfo(u);
                String clean = cred[0];
                if (user == null || user.isEmpty()) user = cred[1];
                if (pass == null || pass.isEmpty()) pass = cred[2];
                String[] p = SmbClient.parseUrl(clean);
                if (p == null) return "SMB 链接格式不对，应为 smb://主机/共享/路径";
                intent.putExtra("mode", 0);
                intent.putExtra("url", clean);
                intent.putExtra("host", p[0] + ("445".equals(p[1]) ? "" : ":" + p[1]));
                intent.putExtra("share", p[2]);
                intent.putExtra("folder", parentOf(p[3]));
                if (name == null || name.isEmpty()) name = fileNameOf(p[3]);
            } else if (lower.startsWith("http://") || lower.startsWith("https://")) {
                String[] cred = stripUserInfo(u);
                String clean = cred[0];
                if (user == null || user.isEmpty()) user = cred[1];
                if (pass == null || pass.isEmpty()) pass = cred[2];
                java.net.URL url = new java.net.URL(clean);
                intent.putExtra("mode", 1);
                intent.putExtra("url", clean);
                int port = url.getPort() > 0 ? url.getPort()
                        : ("https".equals(url.getProtocol()) ? 443 : 80);
                intent.putExtra("host", url.getProtocol() + "://" + url.getHost()
                        + ((port == 80 || port == 443) ? "" : ":" + port));
                intent.putExtra("folder", parentOf(url.getPath()));
                if (name == null || name.isEmpty()) name = fileNameOf(url.getPath());
            } else if (lower.startsWith("file://")) {
                String path = Uri.parse(u).getPath();
                if (path == null || path.isEmpty()) return "本地路径无效";
                intent.putExtra("mode", 2);
                intent.putExtra("url", path);
                intent.putExtra("folder", parentOf(path));
                if (name == null || name.isEmpty()) name = fileNameOf(path);
            } else if (u.startsWith("/")) {
                intent.putExtra("mode", 2);
                intent.putExtra("url", u);
                intent.putExtra("folder", parentOf(u));
                if (name == null || name.isEmpty()) name = fileNameOf(u);
            } else {
                return "只支持 smb://、http(s):// 或电视本地路径";
            }
        } catch (Exception e) {
            return "链接解析失败：" + e.getMessage();
        }
        intent.putExtra("name", name == null ? "" : name);
        intent.putExtra("user", user == null ? "" : user);
        intent.putExtra("pass", pass == null ? "" : pass);
        final String showName = name;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    appCtx.startActivity(intent);
                    Toast.makeText(appCtx, "手机推送：" + showName, Toast.LENGTH_SHORT).show();
                } catch (Throwable t) {
                    LogBus.mark("PUSH", "start player fail: " + t);
                }
            }
        });
        LogBus.mark("PUSH", "push play name=" + name);
        return null;
    }

    /** smb://user:pass@host/... → {cleanUrl, user, pass} */
    private static String[] stripUserInfo(String u) {
        int schemeEnd = u.indexOf("://");
        if (schemeEnd < 0) return new String[]{u, "", ""};
        int authStart = schemeEnd + 3;
        int slash = u.indexOf('/', authStart);
        int at = u.lastIndexOf('@', slash < 0 ? u.length() : slash);
        if (at < authStart) return new String[]{u, "", ""};
        String userInfo = u.substring(authStart, at);
        String user = userInfo;
        String pass = "";
        int colon = userInfo.indexOf(':');
        if (colon >= 0) {
            user = userInfo.substring(0, colon);
            pass = userInfo.substring(colon + 1);
        }
        try {
            user = URLDecoder.decode(user, "UTF-8");
            pass = URLDecoder.decode(pass, "UTF-8");
        } catch (Exception ignored) {
        }
        return new String[]{u.substring(0, authStart) + u.substring(at + 1), user, pass};
    }

    private static String parentOf(String path) {
        if (path == null) return "";
        int i = path.lastIndexOf('/');
        return i > 0 ? path.substring(0, i) : "";
    }

    private static String fileNameOf(String path) {
        if (path == null || path.isEmpty()) return "推送播放";
        String p = path;
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        int i = p.lastIndexOf('/');
        String n = i >= 0 ? p.substring(i + 1) : p;
        try {
            n = URLDecoder.decode(n, "UTF-8");
        } catch (Exception ignored) {
        }
        return n.isEmpty() ? "推送播放" : n;
    }

    // ==================== 上传 APK 安装 ====================

    private static String boundaryOf(String contentType) {
        if (contentType == null) return null;
        int i = contentType.toLowerCase(java.util.Locale.US).indexOf("boundary=");
        if (i < 0) return null;
        String b = contentType.substring(i + 9).trim();
        int semi = b.indexOf(';');
        if (semi >= 0) b = b.substring(0, semi).trim();
        if (b.startsWith("\"") && b.endsWith("\"") && b.length() > 1) {
            b = b.substring(1, b.length() - 1);
        }
        return b.isEmpty() ? null : b;
    }

    /**
     * 流式接收 multipart 里的第一个 .apk 文件部分，边收边写盘（不整包入内存）。
     * 用滚动尾巴匹配结束 boundary，文件内容里出现近似字节也不会误切。
     */
    private static File receiveApk(BufferedInputStream in, String boundary, long total)
            throws IOException {
        String dash = "--" + boundary;
        // 跳过 preamble，找到第一个 boundary 行
        String line;
        boolean found = false;
        long consumed = 0;
        while ((line = readLine(in, 8192)) != null) {
            consumed += line.length() + 2;
            if (line.startsWith(dash)) {
                found = true;
                break;
            }
            if (consumed > 65536) break;
        }
        if (!found) return null;

        // part 头
        String disposition = "";
        while ((line = readLine(in, 8192)) != null && !line.isEmpty()) {
            if (line.toLowerCase(java.util.Locale.US).startsWith("content-disposition:")) {
                disposition = line;
            }
        }
        String fileName = dispositionFileName(disposition);
        if (fileName == null || !fileName.toLowerCase(java.util.Locale.US).endsWith(".apk")) {
            return null;
        }
        File dir = new File(appCtx.getFilesDir(), "apks");
        if (!dir.exists()) dir.mkdirs();
        // 只留最近 3 个安装包，别把电视存储塞满
        File[] old = dir.listFiles();
        if (old != null && old.length >= 3) {
            java.util.Arrays.sort(old, new java.util.Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return a.lastModified() < b.lastModified() ? -1 : 1;
                }
            });
            for (int i = 0; i <= old.length - 3; i++) old[i].delete();
        }
        File outFile = new File(dir, fileName);
        byte[] endMark = ("\r\n" + dash).getBytes("UTF-8");
        FileOutputStream fos = new FileOutputStream(outFile);
        long written = 0;
        try {
            byte[] buf = new byte[16384];
            byte[] tail = new byte[0];
            boolean done = false;
            while (!done) {
                int r = in.read(buf);
                if (r < 0) break;
                byte[] chunk = new byte[tail.length + r];
                System.arraycopy(tail, 0, chunk, 0, tail.length);
                System.arraycopy(buf, 0, chunk, tail.length, r);
                int idx = indexOf(chunk, endMark);
                if (idx >= 0) {
                    fos.write(chunk, 0, idx);
                    written += idx;
                    done = true;
                } else {
                    int keep = Math.min(chunk.length, endMark.length - 1);
                    int writeLen = chunk.length - keep;
                    if (writeLen > 0) {
                        fos.write(chunk, 0, writeLen);
                        written += writeLen;
                    }
                    tail = new byte[keep];
                    System.arraycopy(chunk, writeLen, tail, 0, keep);
                }
                if (written > MAX_APK_BYTES) {
                    fos.close();
                    outFile.delete();
                    return null;
                }
            }
        } finally {
            try {
                fos.close();
            } catch (Throwable ignored) {
            }
        }
        LogBus.mark("PUSH", "apk received " + fileName + " " + written + " bytes");
        return written > 0 ? outFile : null;
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static String dispositionFileName(String disposition) {
        if (disposition == null) return null;
        String name = null;
        int i = disposition.indexOf("filename*=");
        if (i >= 0) {
            String v = disposition.substring(i + 10).trim();
            int semi = v.indexOf(';');
            if (semi >= 0) v = v.substring(0, semi).trim();
            // UTF-8''%E4%B8%AD.apk
            int qq = v.indexOf("''");
            if (qq >= 0) v = v.substring(qq + 2);
            try {
                name = URLDecoder.decode(v, "UTF-8");
            } catch (Exception ignored) {
                name = v;
            }
        } else {
            i = disposition.indexOf("filename=");
            if (i < 0) return null;
            String v = disposition.substring(i + 9).trim();
            if (v.startsWith("\"")) {
                int end = v.indexOf('"', 1);
                name = end > 0 ? v.substring(1, end) : v.substring(1);
            } else {
                int semi = v.indexOf(';');
                name = semi >= 0 ? v.substring(0, semi).trim() : v;
            }
        }
        if (name == null) return null;
        // 只取 basename，防路径穿越；去掉危险字符
        int cut = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (cut >= 0) name = name.substring(cut + 1);
        name = name.replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_");
        return name.isEmpty() ? null : name;
    }

    /** @return null 已弹出安装界面；非 null 错误说明 */
    private static String install(final File apk) {
        final String[] err = new String[1];
        final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    // Android 8+ 需要先授权「安装未知应用」
                    if (Build.VERSION.SDK_INT >= 26
                            && !appCtx.getPackageManager().canRequestPackageInstalls()) {
                        Intent set = new Intent(
                                android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + appCtx.getPackageName()));
                        set.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        appCtx.startActivity(set);
                        Toast.makeText(appCtx,
                                "请先允许 Lumo 安装未知应用，再重新上传",
                                Toast.LENGTH_LONG).show();
                        err[0] = "电视需要先授权「安装未知应用」，已打开设置页，授权后重新上传";
                        return;
                    }
                    Uri uri = Uri.parse("content://com.letvcast.player.apk/"
                            + Uri.encode(apk.getName()));
                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.setDataAndType(uri, "application/vnd.android.package-archive");
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    appCtx.startActivity(intent);
                    Toast.makeText(appCtx, "收到安装包：" + apk.getName(),
                            Toast.LENGTH_SHORT).show();
                    LogBus.mark("PUSH", "install intent sent " + apk.getName());
                } catch (Throwable t) {
                    err[0] = "打开安装界面失败：" + t.getMessage();
                    LogBus.mark("PUSH", "install fail: " + t);
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return err[0];
    }

    private static final String PAGE =
            "<!DOCTYPE html>\n"
            + "<html lang=\"zh-CN\"><head><meta charset=\"utf-8\">\n"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">\n"
            + "<title>Lumo 后端</title>\n"
            + "<style>\n"
            + "*{box-sizing:border-box}body{margin:0;font-family:-apple-system,\"PingFang SC\",\"Microsoft YaHei\",sans-serif;background:#101418;color:#e8edf2}\n"
            + "header{padding:18px 16px 6px}h1{font-size:20px;margin:0}.sub{color:#8b96a3;font-size:13px;margin-top:4px}\n"
            + "nav{display:flex;gap:8px;padding:14px 16px 0}\n"
            + "nav button{flex:1;padding:11px;border:0;border-radius:10px;background:#1c232c;color:#aeb9c6;font-size:15px}\n"
            + "nav button.on{background:#2f7cf6;color:#fff}\n"
            + "main{padding:16px}section{display:none}section.on{display:block}\n"
            + ".card{background:#171e26;border-radius:14px;padding:16px;margin-bottom:14px}\n"
            + "label{display:block;font-size:13px;color:#8b96a3;margin:12px 0 6px}\n"
            + "label:first-child{margin-top:0}\n"
            + "input[type=text],input[type=password],textarea{width:100%;padding:12px;border:1px solid #2a343f;border-radius:10px;background:#10161d;color:#e8edf2;font-size:15px}\n"
            + "textarea{height:74px;resize:vertical}\n"
            + ".btn{width:100%;padding:14px;border:0;border-radius:11px;background:#2f7cf6;color:#fff;font-size:16px;margin-top:16px}\n"
            + ".btn.ghost{background:#232d38;color:#cfd8e2}\n"
            + ".row{display:flex;gap:10px}.row .btn{flex:1}\n"
            + ".tip{font-size:13px;color:#8b96a3;line-height:1.6}\n"
            + "#msg{margin-top:12px;font-size:14px;min-height:20px}\n"
            + ".ok{color:#4ade80}.err{color:#f87171}\n"
            + "progress{width:100%;height:10px;margin-top:14px;display:none}\n"
            + "pre{background:#0b0f13;border-radius:12px;padding:12px;font-size:11.5px;line-height:1.55;white-space:pre-wrap;word-break:break-all;max-height:62vh;overflow:auto}\n"
            + ".chk{display:flex;align-items:center;gap:8px;font-size:14px;color:#aeb9c6;margin-top:12px}\n"
            + "</style></head><body>\n"
            + "<header><h1>Lumo 后端</h1><div class=\"sub\">推链接播放 · 导入安装包 · 看日志（局域网自用）</div></header>\n"
            + "<nav>\n"
            + "<button id=\"t-push\" class=\"on\" onclick=\"tab('push')\">推链接</button>\n"
            + "<button id=\"t-apk\" onclick=\"tab('apk')\">装应用</button>\n"
            + "<button id=\"t-log\" onclick=\"tab('log')\">日志</button>\n"
            + "</nav>\n"
            + "<main>\n"
            + "<section id=\"s-push\" class=\"on\"><div class=\"card\">\n"
            + "<label>视频链接（smb:// / http(s):// / 电视本地路径）</label>\n"
            + "<textarea id=\"url\" placeholder=\"smb://192.168.1.2/共享/电影.mkv\"></textarea>\n"
            + "<div class=\"row\"><button class=\"btn ghost\" onclick=\"paste()\">粘贴</button>\n"
            + "<button class=\"btn ghost\" onclick=\"document.getElementById('url').value=''\">清空</button></div>\n"
            + "<label>名称（可空）</label><input type=\"text\" id=\"name\" placeholder=\"自动取文件名\">\n"
            + "<label>账号（可空，链接里带了就不用填）</label><input type=\"text\" id=\"user\" autocomplete=\"off\">\n"
            + "<label>密码（可空）</label><input type=\"password\" id=\"pass\" autocomplete=\"off\">\n"
            + "<button class=\"btn\" onclick=\"push()\">推到电视播放</button>\n"
            + "<div id=\"msg\"></div>\n"
            + "</div><div class=\"tip\">支持 SMB 共享直链、WebDAV/直链 http(s) 地址、电视本地路径（如 /mnt/usb/...）。推过去电视立即播放。</div>\n"
            + "</section>\n"
            + "<section id=\"s-apk\"><div class=\"card\">\n"
            + "<label>选择 APK 安装包</label>\n"
            + "<input type=\"file\" id=\"apk\" accept=\".apk,application/vnd.android.package-archive\" style=\"width:100%;padding:12px 0\">\n"
            + "<progress id=\"prog\" max=\"100\" value=\"0\"></progress>\n"
            + "<button class=\"btn\" onclick=\"upload()\">上传并在电视上安装</button>\n"
            + "<div id=\"msg2\"></div>\n"
            + "</div><div class=\"tip\">上传完成后电视会弹出系统安装界面，用遥控器确认即可。只保留最近 3 个安装包。Android 8 以上第一次要先在电视上授权「安装未知应用」。</div>\n"
            + "</section>\n"
            + "<section id=\"s-log\"><div class=\"card\">\n"
            + "<div class=\"row\" style=\"margin-top:0\">\n"
            + "<button class=\"btn ghost\" style=\"margin-top:0\" onclick=\"loadLogs()\">刷新</button>\n"
            + "<button class=\"btn ghost\" style=\"margin-top:0\" onclick=\"copyLogs()\">复制</button>\n"
            + "<button class=\"btn ghost\" style=\"margin-top:0\" onclick=\"clearLogs()\">清空</button>\n"
            + "</div>\n"
            + "<label class=\"chk\"><input type=\"checkbox\" id=\"auto\" checked> 自动刷新（3 秒）</label>\n"
            + "<pre id=\"logs\">加载中…</pre>\n"
            + "</div></section>\n"
            + "</main>\n"
            + "<script>\n"
            + "function tab(id){['push','apk','log'].forEach(function(k){\n"
            + "document.getElementById('t-'+k).className=k===id?'on':'';\n"
            + "document.getElementById('s-'+k).className=k===id?'on':'';});\n"
            + "if(id==='log')loadLogs();}\n"
            + "function show(id,text,ok){var e=document.getElementById(id);e.textContent=text;e.className=ok?'ok':'err';}\n"
            + "function paste(){if(navigator.clipboard&&navigator.clipboard.readText){\n"
            + "navigator.clipboard.readText().then(function(t){document.getElementById('url').value=t;show('msg','已粘贴',true);})\n"
            + ".catch(function(){show('msg','浏览器不让读剪贴板，长按输入框手动粘贴',false);});}\n"
            + "else show('msg','长按输入框手动粘贴',false);}\n"
            + "function push(){var url=document.getElementById('url').value.trim();\n"
            + "if(!url){show('msg','链接为空',false);return;}\n"
            + "var body='url='+encodeURIComponent(url)\n"
            + "+'&name='+encodeURIComponent(document.getElementById('name').value.trim())\n"
            + "+'&user='+encodeURIComponent(document.getElementById('user').value.trim())\n"
            + "+'&pass='+encodeURIComponent(document.getElementById('pass').value);\n"
            + "show('msg','推送中…',true);\n"
            + "fetch('/api/push',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:body})\n"
            + ".then(function(r){return r.json();}).then(function(j){\n"
            + "show('msg',j.ok?'已推到电视，开始播放':(j.msg||'失败'),j.ok);})\n"
            + ".catch(function(e){show('msg','推送失败：'+e,false);});}\n"
            + "function upload(){var f=document.getElementById('apk').files[0];\n"
            + "if(!f){show('msg2','先选 APK 文件',false);return;}\n"
            + "var fd=new FormData();fd.append('file',f);\n"
            + "var xhr=new XMLHttpRequest();var prog=document.getElementById('prog');\n"
            + "prog.style.display='block';prog.value=0;\n"
            + "xhr.upload.onprogress=function(e){if(e.lengthComputable)prog.value=Math.round(e.loaded/e.total*100);};\n"
            + "xhr.onload=function(){prog.style.display='none';\n"
            + "try{var j=JSON.parse(xhr.responseText);show('msg2',j.ok?(j.msg||'已弹出安装界面'):(j.msg||'失败'),j.ok);}\n"
            + "catch(e){show('msg2','响应异常',false);}};\n"
            + "xhr.onerror=function(){prog.style.display='none';show('msg2','上传失败，检查电视是否在线',false);};\n"
            + "show('msg2','上传中…',true);\n"
            + "xhr.open('POST','/api/upload');xhr.send(fd);}\n"
            + "function loadLogs(){fetch('/api/logs?n=300').then(function(r){return r.text();})\n"
            + ".then(function(t){var e=document.getElementById('logs');e.textContent=t;e.scrollTop=e.scrollHeight;})\n"
            + ".catch(function(){});}\n"
            + "function copyLogs(){var t=document.getElementById('logs').textContent;\n"
            + "if(navigator.clipboard){navigator.clipboard.writeText(t).then(function(){alert('日志已复制');});}\n"
            + "else alert('浏览器不支持自动复制，长按日志手动复制');}\n"
            + "function clearLogs(){fetch('/api/logs/clear',{method:'POST'}).then(loadLogs);}\n"
            + "setInterval(function(){if(document.getElementById('s-log').className==='on'\n"
            + "&&document.getElementById('auto').checked)loadLogs();},3000);\n"
            + "</script></body></html>\n"
            + "";
}
