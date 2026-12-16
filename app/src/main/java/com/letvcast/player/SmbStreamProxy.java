package com.letvcast.player;

import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * SMB 视频流本地 HTTP 代理。
 *
 * <p>把 smb:// 文件桥接成 http://127.0.0.1:port/&lt;随机令牌&gt;/ 流，供 ijk /
 * 系统 MediaPlayer 播放，支持 Range 请求（进度条拖动，含 suffix range）。
 *
 * <p>安全边界：只绑回环地址，URL 带 128 位随机令牌、请求路径不符直接 404；
 * 并发连接上限 8，请求行/头有长度与数量上限，stop 关闭全部已接受连接。
 * 旧版 new ServerSocket(0) 绑所有网卡且无鉴权，局域网任何设备扫到端口
 * 就能下载正在播放的文件。
 *
 * <p>底层走 {@link SmbClient} 的统一句柄，SMB2/SMB1 都能用，协议细节与上层无关；
 * SMB2 会话由 SmbClient 的静态缓存复用，不再每播一次重新协商认证。
 */
public class SmbStreamProxy implements IStreamProxy {

    private static final String TAG = "SmbStreamProxy";
    private static final int MAX_CONNECTIONS = 8;
    private static final int MAX_LINE = 8192;
    private static final int MAX_HEADERS = 64;
    private static final int MAX_HEADER_BYTES = 65536;

    private ServerSocket serverSocket;
    private Thread serverThread;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Semaphore permits = new Semaphore(MAX_CONNECTIONS);
    private final Set<Socket> activeSockets =
            Collections.synchronizedSet(new HashSet<Socket>());
    private volatile String tokenPath;
    private volatile String listenUrl;
    private volatile int generation;

    private final String host;
    private final int port;
    private final String share;
    private final String path;
    private final String username;
    private final String password;
    private volatile String contentType = "video/mp4";

    /** 共享客户端：多个请求复用同一条 SMB 会话，少一轮协商 */
    private SmbClient client;

    /**
     * @param smbUrl smb://host[:port]/share/path（百分号编码）
     */
    public SmbStreamProxy(String smbUrl, String user, String password) {
        String[] parts = SmbClient.parseUrl(smbUrl);
        if (parts == null) {
            this.host = "";
            this.port = 445;
            this.share = "";
            this.path = "";
        } else {
            this.host = parts[0];
            int p = 445;
            try {
                p = Integer.parseInt(parts[1]);
            } catch (Exception ignored) {
            }
            this.port = (p >= 1 && p <= 65535) ? p : 445;
            this.share = parts[2];
            this.path = parts[3];
        }
        this.username = user;
        this.password = password;
    }

    public SmbStreamProxy(String host, int port, String share, String path, String user, String password) {
        this.host = host;
        this.port = (port >= 1 && port <= 65535) ? port : 445;
        this.share = share;
        this.path = path;
        this.username = user;
        this.password = password;
    }

    public void setContentType(String type) {
        if (type == null) return;
        // 过滤 CRLF 等控制字符，防响应头注入
        StringBuilder sb = new StringBuilder(type.length());
        for (int i = 0; i < type.length(); i++) {
            char c = type.charAt(i);
            if (c >= 0x20 && c < 0x7F) sb.append(c);
        }
        String clean = sb.toString().trim();
        if (!clean.isEmpty()) this.contentType = clean;
    }

