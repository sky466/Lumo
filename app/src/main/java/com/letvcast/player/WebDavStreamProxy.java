package com.letvcast.player;

import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

/**
 * WebDAV 视频流本地 HTTP 代理。
 *
 * 把带 Basic 认证的 WebDAV 视频桥接成本地 http://127.0.0.1:port/&lt;令牌&gt;/文件名
 * 流，供播放内核使用（Android 4.3 的播放器无法带认证头）。
 * 支持 Range（含 suffix）、HEAD、301/302/303/307/308 跳转、chunked/gzip 上游。
 *
 * 安全：只绑 127.0.0.1，路径带随机令牌并校验；线程上限 8，请求头限长限量；
 * stop() 关闭全部活动连接。日志不打完整 URL/query（签名直链不入日志）。
 *
 * 注意（v1.17 修复的关键 bug）：Android 4.4(API19) 之前 java.net.Socket 没有实现
 * java.io.Closeable。旧代码用 closeQuietly(Closeable...) 接收 Socket，在 API18 上
 * 会抛 ArrayStoreException。这里改为 Object... 再按类型判断关闭。
 */
public class WebDavStreamProxy implements IStreamProxy {

    private static final String TAG = "WebDavProxy";
    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_THREADS = 8;

    private ServerSocket serverSocket;
    private Thread serverThread;
    private ExecutorService pool;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Set<Socket> activeSockets =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    private String localUrl;
    private final String token;

    private String host;
    private int port;
    private String filePath;
    private String fileQuery;
    private String authHeader;
    private String contentType = "video/mp4";
    private String originalScheme = "http";
    private String fileName = "";

