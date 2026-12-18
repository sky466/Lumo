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
 *  1. 影音 —— 添加/编辑/删除 SMB、WebDAV 服务器，同步到前端服务器列表
 *     （与 Flux 影音库后端「影音」页签同一套）；
 *  2. 选片 —— 手机浏览服务器目录，点影片电视直接播放（带同目录播放列表）；
 *  3. 推影片 —— 手机上传影片（最大 2GB）到电视并播放；
 *  4. 导入安装包 —— 手机上传 APK，电视弹出系统安装界面；
 *  5. 日志 —— 实时看 LogBus 日志，可复制/清空。
 *
 * 无鉴权：和 Flux 推送页一样按「局域网自用」设计，端口固定 8426。
 * 只绑局域网使用，不要把端口映射到公网。
 */
public final class PushServer {

    public static final int PORT = 8426;
    private static final long MAX_APK_BYTES = 512L * 1024 * 1024;
    private static final long MAX_VIDEO_BYTES = 2L * 1024 * 1024 * 1024;
    private static final int MAX_HEADER_BYTES = 64 * 1024;

    private static volatile boolean running = false;
    private static volatile int serveGen = 0;
    private static final Object UPLOAD_LOCK = new Object();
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
        final int gen = ++serveGen;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                serve(gen);
            }
        }, "push-server");
        t.setDaemon(true);
        t.start();
    }

    public static synchronized void stop() {
        serveGen++;
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (Throwable ignored) {
            }
            serverSocket = null;
        }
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

    private static void serve(final int gen) {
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
            // 快速关→开时旧线程不许杀掉新服务
            if (gen == serveGen) running = false;
            pool.shutdownNow();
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
        if (contentLength < 0) {
            respond(out, 400, "text/plain; charset=utf-8", "bad content-length");
            return;
        }
        // CSRF 防护：跨站表单 POST 会带外站 Origin，直接拒绝
        if ("POST".equals(method)) {
            String origin = headers.get("origin");
            String host = headers.get("host");
            if (origin != null && host != null
                    && !origin.equals("http://" + host)
                    && !origin.equals("https://" + host)) {
                respond(out, 403, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"跨站请求已拒绝\"}");
                return;
            }
        }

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
        } else if ("GET".equals(method)
                && ("/api/servers".equals(path) || "/libraryservers".equals(path))) {
            respond(out, 200, "application/json; charset=utf-8", serversJson());
        } else if ("POST".equals(method)
                && ("/api/servers/add".equals(path) || "/addserver".equals(path)
                || "/api/servers/edit".equals(path) || "/editserver".equals(path)
                || "/api/servers/delete".equals(path) || "/deleteserver".equals(path))) {
            if (contentLength > 65536) {
                respond(out, 413, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"内容过大\"}");
                return;
            }
            String body = new String(readN(in, (int) contentLength), "UTF-8");
            Map<String, String> form = parseForm(body);
            String msg;
            String okText;
            if (path.endsWith("add") || path.equals("/addserver")) {
                msg = addServer(form);
                okText = "已添加到服务器列表";
            } else if (path.endsWith("edit") || path.equals("/editserver")) {
                msg = editServer(form);
                okText = "已保存修改";
            } else {
                msg = deleteServer(form);
                okText = "已删除服务器";
            }
            if (msg == null) {
                respond(out, 200, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"" + okText + "\"}");
            } else {
                respond(out, 200, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"" + jsonEsc(msg) + "\"}");
            }
        } else if ("GET".equals(method) && "/api/browse".equals(path)) {
            String id = param(query, "id");
            String dir = param(query, "path");
            respond(out, 200, "application/json; charset=utf-8",
                    browseJson(id == null ? "" : id, dir == null ? "" : dir));
        } else if ("GET".equals(method) && "/api/search".equals(path)) {
            String id = param(query, "id");
            String kw = param(query, "q");
            String dir = param(query, "path");
            respond(out, 200, "application/json; charset=utf-8",
                    searchJson(id == null ? "" : id, kw == null ? "" : kw,
                            dir == null ? "" : dir));
        } else if ("POST".equals(method) && "/api/play".equals(path)) {
            if (contentLength > 65536) {
                respond(out, 413, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"内容过大\"}");
                return;
            }
            String body = new String(readN(in, (int) contentLength), "UTF-8");
            Map<String, String> form = parseForm(body);
            String msg = playFromServer(trim(form.get("id")),
                    trim(form.get("path")), trim(form.get("name")));
            respond(out, 200, "application/json; charset=utf-8",
                    msg == null
                            ? "{\"ok\":true,\"msg\":\"已在电视上播放\"}"
                            : "{\"ok\":false,\"msg\":\"" + jsonEsc(msg) + "\"}");
        } else if ("POST".equals(method) && "/api/delete-local".equals(path)) {
            if (contentLength > 65536) {
                respond(out, 413, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"内容过大\"}");
                return;
            }
            String body = new String(readN(in, (int) contentLength), "UTF-8");
            Map<String, String> form = parseForm(body);
            String msg = deleteLocalPath(trim(form.get("path")));
            respond(out, 200, "application/json; charset=utf-8",
                    msg == null
                            ? "{\"ok\":true,\"msg\":\"已删除\"}"
                            : "{\"ok\":false,\"msg\":\"" + jsonEsc(msg) + "\"}");
        } else if ("POST".equals(method) && "/api/video".equals(path)) {
            if (contentLength <= 0) {
                respond(out, 400, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"没收到文件\"}");
                return;
            }
            if (contentLength > MAX_VIDEO_BYTES) {
                respond(out, 413, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"影片超过 2GB 上限\"}");
                return;
            }
            String name = param(query, "name");
            File video = receiveVideo(in, contentLength,
                    name == null ? "video.mp4" : name);
            if (video == null) {
                respond(out, 200, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"影片接收失败或电视空间不足\"}");
                return;
            }
            playLocalFile(video);
            respond(out, 200, "application/json; charset=utf-8",
                    "{\"ok\":true,\"msg\":\"已上传，电视开始播放："
                            + jsonEsc(video.getName()) + "\"}");
        } else if ("POST".equals(method) && "/api/upload/retry".equals(path)) {
            drain(in, contentLength);
            File apk = installFile();
            if (apk == null || !apk.isFile() || apk.length() < 1000) {
                respond(out, 200, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"没有待安装的安装包，先上传\"}");
                return;
            }
            String msg = install(apk);
            respond(out, 200, "application/json; charset=utf-8",
                    msg == null
                            ? "{\"ok\":true,\"msg\":\"已在电视上弹出安装界面\"}"
                            : "{\"ok\":false,\"msg\":\"" + jsonEsc(msg) + "\"}");
        } else if ("POST".equals(method) && "/api/upload".equals(path)) {
            if (contentLength <= 0) {
                respond(out, 400, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"没收到文件\"}");
                return;
            }
            if (contentLength > MAX_APK_BYTES + 1024 * 1024) {
                respond(out, 413, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"安装包超过 512MB\"}");
                return;
            }
            String ctype = headers.get("content-type");
            String boundary = boundaryOf(ctype);
            File apk;
            if (boundary != null) {
                apk = receiveApk(in, boundary, contentLength);
            } else {
                // Flux 同款原始上传：文件本体直接 POST，不走 multipart，
                // 手机浏览器选什么文件都能传，服务端校验是不是真安装包
                apk = receiveRawApk(in, contentLength);
            }
            if (apk == null) {
                respond(out, 200, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"没收到安装包文件\"}");
                return;
            }
            String info = apkInfo(apk);
            if (info == null) {
                apk.delete();
                respond(out, 200, "application/json; charset=utf-8",
                        "{\"ok\":false,\"msg\":\"这不是有效的 APK 安装包\"}");
                return;
            }
            String msg = install(apk);
            if (msg == null) {
                respond(out, 200, "application/json; charset=utf-8",
                        "{\"ok\":true,\"msg\":\"已弹出安装界面：" + jsonEsc(info) + "\"}");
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
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    // ==================== 影音服务器（Flux 影音库后端同款） ====================

    public static final String ACTION_SERVERS_CHANGED =
            "com.letvcast.player.SERVERS_CHANGED";

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    /**
     * 地址容错，与 Flux 后端一致：
     * SMB 接受 smb://主机/共享、主机/共享、\\主机\共享；WebDAV 没写协议自动补 http://。
     * @return {host, share}，host 为空表示无效
     */
    private static String[] normalizeServer(int mode, String host, String share) {
        host = trim(host);
        share = trim(share);
        if (mode == 0) {
            String h = host.replace('\\', '/');
            if (h.toLowerCase(java.util.Locale.US).startsWith("smb://")) h = h.substring(6);
            while (h.startsWith("/")) h = h.substring(1);
            int slash = h.indexOf('/');
            if (slash >= 0) {
                if (share.isEmpty()) {
                    String tail = h.substring(slash + 1);
                    int s2 = tail.indexOf('/');
                    share = s2 >= 0 ? tail.substring(0, s2) : tail;
                }
                h = h.substring(0, slash);
            }
            host = h;
        } else {
            if (!host.startsWith("http://") && !host.startsWith("https://")) {
                host = "http://" + host;
            }
            share = "";
        }
        return new String[]{host, share};
    }

    private static void notifyServersChanged(final String toast) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                if (toast != null) {
                    Toast.makeText(appCtx, toast, Toast.LENGTH_SHORT).show();
                }
                Intent i = new Intent(ACTION_SERVERS_CHANGED);
                i.setPackage(appCtx.getPackageName());
                appCtx.sendBroadcast(i);
            }
        });
    }

    /** @return null 成功；非 null 错误说明 */
    private static String addServer(Map<String, String> form) {
        int mode = "1".equals(trim(form.get("mode"))) ? 1 : 0;
        if (trim(form.get("host")).isEmpty()) return "请填写地址";
        String[] hs = normalizeServer(mode, form.get("host"), form.get("share"));
        if (hs[0].isEmpty()) return "地址无效";
        String name = trim(form.get("name"));
        Config.addHistory(appCtx, name, mode, hs[0], hs[1],
                trim(form.get("user")),
                form.get("pass") == null ? "" : form.get("pass"));
        LogBus.mark("PUSH", "server added mode=" + mode + " host=" + hs[0]);
        notifyServersChanged("已添加服务器：" + (name.isEmpty() ? hs[0] : name));
        return null;
    }

    /** 编辑服务器（密码留空 = 不改原密码），与 Flux 后端一致 */
    private static String editServer(Map<String, String> form) {
        String id = trim(form.get("id"));
        if (id.isEmpty()) return "记录不存在";
        int mode = "1".equals(trim(form.get("mode"))) ? 1 : 0;
        if (trim(form.get("host")).isEmpty()) return "请填写地址";
        String[] hs = normalizeServer(mode, form.get("host"), form.get("share"));
        if (hs[0].isEmpty()) return "地址无效";
        String pass = form.get("pass") == null ? "" : form.get("pass");
        if (pass.isEmpty()) {
            Config.HistoryItem cur = Config.findHistory(appCtx, id);
            if (cur == null) return "这条记录已被删除";
            pass = cur.pass == null ? "" : cur.pass;
        }
        boolean ok = Config.updateHistoryById(appCtx, id, trim(form.get("name")),
                mode, hs[0], hs[1], trim(form.get("user")), pass);
        if (!ok) return "这条记录已被删除，未保存";
        LogBus.mark("PUSH", "server edited host=" + hs[0]);
        notifyServersChanged(null);
        return null;
    }

    private static String deleteServer(Map<String, String> form) {
        String id = trim(form.get("id"));
        if (id.isEmpty() || !Config.historyExists(appCtx, id)) return "记录不存在";
        Config.removeHistoryById(appCtx, id);
        LogBus.mark("PUSH", "server deleted id=" + id);
        notifyServersChanged(null);
        return null;
    }

    /** 服务器列表 JSON（不含密码，与 Flux 后端一致） */
    private static final String LOCAL_ID = "__local__";

    private static Config.HistoryItem resolveServer(String id) {
        if (LOCAL_ID.equals(id)) {
            // 隐藏只是不显示入口，功能照常可用
            Config.HistoryItem h = new Config.HistoryItem();
            h.id = LOCAL_ID;
            h.mode = 2;
            h.name = "本地存储";
            h.host = UsbStorage.internalVolume().path;
            h.share = "";
            h.user = "";
            h.pass = "";
            return h;
        }
        return Config.findHistory(appCtx, id);
    }

    private static String serversJson() {
        StringBuilder sb = new StringBuilder("[");
        // 隐藏只藏电视首页卡片，后端选片/影音列表照常显示本地存储
        boolean hideLocal = false;
        if (!hideLocal) sb.append("{\"id\":\"").append(LOCAL_ID)
                .append("\",\"mode\":2,\"name\":\"本地存储\",\"host\":\"")
                .append(jsonEsc(UsbStorage.internalVolume().path))
                .append("\",\"share\":\"\",\"user\":\"\"}");
        java.util.List<Config.HistoryItem> list = Config.getHistory(appCtx);
        for (int i = 0; i < list.size(); i++) {
            Config.HistoryItem h = list.get(i);
            if (!hideLocal || i > 0) sb.append(',');
            sb.append("{\"id\":\"").append(jsonEsc(h.id)).append('"');
            sb.append(",\"mode\":").append(h.mode);
            sb.append(",\"name\":\"").append(jsonEsc(h.name)).append('"');
            sb.append(",\"host\":\"").append(jsonEsc(h.host)).append('"');
            sb.append(",\"share\":\"").append(jsonEsc(h.share)).append('"');
            sb.append(",\"user\":\"").append(jsonEsc(h.user)).append("\"}");
        }
        return sb.append(']').toString();
    }

    // ==================== 手机选片 ====================

    private static boolean isVideoName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.US);
        return n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".avi")
                || n.endsWith(".mov") || n.endsWith(".flv") || n.endsWith(".ts")
                || n.endsWith(".m4v") || n.endsWith(".3gp") || n.endsWith(".wmv")
                || n.endsWith(".webm") || n.endsWith(".mpg") || n.endsWith(".mpeg")
                || n.endsWith(".rmvb") || n.endsWith(".rm");
    }

    private static boolean isImageName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png")
                || n.endsWith(".gif") || n.endsWith(".bmp") || n.endsWith(".webp");
    }

    private static java.util.List<FileItem> listServer(Config.HistoryItem h,
                                                        String dir) throws Exception {
        if (h.mode == 2) {
            String root = h.host;
            String d = (dir == null || dir.isEmpty()) ? root : dir;
            return LocalClient.list(d, root);
        }
        if (h.mode == 0) {
            SmbClient c = new SmbClient(h.host, h.share, h.user, h.pass);
            try {
                if (!c.hasShare() && (dir == null || dir.isEmpty())) {
                    return c.listShares();
                }
                return c.list(dir == null ? "" : dir);
            } finally {
                c.close();
            }
        }
        WebDavClient c = new WebDavClient(h.host, h.user, h.pass);
        try {
            return c.list(dir == null ? "" : dir);
        } finally {
            c.close();
        }
    }

    /** SMB 给 yyyy-MM-dd HH:mm，WebDAV 给 RFC1123，统一成毫秒时间戳供前端排序 */
    private static long parseMtime(String modified) {
        if (modified == null || modified.trim().isEmpty()) return 0;
        String m = modified.trim();
        String[] fmts = {"yyyy-MM-dd HH:mm", "yyyy-MM-dd HH:mm:ss",
                "yyyy-MM-dd'T'HH:mm:ss", "EEE, dd MMM yyyy HH:mm:ss zzz",
                "EEE, dd MMM yyyy HH:mm:ss 'GMT'"};
        for (String fmt : fmts) {
            try {
                java.text.SimpleDateFormat sdf =
                        new java.text.SimpleDateFormat(fmt, java.util.Locale.US);
                if (fmt.contains("GMT")) sdf.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));
                java.util.Date d = sdf.parse(m);
                if (d != null) return d.getTime();
            } catch (Throwable ignored) {
            }
        }
        return 0;
    }

    private static String browseJson(String id, String dir) {
        Config.HistoryItem h = resolveServer(id);
        if (h == null) return "{\"ok\":false,\"msg\":\"服务器不存在，先在影音页添加\"}";
        try {
            java.util.List<FileItem> items = listServer(h, dir);
            java.util.Collections.sort(items, new java.util.Comparator<FileItem>() {
                @Override
                public int compare(FileItem a, FileItem b) {
                    if (a.isDirectory != b.isDirectory) return a.isDirectory ? -1 : 1;
                    String an = a.name == null ? "" : a.name;
                    String bn = b.name == null ? "" : b.name;
                    return an.compareToIgnoreCase(bn);
                }
            });
            StringBuilder sb = new StringBuilder();
            sb.append("{\"ok\":true,\"path\":\"").append(jsonEsc(dir)).append("\",\"items\":[");
            for (int i = 0; i < items.size(); i++) {
                FileItem f = items.get(i);
                if (i > 0) sb.append(',');
                sb.append("{\"name\":\"").append(jsonEsc(f.name)).append('"');
                sb.append(",\"path\":\"").append(jsonEsc(f.path)).append('"');
                sb.append(",\"dir\":").append(f.isDirectory);
                sb.append(",\"size\":").append(f.size);
                sb.append(",\"video\":").append(!f.isDirectory && isVideoName(f.name));
                sb.append(",\"image\":").append(!f.isDirectory && isImageName(f.name));
                sb.append(",\"mtime\":").append(parseMtime(f.modified));
                sb.append('}');
            }
            return sb.append("]}").toString();
        } catch (Exception e) {
            LogBus.mark("PUSH", "browse fail: " + e);
            return "{\"ok\":false,\"msg\":\""
                    + jsonEsc(e.getMessage() == null ? "连接失败" : e.getMessage()) + "\"}";
        }
    }

    /** 选片搜索：只搜当前目录这一层，名字包含关键字的文件/文件夹。 */
    private static String searchJson(String id, String q, String root) {
        Config.HistoryItem h = resolveServer(id);
        if (h == null) return "{\"ok\":false,\"msg\":\"服务器不存在，先在影音页添加\"}";
        String kw = q.trim().toLowerCase(java.util.Locale.ROOT);
        if (kw.isEmpty()) return "{\"ok\":false,\"msg\":\"先输入搜索关键字\"}";
        try {
            java.util.ArrayList<FileItem> hits = new java.util.ArrayList<>();
            for (FileItem f : listServer(h, root == null ? "" : root)) {
                if (f.name != null
                        && f.name.toLowerCase(java.util.Locale.ROOT).contains(kw)) {
                    hits.add(f);
                }
            }
            java.util.Collections.sort(hits, new java.util.Comparator<FileItem>() {
                @Override
                public int compare(FileItem a, FileItem b) {
                    if (a.isDirectory != b.isDirectory) return a.isDirectory ? -1 : 1;
                    return String.valueOf(a.name)
                            .compareToIgnoreCase(String.valueOf(b.name));
                }
            });
            StringBuilder sb = new StringBuilder();
            sb.append("{\"ok\":true,\"scanned\":1,\"truncated\":false,\"items\":[");
            for (int i = 0; i < hits.size(); i++) {
                FileItem f = hits.get(i);
                if (i > 0) sb.append(',');
                sb.append("{\"name\":\"").append(jsonEsc(f.name)).append('"');
                sb.append(",\"path\":\"").append(jsonEsc(f.path)).append('"');
                sb.append(",\"dir\":").append(f.isDirectory);
                sb.append(",\"size\":").append(f.size);
                sb.append(",\"video\":").append(!f.isDirectory && isVideoName(f.name));
                sb.append(",\"image\":").append(!f.isDirectory && isImageName(f.name));
                sb.append(",\"mtime\":").append(parseMtime(f.modified));
                sb.append('}');
            }
            return sb.append("]}").toString();
        } catch (Exception e) {
            LogBus.mark("PUSH", "search fail: " + e);
            return "{\"ok\":false,\"msg\":\""
                    + jsonEsc(e.getMessage() == null ? "搜索失败" : e.getMessage()) + "\"}";
        }
    }

    /** 手机选片播放：与电视前端 BrowseActivity 同一套 intent（播放列表+字幕列表） */
    private static String playFromServer(String id, String path, String name) {
        Config.HistoryItem h = resolveServer(id);
        if (h == null) return "服务器不存在";
        if (path == null || path.isEmpty()) return "没选影片";
        try {
            int slash = path.lastIndexOf('/');
            String folder = slash > 0 ? path.substring(0, slash) : "";
            // SMB 共享名留空时 path 第一段是共享名，播放要把共享拆出来
            String share = h.share == null ? "" : h.share;
            String playPath = path;
            if (h.mode == 0 && share.isEmpty()) {
                int s1 = path.indexOf('/');
                if (s1 > 0) {
                    share = path.substring(0, s1);
                    playPath = path.substring(s1 + 1);
                    int s2 = playPath.lastIndexOf('/');
                    folder = s2 > 0 ? playPath.substring(0, s2) : "";
                } else {
                    return "先进入一个共享文件夹再选片";
                }
            }
            if (isImageName(name)) {
                // 看图：与电视端 BrowseActivity.viewImage 同一套 intent（同目录左右翻页）
                java.util.ArrayList<String> ipaths = new java.util.ArrayList<>();
                java.util.ArrayList<String> inames = new java.util.ArrayList<>();
                int iindex = -1;
                try {
                    Config.HistoryItem hh = new Config.HistoryItem();
                    hh.mode = h.mode;
                    hh.host = h.host;
                    hh.share = share;
                    hh.user = h.user;
                    hh.pass = h.pass;
                    for (FileItem f : listServer(hh, folder)) {
                        if (f.isDirectory || !isImageName(f.name)) continue;
                        if (f.path != null && f.path.equals(playPath)) iindex = ipaths.size();
                        ipaths.add(f.path);
                        inames.add(f.name);
                    }
                } catch (Exception ignored) {
                }
                if (ipaths.isEmpty()) {
                    ipaths.add(playPath);
                    inames.add(name);
                    iindex = 0;
                }
                final Intent intent = new Intent(appCtx, ImageActivity.class);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                intent.putExtra("mode", h.mode);
                intent.putExtra("host", h.host);
                intent.putExtra("share", share);
                intent.putExtra("user", h.user);
                intent.putExtra("pass", h.pass);
                intent.putExtra("path", playPath);
                intent.putExtra("name", name);
                intent.putExtra("ilist", ipaths.toArray(new String[0]));
                intent.putExtra("inames", inames.toArray(new String[0]));
                intent.putExtra("iindex", iindex);
                final String imgName = name;
                new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        appCtx.startActivity(intent);
                        Toast.makeText(appCtx, "手机选片看图：" + imgName,
                                Toast.LENGTH_SHORT).show();
                    }
                });
                return null;
            }
            SmbClient smb = h.mode == 0
                    ? new SmbClient(h.host, share, h.user, h.pass) : null;
            WebDavClient dav = h.mode == 1
                    ? new WebDavClient(h.host, h.user, h.pass) : null;
            String fileUrl = h.mode == 2 ? playPath
                    : smb != null ? smb.getFileUrl(playPath)
                    : dav.buildFileUrl(playPath);
            if (smb != null) smb.close();
            if (dav != null) dav.close();
            java.util.ArrayList<String> urls = new java.util.ArrayList<>();
            java.util.ArrayList<String> names = new java.util.ArrayList<>();
            java.util.ArrayList<String> subs = new java.util.ArrayList<>();
            int index = -1;
            try {
                Config.HistoryItem hh = new Config.HistoryItem();
                hh.mode = h.mode;
                hh.host = h.host;
                hh.share = share;
                hh.user = h.user;
                hh.pass = h.pass;
                for (FileItem f : listServer(hh, folder)) {
                    if (f.isDirectory || f.name == null) continue;
                    String lower = f.name.toLowerCase(java.util.Locale.US);
                    if (lower.endsWith(".srt") || lower.endsWith(".ass")
                            || lower.endsWith(".ssa") || lower.endsWith(".vtt")) {
                        subs.add(f.name);
                    }
                    if (!isVideoName(f.name)) continue;
                    String u = h.mode == 2 ? f.path
                            : smb != null ? smb.getFileUrl(f.path)
                            : dav.buildFileUrl(f.path);
                    if (playPath.equals(f.path)) index = urls.size();
                    urls.add(u);
                    names.add(f.name);
                }
            } catch (Exception ignored) {
                // 列目录失败不挡播放，单集播
            }
            if (index < 0) {
                urls.clear();
                names.clear();
                urls.add(fileUrl);
                names.add(name);
                index = 0;
            }
            final Intent intent = new Intent(appCtx, PlayerActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.putExtra("url", fileUrl);
            intent.putExtra("name", name);
            intent.putExtra("mode", h.mode);
            intent.putExtra("user", h.user == null ? "" : h.user);
            intent.putExtra("pass", h.pass == null ? "" : h.pass);
            intent.putExtra("folder", folder);
            intent.putExtra("host", h.host);
            intent.putExtra("share", share);
            intent.putExtra("sublist", subs.toArray(new String[0]));
            intent.putExtra("plist", urls.toArray(new String[0]));
            intent.putExtra("pnames", names.toArray(new String[0]));
            intent.putExtra("pindex", index);
            final String show = name;
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    appCtx.startActivity(intent);
                    Toast.makeText(appCtx, "手机选片：" + show,
                            Toast.LENGTH_SHORT).show();
                }
            });
            LogBus.mark("PUSH", "phone pick play " + name);
            return null;
        } catch (Exception e) {
            LogBus.mark("PUSH", "phone pick fail: " + e);
            return "播放失败：" + e.getMessage();
        }
    }

    /** 删除本地文件/文件夹：只允许内部存储根之内、且不是根目录本身 */
    private static String deleteLocalPath(String path) {
        if (path == null || path.isEmpty()) return "没选文件";
        try {
            String root = new File(UsbStorage.internalVolume().path).getCanonicalPath();
            File f = new File(path);
            String canon = f.getCanonicalPath();
            if (!canon.startsWith(root + "/")) return "这个位置不能删除";
            if (!f.exists()) return "文件不存在";
            boolean ok = deleteRecursive(f);
            LogBus.mark("PUSH", "delete local " + canon + " ok=" + ok);
            return ok ? null : "删除失败（可能被占用或无权限）";
        } catch (Exception e) {
            return "删除失败：" + e.getMessage();
        }
    }

    private static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return false;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        return f.delete();
    }

    // ==================== 推影片播放（最大 2GB） ====================

    private static File receiveVideo(BufferedInputStream in, long total, String name) throws IOException {
        synchronized (UPLOAD_LOCK) {
            return receiveVideoLocked(in, total, name);
        }
    }

    private static File receiveVideoLocked(BufferedInputStream in, long total, String name)
            throws IOException {
        String safe = name.replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_");
        if (safe.isEmpty() || safe.startsWith(".")) safe = "video.mp4";
        File dir = null;
        try {
            if (android.os.Environment.MEDIA_MOUNTED.equals(
                    android.os.Environment.getExternalStorageState())) {
                File dl = android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS);
                dir = new File(dl, "LumoVideo");
                if (!probeWritable(dir)) dir = null;
            }
        } catch (Throwable ignored) {
        }
        if (dir == null) {
            dir = new File(appCtx.getFilesDir(), "videos");
            if (!dir.exists()) dir.mkdirs();
        }
        // 空间不够直接拒，别传一半写坏
        try {
            android.os.StatFs fs = new android.os.StatFs(dir.getAbsolutePath());
            long free = (long) fs.getAvailableBlocks() * fs.getBlockSize();
            if (free < total + 50L * 1024 * 1024) {
                LogBus.mark("PUSH", "video no space free=" + free + " need=" + total);
                return null;
            }
        } catch (Throwable ignored) {
        }
        File outFile = new File(dir, safe);
        FileOutputStream fos = new FileOutputStream(outFile);
        long written = 0;
        try {
            byte[] buf = new byte[65536];
            long left = total;
            while (left > 0) {
                int r = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (r < 0) break;
                fos.write(buf, 0, r);
                written += r;
                left -= r;
            }
        } finally {
            try {
                fos.close();
            } catch (Throwable ignored) {
            }
        }
        LogBus.mark("PUSH", "video received " + safe + " " + written + "/" + total);
        if (written < total) {
            outFile.delete();
            return null;
        }
        outFile.setReadable(true, false);
        return outFile;
    }

    private static void playLocalFile(final File video) {
        final Intent intent = new Intent(appCtx, PlayerActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra("url", video.getAbsolutePath());
        intent.putExtra("name", video.getName());
        intent.putExtra("mode", 2);
        intent.putExtra("user", "");
        intent.putExtra("pass", "");
        intent.putExtra("folder", video.getParent() == null ? "" : video.getParent());
        intent.putExtra("host", "");
        intent.putExtra("share", "");
        intent.putExtra("plist", new String[]{video.getAbsolutePath()});
        intent.putExtra("pnames", new String[]{video.getName()});
        intent.putExtra("pindex", 0);
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                appCtx.startActivity(intent);
                Toast.makeText(appCtx, "手机推送影片：" + video.getName(),
                        Toast.LENGTH_SHORT).show();
            }
        });
    }

    // ==================== 上传 APK 安装 ====================

    /** 目录真能写才算数（安卓 8 没写存储权限时 mkdirs 成功、写文件才抛异常） */
    private static boolean probeWritable(File dir) {
        try {
            if (dir == null) return false;
            if (!dir.isDirectory() && !dir.mkdirs()) return false;
            File probe = new File(dir, ".lumo-write-probe");
            FileOutputStream fos = new FileOutputStream(probe);
            fos.write(1);
            fos.close();
            probe.delete();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 安装包固定落点：优先公共 Download（安装器读得到），不行退私有目录 */
    private static File installFile() {
        try {
            if (android.os.Environment.MEDIA_MOUNTED.equals(
                    android.os.Environment.getExternalStorageState())) {
                File dir = android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS);
                if (probeWritable(dir)) {
                    return new File(dir, "lumo-install.apk");
                }
            }
        } catch (Throwable ignored) {
        }
        File dir = new File(appCtx.getFilesDir(), "apks");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "lumo-install.apk");
    }

    /** 原始上传：请求体就是 APK 本体，边收边写盘，校验 PK 头 */
    private static File receiveRawApk(BufferedInputStream in, long total) throws IOException {
        synchronized (UPLOAD_LOCK) {
            return receiveRawApkLocked(in, total);
        }
    }

    private static File receiveRawApkLocked(BufferedInputStream in, long total)
            throws IOException {
        File outFile = installFile();
        FileOutputStream fos = new FileOutputStream(outFile);
        long written = 0;
        boolean pk = false;
        try {
            byte[] buf = new byte[16384];
            long left = total;
            while (left > 0) {
                int r = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (r < 0) break;
                if (written == 0 && r >= 2) {
                    pk = buf[0] == 'P' && buf[1] == 'K';
                }
                fos.write(buf, 0, r);
                written += r;
                left -= r;
                if (written > MAX_APK_BYTES) break;
            }
        } finally {
            try {
                fos.close();
            } catch (Throwable ignored) {
            }
        }
        LogBus.mark("PUSH", "apk raw received " + written + " bytes pk=" + pk);
        if (!pk || written < 1000 || written != total || written > MAX_APK_BYTES) {
            outFile.delete();
            return null;
        }
        outFile.setReadable(true, false);
        return outFile;
    }

    /** @return "包名 v版本"；不是有效安装包返回 null */
    private static String apkInfo(File apk) {
        try {
            android.content.pm.PackageInfo info = appCtx.getPackageManager()
                    .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            if (info == null || info.packageName == null) return null;
            return info.packageName
                    + (info.versionName == null ? "" : " v" + info.versionName);
        } catch (Throwable t) {
            return null;
        }
    }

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
    private static File receiveApk(BufferedInputStream in, String boundary, long total) throws IOException {
        synchronized (UPLOAD_LOCK) {
            return receiveApkLocked(in, boundary, total);
        }
    }

    private static File receiveApkLocked(BufferedInputStream in, String boundary, long total)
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
                        err[0] = "电视需要先授权「安装未知应用」，已打开设置页；授权后点本页「已授权，重新安装」，不用重新上传";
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
            + "nav button{flex:1;padding:11px 2px;font-size:14px;border:0;border-radius:10px;background:#1c232c;color:#aeb9c6}\n"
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
            + "<header><h1>Lumo 后端</h1><div class=\"sub\">影音服务器 · 手机选片 · 推影片 · 导入安装包 · 看日志（局域网自用）</div></header>\n"
            + "<nav>\n"
             + "<button id=\"t-lib\" class=\"on\" onclick=\"tab('lib')\">影音</button>\n"
            + "<button id=\"t-pick\" onclick=\"tab('pick')\">选片</button>\n"
            + "<button id=\"t-video\" onclick=\"tab('video')\">推影片</button>\n"
            + "<button id=\"t-apk\" onclick=\"tab('apk')\">装应用</button>\n"
            + "<button id=\"t-log\" onclick=\"tab('log')\">日志</button>\n"
            + "</nav>\n"
            + "<main>\n"
            + "<section id=\"s-lib\" class=\"on\"><div class=\"card\">\n"
            + "<label>添加影音服务器（填完添加到电视服务器列表，点卡片即可连接）</label>\n"
            + "<div class=\"row\"><button class=\"btn\" id=\"srvTabSmb\" style=\"margin-top:0\" onclick=\"srvMode(0)\">SMB</button>\n"
            + "<button class=\"btn ghost\" id=\"srvTabDav\" style=\"margin-top:0\" onclick=\"srvMode(1)\">WebDAV</button></div>\n"
            + "<label>名称（可空）</label><input type=\"text\" id=\"srvName\" placeholder=\"如 客厅 NAS\">\n"
            + "<label>地址</label><input type=\"text\" id=\"srvHost\" placeholder=\"如 192.168.1.2\">\n"
            + "<div id=\"srvShareRow\"><label>共享文件夹名（可空，不填进去再选）</label>"
            + "<input type=\"text\" id=\"srvShare\"></div>\n"
            + "<label>用户名（可空）</label><input type=\"text\" id=\"srvUser\" autocomplete=\"off\">\n"
            + "<label>密码（可空）</label><input type=\"password\" id=\"srvPass\" autocomplete=\"off\">\n"
            + "<div class=\"row\"><button class=\"btn\" onclick=\"addServer()\">添加</button>\n"
            + "<button class=\"btn ghost\" id=\"srvSave\" style=\"opacity:.45\" onclick=\"saveServer()\">保存</button></div>\n"
            + "<button class=\"btn ghost\" id=\"srvCancel\" style=\"display:none\" onclick=\"cancelEdit()\">取消编辑</button>\n"
            + "<div id=\"msg3\"></div>\n"
            + "</div><div class=\"card\">\n"
            + "<label>服务器列表</label><div id=\"srvList\"></div>\n"
            + "</div></section>\n"
            + "<section id=\"s-pick\"><div class=\"card\">\n"
            + "<label>服务器</label><select id=\"pickSrv\" onchange=\"pickServer()\" "
            + "style=\"width:100%;padding:12px;border:1px solid #2a343f;border-radius:10px;"
            + "background:#10161d;color:#e8edf2;font-size:15px\"></select>\n"
            + "<div class=\"row\"><button class=\"btn ghost\" onclick=\"pickUp()\">上一级</button>\n"
            + "<button class=\"btn ghost\" onclick=\"loadPick()\">刷新</button></div>\n"
            + "<label>当前目录</label><div class=\"tip\" id=\"pickPath\">/</div>\n"
            + "<label>搜索当前目录文件</label>"
            + "<div class=\"row\"><input type=\"text\" id=\"pickSearch\" placeholder=\"输入片名关键字\" "
            + "style=\"flex:2\" onkeydown=\"if(event.key=='Enter')doSearch()\">"
            + "<button class=\"btn\" style=\"flex:1\" onclick=\"doSearch()\">搜索</button></div>\n"
            + "<div class=\"row\"><button class=\"btn ghost\" id=\"sortName\" onclick=\"setPickSort('name')\">按名称排序</button>\n"
            + "<button class=\"btn ghost\" id=\"sortDate\" onclick=\"setPickSort('date')\">最新日期排序</button></div>\n"
            + "<div id=\"msg4\"></div>\n"
            + "<div id=\"pickList\" style=\"margin-top:12px\"></div>\n"
            + "</div><div class=\"tip\">点文件夹进入，点影片电视直接播放，点图片电视看图（左右键翻页）。</div>\n"
            + "</section>\n"
            + "<section id=\"s-video\"><div class=\"card\">\n"
            + "<label>选择影片（可多选，排队上传，单个最大 2GB）</label>\n"
            + "<input type=\"file\" id=\"video\" multiple accept=\"video/*\" onchange=\"videoPicked()\" style=\"width:100%;padding:12px 0\">\n"
            + "<div class=\"tip\" id=\"videoInfo\"></div>\n"
            + "<progress id=\"vprog\" max=\"100\" value=\"0\"></progress>\n"
            + "<button class=\"btn\" onclick=\"uploadVideos()\">上传并在电视上播放</button>\n"
            + "<div id=\"msg5\"></div>\n"
            + "</div><div class=\"tip\">影片存在电视 Download/LumoVideo 文件夹，上传完自动播放；多选时逐个上传、逐个播放，最后一个播完停在它上面。</div>\n"
            + "</section>\n"
            + "<section id=\"s-apk\"><div class=\"card\">\n"
            + "<label>选择 APK 安装包</label>\n"
            + "<input type=\"file\" id=\"apk\" onchange=\"apkPicked()\" style=\"width:100%;padding:12px 0\">\n"
            + "<div class=\"tip\" id=\"apkInfo\"></div>\n"
            + "<progress id=\"prog\" max=\"100\" value=\"0\"></progress>\n"
            + "<button class=\"btn\" onclick=\"upload()\">上传并在电视上安装</button>\n"
            + "<button class=\"btn ghost\" onclick=\"retryInstall()\">已授权，重新安装</button>\n"
            + "<div id=\"msg2\"></div>\n"
            + "</div><div class=\"tip\">上传完成后电视会弹出系统安装界面，用遥控器确认即可。安装包存在电视 Download/lumo-install.apk，下次上传覆盖。Android 8 以上第一次要先在电视上授权「安装未知应用」，授权后点「已授权，重新安装」不用重新上传。</div>\n"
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
            + "function tab(id){['lib','pick','video','apk','log'].forEach(function(k){\n"
            + "document.getElementById('t-'+k).className=k===id?'on':'';\n"
            + "document.getElementById('s-'+k).className=k===id?'on':'';});\n"
            + "if(id==='log')loadLogs();if(id==='lib')loadServers();"
            + "if(id==='pick')loadPickServers();}\n"
            + "function show(id,text,ok){var e=document.getElementById(id);e.textContent=text;e.className=ok?'ok':'err';}\n"
            + "function apkPicked(){var f=document.getElementById('apk').files[0];"
            + "document.getElementById('apkInfo').textContent=f?"
            + "(f.name+' · '+(f.size/1048576).toFixed(1)+' MB'):'';}\n"
            + "function upload(){var f=document.getElementById('apk').files[0];\n"
            + "if(!f){show('msg2','先选 APK 文件',false);return;}\n"
            + "var xhr=new XMLHttpRequest();var prog=document.getElementById('prog');\n"
            + "prog.style.display='block';prog.value=0;\n"
            + "xhr.upload.onprogress=function(e){if(e.lengthComputable)prog.value=Math.round(e.loaded/e.total*100);};\n"
            + "xhr.onload=function(){prog.style.display='none';\n"
            + "try{var j=JSON.parse(xhr.responseText);show('msg2',j.msg||(j.ok?'已弹出安装界面':'失败'),j.ok);}\n"
            + "catch(e){show('msg2','响应异常',false);}};\n"
            + "xhr.onerror=function(){prog.style.display='none';show('msg2','上传失败，检查电视是否在线',false);};\n"
            + "show('msg2','上传中…',true);\n"
            + "xhr.open('POST','/api/upload?name='+encodeURIComponent(f.name));"
            + "xhr.setRequestHeader('Content-Type','application/octet-stream');xhr.send(f);}\n"
            + "function retryInstall(){fetch('/api/upload/retry',{method:'POST'})"
            + ".then(function(r){return r.json();})"
            + ".then(function(j){show('msg2',j.msg||(j.ok?'已弹出安装界面':'失败'),j.ok);})"
            + ".catch(function(e){show('msg2','失败：'+e,false);});}\n"
            + "function loadLogs(){fetch('/api/logs?n=300').then(function(r){return r.text();})\n"
            + ".then(function(t){var e=document.getElementById('logs');e.textContent=t;e.scrollTop=e.scrollHeight;})\n"
            + ".catch(function(){});}\n"
            + "function copyLogs(){var t=document.getElementById('logs').textContent;\n"
            + "if(navigator.clipboard){navigator.clipboard.writeText(t).then(function(){alert('日志已复制');});}\n"
            + "else alert('浏览器不支持自动复制，长按日志手动复制');}\n"
            + "function clearLogs(){fetch('/api/logs/clear',{method:'POST'}).then(loadLogs);}\n"
            + "var _srvMode=0,_editId='',_servers=[];\n"
            + "function esc(s){return String(s==null?'':s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/\"/g,'&quot;');}\n"
            + "function srvMode(m){_srvMode=m;"
            + "document.getElementById('srvTabSmb').className=m==0?'btn':'btn ghost';"
            + "document.getElementById('srvTabDav').className=m==1?'btn':'btn ghost';"
            + "document.getElementById('srvShareRow').style.display=m==0?'block':'none';"
            + "document.getElementById('srvHost').placeholder=m==0?'如 192.168.1.2':'如 http://192.168.1.8:8080/dav';}\n"
            + "function srvData(){return 'mode='+_srvMode"
            + "+'&name='+encodeURIComponent(document.getElementById('srvName').value.trim())"
            + "+'&host='+encodeURIComponent(document.getElementById('srvHost').value.trim())"
            + "+'&share='+encodeURIComponent(document.getElementById('srvShare').value.trim())"
            + "+'&user='+encodeURIComponent(document.getElementById('srvUser').value.trim())"
            + "+'&pass='+encodeURIComponent(document.getElementById('srvPass').value);}\n"
            + "function srvPost(url,body){fetch(url,{method:'POST',"
            + "headers:{'Content-Type':'application/x-www-form-urlencoded'},body:body})"
            + ".then(function(r){return r.json();}).then(function(j){"
            + "show('msg3',j.msg||(j.ok?'完成':'失败'),j.ok);"
            + "if(j.ok){cancelEdit();loadServers();}})"
            + ".catch(function(e){show('msg3','失败：'+e,false);});}\n"
            + "function addServer(){if(!document.getElementById('srvHost').value.trim())"
            + "{show('msg3','请填写地址',false);return;}srvPost('/api/servers/add',srvData());}\n"
            + "function saveServer(){if(!_editId){show('msg3','先在下面列表点一条服务器的编辑',false);return;}"
            + "if(!document.getElementById('srvHost').value.trim())"
            + "{show('msg3','请填写地址',false);return;}"
            + "srvPost('/api/servers/edit',srvData()+'&id='+encodeURIComponent(_editId));}\n"
            + "function editServer(i){var s=_servers[i];if(!s)return;_editId=s.id||'';srvMode(s.mode);"
            + "document.getElementById('srvName').value=s.name||'';"
            + "document.getElementById('srvHost').value=s.host||'';"
            + "document.getElementById('srvShare').value=s.share||'';"
            + "document.getElementById('srvUser').value=s.user||'';"
            + "document.getElementById('srvPass').value='';"
            + "document.getElementById('srvPass').placeholder='密码（留空不改）';"
            + "document.getElementById('srvSave').style.opacity='1';"
            + "document.getElementById('srvCancel').style.display='block';"
            + "window.scrollTo(0,0);}\n"
            + "function deleteServer(i){var s=_servers[i];if(!s)return;"
            + "if(!confirm('删除服务器 '+(s.name||s.host)+'？'))return;"
            + "srvPost('/api/servers/delete','id='+encodeURIComponent(s.id||''));}\n"
            + "function cancelEdit(){_editId='';"
            + "document.getElementById('srvSave').style.opacity='.45';"
            + "document.getElementById('srvCancel').style.display='none';"
            + "document.getElementById('srvPass').placeholder='';"
            + "['srvName','srvHost','srvShare','srvUser','srvPass']"
            + ".forEach(function(id){document.getElementById(id).value='';});}\n"
            + "function loadServers(){fetch('/api/servers').then(function(r){return r.json();})"
            + ".then(function(list){_servers=list;var h='';"
            + "if(!list.length)h='<div class=\"tip\">还没有服务器</div>';"
            + "for(var i=0;i<list.length;i++){var s=list[i];"
            + "h+='<div style=\"background:#10161d;border-radius:11px;padding:12px;margin-bottom:8px\">'"
            + "+'<b>'+esc(s.name||s.host)+'</b> <span class=\"tip\">'+(s.mode==0?'SMB':(s.mode==2?'本地':'WebDAV'))"
            + "+' · '+esc(s.host)+(s.share?' / '+esc(s.share):'')"
            + "+(s.user?' · '+esc(s.user):'')+'</span>'"
            + "+(s.mode==2?'</div>':'<div class=\"row\"><button class=\"btn ghost\" style=\"margin-top:10px;padding:9px\" onclick=\"editServer('+i+')\">编辑</button>'"
            + "+'<button class=\"btn ghost\" style=\"margin-top:10px;padding:9px\" onclick=\"deleteServer('+i+')\">删除</button></div></div>');}"
            + "document.getElementById('srvList').innerHTML=h;})"
            + ".catch(function(){});}\n"
            + "var _pickPath='',_pickItems=[],_pickSearching=false,_pickStack=[];\n"
            + "var _pickSort='name';try{_pickSort=localStorage.getItem('lumoPickSort')||'name';}catch(e){}\n"
            + "var _pickSeq=0;\n"
            + "function setPickSort(v){_pickSort=v;try{localStorage.setItem('lumoPickSort',v);}catch(e){}renderPick();}\n"
            + "function fmtDate(ms){if(!ms)return '';var d=new Date(ms);"
            + "function p(n){return (n<10?'0':'')+n;}"
            + "return d.getFullYear()+'-'+p(d.getMonth()+1)+'-'+p(d.getDate());}\n"
            + "function loadPickServers(){fetch('/api/servers').then(function(r){return r.json();})"
            + ".then(function(list){var sel=document.getElementById('pickSrv');var cur=sel.value;"
            + "sel.innerHTML=list.map(function(s){return '<option value=\"'+esc(s.id)+'\">'"
            + "+esc(s.name||s.host)+'（'+(s.mode==0?'SMB':(s.mode==2?'本地':'WebDAV'))+'）</option>';}).join('');"
            + "if(cur)sel.value=cur;"
            + "if(!list.length){show('msg4','还没有服务器，先在影音页添加',false);return;}"
            + "loadPick();}).catch(function(e){show('msg4','加载失败：'+e,false);});}\n"
            + "function pickServer(){_pickPath='';_pickStack=[];"
            + "document.getElementById('pickSearch').value='';loadPick();}\n"
            + "function pickUp(){"
            + "if(_pickStack.length){var st=_pickStack.pop();_pickPath=st.path;"
            + "if(st.searching){_pickItems=st.items;_pickSearching=true;"
            + "document.getElementById('pickSearch').value=st.q;"
            + "document.getElementById('pickPath').textContent='/'+_pickPath;"
            + "show('msg4','当前目录找到 '+_pickItems.length+' 项，点上一级回当前目录',true);"
            + "renderPick();return;}"
            + "document.getElementById('pickSearch').value='';loadPick();return;}"
            + "if(!_pickPath)return;"
            + "var i=_pickPath.lastIndexOf('/');_pickPath=i>0?_pickPath.substring(0,i):'';loadPick();}\n"
            + "function loadPick(){_pickSearching=false;"
            + "var id=document.getElementById('pickSrv').value;"
            + "if(!id)return;show('msg4','加载中…',true);"
            + "document.getElementById('pickPath').textContent='/'+_pickPath;"
            + "var seq=++_pickSeq;"
            + "fetch('/api/browse?id='+encodeURIComponent(id)"
            + "+'&path='+encodeURIComponent(_pickPath))"
            + ".then(function(r){return r.json();}).then(function(j){"
            + "if(seq!=_pickSeq)return;"
            + "if(!j.ok){show('msg4',j.msg||'连接失败',false);_pickItems=[];renderPick();return;}"
            + "_pickItems=j.items||[];show('msg4','共 '+_pickItems.length+' 项',true);renderPick();})"
            + ".catch(function(e){show('msg4','加载失败：'+e,false);});}\n"
            + "function renderPick(){"
            + "document.getElementById('sortName').style.opacity=_pickSort=='name'?'1':'.5';"
            + "document.getElementById('sortDate').style.opacity=_pickSort=='date'?'1':'.5';"
            + "var arr=_pickItems.map(function(f,i){return {f:f,i:i};});"
            + "arr.sort(function(a,b){if(a.f.dir!=b.f.dir)return a.f.dir?-1:1;"
            + "if(_pickSort=='date')return (b.f.mtime||0)-(a.f.mtime||0);"
            + "return a.f.name.localeCompare(b.f.name,'zh',{numeric:true});});"
            + "var h='';for(var k=0;k<arr.length;k++){var f=arr[k].f;var i=arr[k].i;"
            + "var tag=f.dir?'文件夹':(f.video?'影片':(f.image?'图片':'文件'));"
            + "var size=(f.mtime?' · '+fmtDate(f.mtime):'')"
            + "+(f.dir?'':' · '+(f.size>1073741824?(f.size/1073741824).toFixed(2)+' GB'"
            + ":(f.size/1048576).toFixed(1)+' MB'));"
            + "var isLocal=document.getElementById('pickSrv').value=='__local__';"
            + "h+='<div style=\"background:#10161d;border-radius:11px;padding:12px;margin-bottom:8px;cursor:pointer\" '"
            + "+'onclick=\"pickTap('+i+')\"><b>'+esc(f.name)+'</b> '"
            + "+'<span class=\"tip\">'+tag+size+'</span>'"
            + "+(isLocal?' <button class=\"btn ghost\" style=\"width:auto;padding:4px 12px;margin:0;float:right\" '"
            + "+'onclick=\"event.stopPropagation();pickDelete('+i+')\">删除</button>':'')+'</div>';}"
            + "document.getElementById('pickList').innerHTML="
            + "h||'<div class=\"tip\">没有可显示的项目</div>';}\n"
            + "function doSearch(){var q=document.getElementById('pickSearch').value.trim();"
            + "var id=document.getElementById('pickSrv').value;"
            + "if(!q){if(_pickSearching&&_pickStack.length"
            + "&&!_pickStack[_pickStack.length-1].searching)_pickStack.pop();"
            + "loadPick();return;}"
            + "show('msg4','搜索中…',true);"
            + "var seq=++_pickSeq;"
            + "fetch('/api/search?id='+encodeURIComponent(id)"
            + "+'&q='+encodeURIComponent(q)+'&path='+encodeURIComponent(_pickPath))"
            + ".then(function(r){return r.json();}).then(function(j){"
            + "if(seq!=_pickSeq)return;"
            + "if(!j.ok){show('msg4',j.msg||'搜索失败',false);return;}"
            + "if(!_pickSearching)_pickStack.push({path:_pickPath,searching:false});"
            + "_pickItems=j.items||[];_pickSearching=true;"
            + "show('msg4','当前目录找到 '+_pickItems.length+' 项，点上一级回当前目录',true);"
            + "renderPick();})"
            + ".catch(function(e){show('msg4','搜索失败：'+e,false);});}\n"
            + "function pickTap(i){var f=_pickItems[i];if(!f)return;"
            + "if(f.dir){_pickStack.push({path:_pickPath,searching:_pickSearching,"
            + "items:_pickItems,q:document.getElementById('pickSearch').value});"
            + "_pickPath=f.path;loadPick();return;}"
            + "if(!f.video&&!f.image){show('msg4','这不是影片或图片文件',false);return;}"
            + "var id=document.getElementById('pickSrv').value;"
            + "show('msg4',(f.image?'正在电视上看图：':'正在电视上播放：')+f.name,true);"
            + "fetch('/api/play',{method:'POST',"
            + "headers:{'Content-Type':'application/x-www-form-urlencoded'},"
            + "body:'id='+encodeURIComponent(id)+'&path='+encodeURIComponent(f.path)"
            + "+'&name='+encodeURIComponent(f.name)})"
            + ".then(function(r){return r.json();})"
            + ".then(function(j){show('msg4',j.msg||(j.ok?'已播放':'失败'),j.ok);})"
            + ".catch(function(e){show('msg4','失败：'+e,false);});}\n"
            + "function pickDelete(i){var f=_pickItems[i];if(!f)return;"
            + "if(!confirm('删除「'+f.name+'」？'+(f.dir?'文件夹里所有内容一起删，':'' )+'不可恢复'))return;"
            + "fetch('/api/delete-local',{method:'POST',"
            + "headers:{'Content-Type':'application/x-www-form-urlencoded'},"
            + "body:'path='+encodeURIComponent(f.path)})"
            + ".then(function(r){return r.json();})"
            + ".then(function(j){show('msg4',j.msg||(j.ok?'已删除':'删除失败'),j.ok);"
            + "if(j.ok){_pickItems.splice(i,1);renderPick();}})"
            + ".catch(function(e){show('msg4','删除失败：'+e,false);});}\n"
            + "function videoPicked(){var fs=document.getElementById('video').files;"
            + "var t='';for(var i=0;i<fs.length;i++)t+=fs[i].name+' · '"
            + "+(fs[i].size/1073741824).toFixed(2)+' GB<br>';"
            + "document.getElementById('videoInfo').innerHTML=t;}\n"
            + "function uploadVideos(){var fs=document.getElementById('video').files;"
            + "if(!fs.length){show('msg5','先选影片文件',false);return;}"
            + "var i=0;function next(){if(i>=fs.length){"
            + "show('msg5','全部上传完成',true);return;}"
            + "var f=fs[i];"
            + "if(f.size>2*1024*1024*1024){show('msg5',f.name+' 超过 2GB，已跳过',false);i++;next();return;}"
            + "var xhr=new XMLHttpRequest();var prog=document.getElementById('vprog');"
            + "prog.style.display='block';prog.value=0;"
            + "xhr.upload.onprogress=function(e){if(e.lengthComputable)"
            + "prog.value=Math.round(e.loaded/e.total*100);};"
            + "xhr.onload=function(){prog.style.display='none';"
            + "try{var j=JSON.parse(xhr.responseText);"
            + "show('msg5',j.msg||(j.ok?'已播放':'失败'),j.ok);}catch(e){"
            + "show('msg5','响应异常',false);}i++;next();};"
            + "xhr.onerror=function(){prog.style.display='none';"
            + "show('msg5','上传失败，检查电视是否在线',false);};"
            + "show('msg5','上传中（'+(i+1)+'/'+fs.length+'）：'+f.name,true);"
            + "xhr.open('POST','/api/video?name='+encodeURIComponent(f.name));"
            + "xhr.setRequestHeader('Content-Type','application/octet-stream');xhr.send(f);}"
            + "next();}\n"
            + "setInterval(function(){if(document.getElementById('s-log').className==='on'\n"
            + "&&document.getElementById('auto').checked)loadLogs();},3000);\n"
            + "</script></body></html>\n"
            + "";
}