    @Override
    public synchronized String start() throws IOException {
        if (running.get() && serverSocket != null && !serverSocket.isClosed()) {
            return listenUrl;   // 幂等：重复 start 不再泄漏旧监听 socket
        }
        if (host == null || host.isEmpty()) {
            throw new IOException("SMB 地址解析失败");
        }
        byte[] tokenBytes = new byte[16];
        new SecureRandom().nextBytes(tokenBytes);
        StringBuilder tb = new StringBuilder(32);
        for (byte b : tokenBytes) {
            tb.append(Character.forDigit((b >> 4) & 0xF, 16));
            tb.append(Character.forDigit(b & 0xF, 16));
        }
        tokenPath = "/" + tb.toString() + "/";
        final int gen = ++generation;
        final ServerSocket ss = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        serverSocket = ss;
        running.set(true);

        serverThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running.get() && gen == generation) {
                    Socket clientSocket;
                    try {
                        clientSocket = ss.accept();
                    } catch (IOException e) {
                        if (running.get() && gen == generation) Log.e(TAG, "accept error", e);
                        break;
                    }
                    if (!permits.tryAcquire()) {
                        closeQuietly(clientSocket);   // 并发已满，直接拒绝
                        continue;
                    }
                    final Socket accepted = clientSocket;
                    activeSockets.add(accepted);
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                handleClient(accepted, gen);
                            } finally {
                                activeSockets.remove(accepted);
                                permits.release();
                            }
                        }
                    }, "smb-http").start();
                }
            }
        }, "smb-proxy");
        serverThread.start();

        listenUrl = "http://127.0.0.1:" + ss.getLocalPort() + tokenPath;
        return listenUrl;
    }

    private synchronized SmbClient client() {
        if (client == null) {
            client = new SmbClient(host, port, share, username, password);
        }
        return client;
    }

    private void handleClient(Socket sock, int gen) {
        SmbHandle h = null;
        try {
            sock.setSoTimeout(30000);
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null) return;
            String[] reqParts = requestLine.split(" ");
            if (reqParts.length < 2) {
                writeSimple(out, 400, "Bad Request");
                return;
            }
            String method = reqParts[0].toUpperCase(Locale.ROOT);
            String target = reqParts[1];
            boolean isHead = "HEAD".equals(method);
            if (!isHead && !"GET".equals(method)) {
                writeSimple(out, 405, "Method Not Allowed");
                return;
            }
            String expected = tokenPath;
            if (expected == null || !(target.equals(expected)
                    || target.startsWith(expected + "?"))) {
                writeSimple(out, 404, "Not Found");
                return;
            }
            String range = null;
            String line;
            int headerCount = 0;
            int headerBytes = requestLine.length();
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                if (++headerCount > MAX_HEADERS) throw new IOException("请求头过多");
                headerBytes += line.length();
                if (headerBytes > MAX_HEADER_BYTES) throw new IOException("请求头过大");
                if (line.toLowerCase(Locale.ROOT).startsWith("range:")) {
                    range = line.substring(6).trim();
                }
            }
            if (gen != generation || !running.get()) return;

            h = client().open(path);
            final long fileLength = h.size();
            if (fileLength < 0) {
                writeSimple(out, 500, "Internal Server Error");
                return;
            }

            long start = 0;
            long end = fileLength - 1;
            boolean hasRange = false;
            boolean unsatisfiable = false;
            if (range != null && range.startsWith("bytes=") && range.indexOf(',') < 0) {
                String val = range.substring(6).trim();
                int dash = val.indexOf('-');
                if (dash >= 0) {
                    String startStr = val.substring(0, dash).trim();
                    String endStr = val.substring(dash + 1).trim();
                    try {
                        if (startStr.isEmpty()) {
                            // suffix range：bytes=-500 表示最后 500 字节
                            long suffix = Long.parseLong(endStr);
                            if (suffix <= 0 || fileLength == 0) {
                                unsatisfiable = true;
                            } else {
                                start = Math.max(0, fileLength - suffix);
                                end = fileLength - 1;
                                hasRange = true;
                            }
                        } else {
                            start = Long.parseLong(startStr);
                            end = endStr.isEmpty() ? fileLength - 1 : Long.parseLong(endStr);
                            if (start < 0 || start >= fileLength || end < start) {
                                unsatisfiable = true;
                            } else {
                                if (end >= fileLength) end = fileLength - 1;
                                hasRange = true;
                            }
                        }
                    } catch (NumberFormatException nfe) {
                        // 语法非法的 Range 按 RFC 忽略，返回全量
                        start = 0;
                        end = fileLength - 1;
                        hasRange = false;
                    }
                }
            }
            if (unsatisfiable) {
                out.write("HTTP/1.1 416 Range Not Satisfiable\r\n".getBytes("UTF-8"));
                out.write(("Content-Range: bytes */" + fileLength + "\r\n").getBytes("UTF-8"));
                out.write("Content-Length: 0\r\nConnection: close\r\n\r\n".getBytes("UTF-8"));
                out.flush();
                return;
            }

            if (hasRange) {
                out.write("HTTP/1.1 206 Partial Content\r\n".getBytes("UTF-8"));
                out.write(("Content-Range: bytes " + start + "-" + end + "/" + fileLength + "\r\n").getBytes("UTF-8"));
                out.write(("Content-Length: " + (end - start + 1) + "\r\n").getBytes("UTF-8"));
            } else {
                out.write("HTTP/1.1 200 OK\r\n".getBytes("UTF-8"));
                out.write(("Content-Length: " + fileLength + "\r\n").getBytes("UTF-8"));
            }
            out.write(("Content-Type: " + contentType + "\r\n").getBytes("UTF-8"));
            out.write("Accept-Ranges: bytes\r\n".getBytes("UTF-8"));
            out.write("Connection: close\r\n\r\n".getBytes("UTF-8"));

            if (isHead || fileLength == 0) {
                out.flush();
                return;
            }

            h.seek(start);
            byte[] buf = new byte[65536];
            long remaining = end - start + 1;
            while (remaining > 0 && running.get() && gen == generation) {
                int toRead = (int) Math.min(buf.length, remaining);
                int n = h.read(buf, 0, toRead);
                if (n <= 0) break;
                out.write(buf, 0, n);
                remaining -= n;
            }
            out.flush();
        } catch (Exception e) {
            Log.e(TAG, "handle client error", e);
        } finally {
            if (h != null) h.close();
            closeQuietly(sock);
        }
    }

    private static void writeSimple(OutputStream out, int code, String text) throws IOException {
        out.write(("HTTP/1.1 " + code + " " + text + "\r\n"
                + "Content-Length: 0\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        out.flush();
    }

    @Override
    public synchronized void stop() {
        generation++;
        running.set(false);
        ServerSocket ss;
        synchronized (this) {
            ss = serverSocket;
            serverSocket = null;
            listenUrl = null;
            tokenPath = null;
        }
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        // 关闭全部已接受连接，正在传输的请求立即断开
        Socket[] actives;
        synchronized (activeSockets) {
            actives = activeSockets.toArray(new Socket[activeSockets.size()]);
        }
        for (Socket s : actives) closeQuietly(s);
        synchronized (this) {
            if (client != null) {
                client.close();   // 只减会话缓存引用，不关共享会话
                client = null;
            }
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (Exception ignored) {
        }
    }

    /** 读取一行，有长度上限（防无界请求行耗尽内存） */
    private static String readLine(InputStream is) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        int c;
        while ((c = is.read()) != -1) {
            if (c == '\n') {
                byte[] data = bos.toByteArray();
                int len = data.length;
                if (len > 0 && data[len - 1] == '\r') len--;
                return new String(data, 0, len, "UTF-8");
            }
            bos.write(c);
            if (bos.size() > MAX_LINE) throw new IOException("请求行过长");
        }
        if (bos.size() == 0) return null;
        byte[] data = bos.toByteArray();
        int len = data.length;
        if (len > 0 && data[len - 1] == '\r') len--;
        return new String(data, 0, len, "UTF-8");
    }
}