    public WebDavStreamProxy(String fileUrl, String username, String password) {
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        StringBuilder tb = new StringBuilder(32);
        for (byte b : raw) {
            tb.append(Character.forDigit((b >> 4) & 0xF, 16));
            tb.append(Character.forDigit(b & 0xF, 16));
        }
        this.token = tb.toString();
        try {
            URL url = new URL(fileUrl);
            String scheme = url.getProtocol().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                throw new IllegalArgumentException("只支持 http/https");
            }
            this.originalScheme = scheme;
            this.host = url.getHost();
            int p = url.getPort();
            this.port = (p > 0) ? p : ("https".equals(scheme) ? 443 : 80);
            String decodedPath = url.getPath();
            this.filePath = WebDavClient.encodePathPreserve(
                    (decodedPath == null || decodedPath.isEmpty()) ? "/" : decodedPath);
            // 保留原始 query（签名直链 ?sign=...），转发时单独编码
            this.fileQuery = url.getQuery();
            String last = decodedPath == null ? "" : decodedPath;
            int slash = last.lastIndexOf('/');
            if (slash >= 0 && slash < last.length() - 1) {
                this.fileName = WebDavClient.encodePathPreserve(last.substring(slash + 1));
                String lower = fileName.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".mkv")) contentType = "video/x-matroska";
                else if (lower.endsWith(".avi")) contentType = "video/x-msvideo";
                else if (lower.endsWith(".ts")) contentType = "video/mp2t";
                else if (lower.endsWith(".flv")) contentType = "video/x-flv";
                else if (lower.endsWith(".mov")) contentType = "video/quicktime";
                else if (lower.endsWith(".webm")) contentType = "video/webm";
                else if (lower.endsWith(".rmvb") || lower.endsWith(".rm")) contentType = "application/vnd.rn-realmedia";
            }
        } catch (Exception e) {
            LogBus.mark("PROXY", "parse url fail: " + e.getClass().getSimpleName());
            this.host = "";
            this.port = 0;
            this.filePath = "/";
            this.fileQuery = null;
        }
        if (username != null && !username.isEmpty()) {
            String cred = username + ":" + (password == null ? "" : password);
            try {
                String encoded = android.util.Base64.encodeToString(
                        cred.getBytes("UTF-8"), android.util.Base64.NO_WRAP);
                this.authHeader = "Basic " + encoded;
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public synchronized String start() throws IOException {
        if (running.get() && localUrl != null) return localUrl;   // 幂等
        if (host == null || host.isEmpty() || port <= 0) {
            throw new IOException("WebDAV 地址解析失败");
        }
        serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        final ServerSocket ss = serverSocket;
        int localPort = ss.getLocalPort();
        pool = new ThreadPoolExecutor(MAX_THREADS, MAX_THREADS, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(16),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "dav-proxy");
                        t.setDaemon(true);
                        return t;
                    }
                });
        running.set(true);
        serverThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running.get()) {
                    try {
                        final Socket client = ss.accept();
                        activeSockets.add(client);
                        try {
                            pool.execute(new Runnable() {
                                @Override
                                public void run() {
                                    handleClient(client);
                                }
                            });
                        } catch (RejectedExecutionException e) {
                            activeSockets.remove(client);
                            closeQuietly(client);
                        }
                    } catch (IOException e) {
                        if (running.get()) Log.e(TAG, "accept error", e);
                    } catch (Throwable t) {
                        LogBus.mark("PROXY", "accept throwable: " + t);
                    }
                }
            }
        }, "dav-proxy-server");
        serverThread.setDaemon(true);
        serverThread.start();
        localUrl = "http://127.0.0.1:" + localPort + "/" + token + "/"
                + (fileName.isEmpty() ? "stream" : fileName);
        LogBus.mark("PROXY", "started @" + host + ":" + port);
        return localUrl;
    }

    @Override
    public synchronized void stop() {
        running.set(false);
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        // 关闭全部活动连接（客户端 + 上游），正在传输的线程随之退出
        for (Socket s : activeSockets) closeQuietly(s);
        activeSockets.clear();
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
        localUrl = null;
    }

    /** 一次远端请求的结果；in 已做 chunked/gzip 解码。 */
    private static class Remote {
        Socket socket;
        InputStream in;
        int code;
        long contentLength = -1;      // 解码后长度（gzip 时为 -1，未知）
        String contentTypeRemote;
        String contentRange;
        boolean gzip;
    }

    /**
     * 连接远端并发起请求，跟随 301/302/303/307/308（最多 3 跳）。
     * 凭据只发完全同源；原主机为公网时拒绝重定向到私网/回环。
     * Range 参数：hasRange 时 start/end 为请求范围；suffix>0 表示 bytes=-suffix。
     */
    private Remote openRemote(boolean isHead, boolean hasRange,
                              long start, long end, long suffix) throws Exception {
        String curScheme = originalScheme;
        String curHost = host;
        int curPort = port;
        String curPath = filePath;
        String curQuery = fileQuery;
        boolean basePrivate = NetUtil.isPrivateOrLoopback(host);

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            boolean curTls = "https".equals(curScheme);
            Socket socket = NetUtil.connect(curHost, curPort, curTls, 10000);
            activeSockets.add(socket);
            Remote r = new Remote();
            r.socket = socket;
            try {
                socket.setSoTimeout(30000);
                OutputStream ros = socket.getOutputStream();
                boolean sameOrigin = curTls == "https".equals(originalScheme)
                        && curPort == port && curHost.equalsIgnoreCase(host);

                StringBuilder req = new StringBuilder();
                req.append(isHead ? "HEAD" : "GET").append(" ").append(curPath);
                if (curQuery != null && !curQuery.isEmpty()) {
                    req.append("?").append(WebDavClient.encodeQueryPreserve(curQuery));
                }
                req.append(" HTTP/1.1\r\n");
                req.append("Host: ").append(NetUtil.hostHeader(curHost, curPort, curTls)).append("\r\n");
                req.append("User-Agent: ").append(NetUtil.USER_AGENT).append("\r\n");
                req.append("Accept: */*\r\n");
                req.append("Accept-Encoding: identity\r\n");
                req.append("Connection: close\r\n");
                if (authHeader != null && sameOrigin) {
                    req.append("Authorization: ").append(authHeader).append("\r\n");
                }
                if (hasRange) {
                    req.append("Range: bytes=");
                    if (suffix > 0) {
                        req.append("-").append(suffix);
                    } else {
                        req.append(start).append("-");
                        if (end >= 0) req.append(end);
                    }
                    req.append("\r\n");
                }
                req.append("\r\n");
                ros.write(req.toString().getBytes("UTF-8"));
                ros.flush();

                InputStream rawIn = new java.io.BufferedInputStream(socket.getInputStream(), 16384);
                String statusLine = NetUtil.readLineLimited(rawIn, 65536);
                if (statusLine == null) throw new IOException("远端无响应");
                try {
                    r.code = Integer.parseInt(statusLine.split(" ")[1]);
                } catch (Exception e) {
                    throw new IOException("远端响应非法");
                }
                String location = null;
                String transferEncoding = null;
                String contentEncoding = null;
                int headerCount = 0;
                while (true) {
                    String line = NetUtil.readLineLimited(rawIn, 65536);
                    if (line == null || line.isEmpty()) break;
                    if (++headerCount > 100) throw new IOException("远端响应头过多");
                    int idx = line.indexOf(':');
                    if (idx <= 0) continue;
                    String name = line.substring(0, idx).trim().toLowerCase(Locale.ROOT);
                    String value = line.substring(idx + 1).trim();
                    if (name.equals("content-length")) {
                        try {
                            r.contentLength = Long.parseLong(value);
                        } catch (Exception ignored) {
                            r.contentLength = -1;
                        }
                    } else if (name.equals("content-type")) {
                        if (!value.isEmpty()) r.contentTypeRemote = value;
                    } else if (name.equals("content-range")) {
                        r.contentRange = value;
                    } else if (name.equals("location")) {
                        location = value;
                    } else if (name.equals("transfer-encoding")) {
                        transferEncoding = value;
                    } else if (name.equals("content-encoding")) {
                        contentEncoding = value;
                    }
                }
                LogBus.mark("PROXY", "remote " + r.code + " hop=" + hop + " @"
                        + curHost + ":" + curPort);

                if (NetUtil.isRedirect(r.code) && location != null && !location.isEmpty()
                        && hop < MAX_REDIRECTS) {
                    String[] next = NetUtil.resolveRedirect(curScheme, curHost, curPort,
                            curPath, location);
                    if (next == null) throw new IOException("重定向地址非法");
                    if (!basePrivate && NetUtil.isPrivateOrLoopback(next[1])) {
                        throw new IOException("已拒绝重定向到内网地址");
                    }
                    closeRemote(r);
                    curScheme = next[0];
                    curHost = next[1];
                    curPort = Integer.parseInt(next[2]);
                    curPath = WebDavClient.encodePathPreserve(next[3]);
                    curQuery = next[4];
                    continue;
                }

                // body 流：先按帧解码（chunked/定长），再解 gzip。
                // 请求已声明 identity，上游仍 gzip 时解压，绝不把压缩字节冒充视频转发。
                InputStream framed;
                if (transferEncoding != null
                        && transferEncoding.toLowerCase(Locale.ROOT).contains("chunked")) {
                    framed = new NetUtil.ChunkedInputStream(rawIn);
                    if (!isHead) r.contentLength = -1;   // chunked 总长未知
                } else if (r.contentLength >= 0) {
                    framed = new NetUtil.BoundedInputStream(rawIn, r.contentLength);
                } else {
                    framed = rawIn;
                }
                r.gzip = contentEncoding != null
                        && contentEncoding.toLowerCase(Locale.ROOT).contains("gzip");
                if (r.gzip && !isHead && r.code != 204 && r.code != 304) {
                    if (r.code == 206) {
                        // 部分内容 + gzip 无法可靠解码，直接报错而不是转发坏流
                        throw new IOException("上游对 Range 请求返回 gzip，无法处理");
                    }
                    r.in = new GZIPInputStream(framed);
                    r.contentLength = -1;
                } else {
                    r.in = framed;
                }
                return r;
            } catch (Exception e) {
                closeRemote(r);
                throw e;
            }
        }
        throw new IOException("重定向次数过多");
    }

    private void closeRemote(Remote r) {
        if (r == null) return;
        if (r.socket != null) {
            activeSockets.remove(r.socket);
            closeQuietly(r.socket);
        }
    }

    private void handleClient(Socket client) {
        Remote remote = null;
        try {
            client.setSoTimeout(30000);
            InputStream in = new java.io.BufferedInputStream(client.getInputStream(), 8192);
            OutputStream out = new java.io.BufferedOutputStream(client.getOutputStream(), 128 * 1024);

            String requestLine = NetUtil.readLineLimited(in, 8192);
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeSimple(out, 400, "Bad Request");
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String reqPath = parts[1];
            boolean isHead = method.equals("HEAD");
            if (!isHead && !method.equals("GET")) {
                writeSimple(out, 405, "Method Not Allowed");
                return;
            }
            // 令牌校验：路径必须是 /<token>/...
            String prefix = "/" + token;
            if (!reqPath.equals(prefix) && !reqPath.startsWith(prefix + "/")) {
                writeSimple(out, 403, "Forbidden");
                return;
            }
            String range = null;
            int headerCount = 0;
            int headerBytes = 0;
            while (true) {
                String line = NetUtil.readLineLimited(in, 8192);
                if (line == null || line.isEmpty()) break;
                headerBytes += line.length();
                if (++headerCount > 64 || headerBytes > 65536) {
                    writeSimple(out, 431, "Request Header Fields Too Large");
                    return;
                }
                if (line.toLowerCase(Locale.ROOT).startsWith("range:")) {
                    range = line.substring(6).trim();
                }
            }

            // Range 解析：bytes=start-end / bytes=start- / bytes=-suffix
            long start = 0;
            long end = -1;
            long suffix = 0;
            boolean hasRange = false;
            if (range != null && range.startsWith("bytes=")) {
                String val = range.substring(6).trim();
                int comma = val.indexOf(',');
                if (comma >= 0) val = val.substring(0, comma).trim();   // 多段只取第一段
                int dash = val.indexOf('-');
                if (dash >= 0) {
                    String startStr = val.substring(0, dash).trim();
                    String endStr = val.substring(dash + 1).trim();
                    try {
                        if (startStr.isEmpty() && !endStr.isEmpty()) {
                            suffix = Long.parseLong(endStr);
                            hasRange = true;
                        } else if (!startStr.isEmpty()) {
                            start = Long.parseLong(startStr);
                            hasRange = true;
                            if (!endStr.isEmpty()) end = Long.parseLong(endStr);
                        }
                    } catch (NumberFormatException nfe) {
                        hasRange = false;
                        start = 0;
                        end = -1;
                        suffix = 0;
                    }
                }
            }
            if (hasRange && (start < 0 || suffix < 0 || (suffix == 0 && end >= 0 && end < start))) {
                writeRangeNotSatisfiable(out, -1);
                return;
            }
            if (hasRange && suffix == 0 && start == 0 && end == -1) {
                hasRange = false;   // bytes=0- 等于全量
            }

            remote = openRemote(isHead, hasRange, start, end, suffix);
            int code = remote.code;
            if (code == 416) {
                writeRangeNotSatisfiable(out, parseRangeTotal(remote.contentRange));
                return;
            }
            if (code == 401 || code == 403) {
                writeSimple(out, 403, "Forbidden");
                return;
            }
            if (code != 200 && code != 206) {
                LogBus.mark("PROXY", "remote error code " + code);
                writeSimple(out, code >= 400 && code < 600 ? code : 502, "Bad Gateway");
                return;
            }

            // 上游忽略 Range 返回 200 时，本地切片满足请求（需知道总长）
            long skip = 0;
            long limit = -1;
            boolean partial = (code == 206);
            String contentRange = remote.contentRange;
            long outLength = remote.contentLength;
            if (hasRange && code == 200 && remote.contentLength >= 0 && !remote.gzip) {
                long total = remote.contentLength;
                long s;
                long e;
                if (suffix > 0) {
                    s = Math.max(0, total - suffix);
                    e = total - 1;
                } else {
                    s = start;
                    e = end >= 0 ? Math.min(end, total - 1) : total - 1;
                }
                if (s >= total || e < s) {
                    writeRangeNotSatisfiable(out, total);
                    return;
                }
                skip = s;
                limit = e - s + 1;
                outLength = limit;
                partial = true;
                contentRange = "bytes " + s + "-" + e + "/" + total;
            }

            StringBuilder head = new StringBuilder();
            head.append("HTTP/1.1 ").append(partial ? "206 Partial Content" : "200 OK").append("\r\n");
            if (partial && contentRange != null) {
                head.append("Content-Range: ").append(contentRange).append("\r\n");
            }
            if (outLength >= 0) {
                head.append("Content-Length: ").append(outLength).append("\r\n");
            }
            String ct = remote.contentTypeRemote != null ? remote.contentTypeRemote : contentType;
            // 响应头注入防护：去掉 CRLF
            ct = ct.replace("\r", "").replace("\n", "");
            head.append("Content-Type: ").append(ct).append("\r\n");
            head.append("Accept-Ranges: bytes\r\n");
            head.append("Connection: close\r\n\r\n");
            out.write(head.toString().getBytes("UTF-8"));
            out.flush();
            if (isHead) return;

            byte[] buf = new byte[128 * 1024];
            long remainingSkip = skip;
            while (remainingSkip > 0) {
                int n = remote.in.read(buf, 0, (int) Math.min(buf.length, remainingSkip));
                if (n == -1) return;
                remainingSkip -= n;
            }
            long total = 0;
            while (true) {
                int want = buf.length;
                if (limit >= 0) {
                    if (total >= limit) break;
                    want = (int) Math.min(want, limit - total);
                }
                int n = remote.in.read(buf, 0, want);
                if (n == -1) break;
                out.write(buf, 0, n);
                total += n;
            }
            out.flush();
            LogBus.mark("PROXY", "stream finished " + total + " bytes");
        } catch (java.net.SocketException se) {
            LogBus.mark("PROXY", "client closed (" + se.getMessage() + ")");
        } catch (Throwable e) {
            LogBus.mark("PROXY", "handleClient error: " + e);
        } finally {
            closeRemote(remote);
            activeSockets.remove(client);
            closeQuietly(client);
        }
    }

    private static long parseRangeTotal(String contentRange) {
        if (contentRange == null) return -1;
        int slash = contentRange.lastIndexOf('/');
        if (slash < 0) return -1;
        try {
            return Long.parseLong(contentRange.substring(slash + 1).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    private static void writeSimple(OutputStream out, int code, String text) throws IOException {
        out.write(("HTTP/1.1 " + code + " " + text
                + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        out.flush();
    }

    private static void writeRangeNotSatisfiable(OutputStream out, long total) throws IOException {
        out.write(("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */"
                + (total >= 0 ? String.valueOf(total) : "*")
                + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        out.flush();
    }

    /**
     * 安全关闭。参数类型必须是 Object：
     * Android 4.4 之前 Socket 不实现 Closeable，用 Closeable... 会抛
     * ArrayStoreException（就是 v1.16 闪退的真凶）。
     */
    private static void closeQuietly(Object... cs) {
        for (Object c : cs) {
            if (c == null) continue;
            try {
                if (c instanceof java.io.Closeable) {
                    ((java.io.Closeable) c).close();
                } else if (c instanceof Socket) {
                    ((Socket) c).close();
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
