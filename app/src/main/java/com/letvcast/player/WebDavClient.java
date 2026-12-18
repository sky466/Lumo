package com.letvcast.player;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * WebDAV 客户端核心（零第三方依赖，底层 Socket 手写 HTTP 请求）。
 *
 * 为什么不用 HttpURLConnection：
 * Android 4.x 的 HttpURLConnection.setRequestMethod("PROPFIND") 会把非标准方法
 * 污染成 "PROPFIND;"（追加分号），导致服务器报 "Unknown method 'PROPFIND;'"。
 * 这里直接手写 HTTP 请求，彻底绕开该 bug。
 *
 * 连接复用：同一实例 keep-alive 复用 socket（BrowseActivity 进文件夹反复 list，
 * 每次新建 TCP+TLS 握手在老电视上要卡好几秒）。响应按 Content-Length/chunked
 * 精确读完才能复用；任何异常、gzip、无长度响应都关掉连接下次重连。
 * 全部请求 synchronized，同一实例不会并发用同一条 socket。
 */
public class WebDavClient {

    private static final int MAX_PROPFIND_BYTES = 8 * 1024 * 1024;
    private static final int MAX_DOWNLOAD_BYTES = 32 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_ENTRIES = 10000;

    private String baseUrl;
    private String username;
    private String password;
    private String authHeader;

    // 解析后的主机、端口、路径前缀
    private String host;
    private int port;
    private boolean tls;
    private String pathPrefix;

    // keep-alive 连接（仅复用于与 base 完全同源的请求）
    private Socket kaSocket;
    private BufferedInputStream kaIn;
    private OutputStream kaOut;

    public WebDavClient(String baseUrl, String username, String password) {
        baseUrl = cleanUrl(baseUrl);
        while (baseUrl != null && baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
        this.username = username;
        this.password = password;

        if (username != null && !username.isEmpty()) {
            String cred = username + ":" + (password == null ? "" : password);
            try {
                String encoded = android.util.Base64.encodeToString(
                        cred.getBytes("UTF-8"), android.util.Base64.NO_WRAP);
                this.authHeader = "Basic " + encoded;
            } catch (Exception ignored) {
            }
        }

        try {
            parseBaseUrl(baseUrl);
            // baseUrl 归一化为 scheme://host[:port] + 前缀，剥掉 userinfo/query/fragment，
            // 避免内嵌凭据被拼进文件 URL 或打进日志
            StringBuilder sb = new StringBuilder();
            sb.append(tls ? "https://" : "http://").append(NetUtil.hostHeader(host, port, tls));
            if (pathPrefix != null && !pathPrefix.equals("/")) {
                sb.append(encodePathPreserve(pathPrefix));
            }
            this.baseUrl = sb.toString();
        } catch (Exception e) {
            // 地址解析失败时，host/port 保持默认，后续 request 会抛出更明确的错误
            host = "";
            port = 0;
            pathPrefix = "/";
            this.baseUrl = baseUrl;
        }
    }

    private void parseBaseUrl(String urlStr) throws Exception {
        URL url = new URL(urlStr);
        String scheme = url.getProtocol().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("只支持 http/https 地址");
        }
        this.host = url.getHost();
        if (host == null || host.isEmpty()) {
            throw new IllegalArgumentException("地址缺少主机名");
        }
        this.tls = scheme.equals("https");
        int p = url.getPort();
        this.port = (p > 0) ? p : (tls ? 443 : 80);
        if (port > 65535) throw new IllegalArgumentException("端口非法");
        String path = url.getPath();
        if (path == null || path.isEmpty()) path = "/";
        this.pathPrefix = path;
    }

    /** 关闭 keep-alive 连接（实例不再使用时调用；不调用也会在异常/进程结束时释放）。 */
    public synchronized void close() {
        closeKeepAlive();
    }

    private void closeKeepAlive() {
        if (kaSocket != null) NetUtil.closeQuiet(kaSocket);
        kaSocket = null;
        kaIn = null;
        kaOut = null;
    }

    // ============ 对外接口 ============

    public List<FileItem> list(String path) throws Exception {
        String fullPath = joinPath(pathPrefix, path);
        String body = "<?xml version=\"1.0\" encoding=\"utf-8\" ?>"
                + "<D:propfind xmlns:D=\"DAV:\">"
                + "<D:prop>"
                + "<D:resourcetype/>"
                + "<D:displayname/>"
                + "<D:getcontentlength/>"
                + "<D:getlastmodified/>"
                + "</D:prop>"
                + "</D:propfind>";
        HttpResponse resp = requestFollowing("PROPFIND", fullPath, body,
                new String[]{"Depth", "1", "Content-Type", "application/xml; charset=utf-8"},
                MAX_PROPFIND_BYTES);
        if (resp.code != 207 && resp.code != 200) {
            throw new Exception("HTTP " + resp.code);
        }
        return parsePropfind(new String(resp.body, "UTF-8"), path);
    }

    public String buildFileUrl(String path) throws Exception {
        // path 是相对路径（如 /电影/a#b.mp4，已去掉 pathPrefix），逐段编码后拼完整 URL
        String p = path == null ? "" : path;
        if (p.startsWith("http://") || p.startsWith("https://")) {
            // 完整 URL 只接受 http/https 原样返回（签名直链等）
            return p;
        }
        String rel = normalizeRelPath(p);   // 解析 . 与 ..，不许逃出根
        return baseUrl + encodePathSegments(rel);
    }

    /**
     * 下载文件内容（用于图片查看等），返回完整字节，上限 32MB。
     * @param path WebDAV href（如 /dav/照片/a.jpg）
     */
    public byte[] download(String path) throws Exception {
        String fullPath = joinPath(pathPrefix, path);
        HttpResponse resp = requestFollowing("GET", fullPath, null, null, MAX_DOWNLOAD_BYTES);
        if (resp.code != 200 && resp.code != 206) {
            throw new Exception("下载失败 HTTP " + resp.code
                    + (resp.code == 404 ? "（路径不存在）" : ""));
        }
        if (resp.body == null || resp.body.length == 0) {
            throw new Exception("下载失败：服务器返回 0 字节（可能需要跟随直链/权限不足）");
        }
        return resp.body;
    }

    public void testConnection() throws Exception {
        if (host == null || host.isEmpty() || port <= 0) {
            throw new Exception("地址格式错误，请检查是否以 http:// 或 https:// 开头");
        }
        String fullPath = joinPath(pathPrefix, "");
        String body = "<?xml version=\"1.0\"?><D:propfind xmlns:D=\"DAV:\"><D:prop><D:resourcetype/></D:prop></D:propfind>";
        HttpResponse resp;
        try {
            resp = requestFollowing("PROPFIND", fullPath, body,
                    new String[]{"Depth", "0", "Content-Type", "application/xml; charset=utf-8"},
                    MAX_PROPFIND_BYTES);
        } catch (java.net.UnknownHostException e) {
            throw new Exception("无法连接服务器（请确认地址、端口是否正确）");
        } catch (java.net.ConnectException e) {
            throw new Exception("无法连接服务器（网络不通或地址/端口错误）");
        } catch (java.net.SocketTimeoutException e) {
            throw new Exception("连接超时（请确认地址、端口是否正确）");
        } catch (Exception e) {
            String detail = e.getMessage();
            if (detail == null || detail.isEmpty()) detail = e.getClass().getSimpleName();
            throw new Exception("连接出错（" + detail + "）");
        }

        // 跟随跳转后以最终状态判定：跳登录页/跳 https 不再假报成功
        if (resp.code == 207 || resp.code == 200) {
            return;
        } else if (resp.code == 401 || resp.code == 403) {
            throw new Exception("账号或密码错误 (HTTP " + resp.code + ")");
        } else if (resp.code == 404) {
            throw new Exception("路径不存在，请检查地址是否包含 /dav 等正确路径");
        } else {
            throw new Exception("服务器返回错误 (HTTP " + resp.code + ")，可能不是 WebDAV 服务");
        }
    }

    // ============ 底层 HTTP（手写 Socket + keep-alive） ============

    private static class HttpResponse {
        int code;
        byte[] body;
        java.util.Map<String, String> headers;
        boolean reusable;
    }

    /**
     * 发请求并跟随最多 3 跳重定向（301/302/303/307/308）。
     * 凭据只发给与 base 完全同源（scheme+host+port）的目标，https→http 不带；
     * base 是公网时，重定向到私网/回环直接拒绝（防服务器把电视当内网跳板）。
     */
    private synchronized HttpResponse requestFollowing(String method, String path, String body,
                                                       String[] headers, int maxBody) throws Exception {
        String curScheme = tls ? "https" : "http";
        String curHost = host;
        int curPort = port;
        String curPath = path;
        String curQuery = null;
        String curMethod = method;
        String curBody = body;
        boolean basePrivate = NetUtil.isPrivateOrLoopback(host);

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpResponse resp = requestOnce(curScheme, curHost, curPort, curPath, curQuery,
                    curMethod, curBody, headers, maxBody);
            if (!NetUtil.isRedirect(resp.code) || resp.headers == null) return resp;
            String location = resp.headers.get("location");
            if (location == null || location.isEmpty()) return resp;
            if (hop == MAX_REDIRECTS) return resp;
            String[] next = NetUtil.resolveRedirect(curScheme, curHost, curPort, curPath, location);
            if (next == null) throw new Exception("重定向地址非法");
            if (!basePrivate && NetUtil.isPrivateOrLoopback(next[1])) {
                throw new Exception("已拒绝重定向到内网地址");
            }
            LogBus.mark("DAV", "redirect " + resp.code + " -> " + next[0] + "://"
                    + next[1] + ":" + next[2]);
            if (resp.code == 303 && !"HEAD".equals(curMethod)) {
                curMethod = "GET";
                curBody = null;
            }
            curScheme = next[0];
            curHost = next[1];
            curPort = Integer.parseInt(next[2]);
            curPath = next[3];
            curQuery = next[4];
        }
        throw new Exception("重定向次数过多");
    }

    /** 单次请求。调用方已 synchronized；同源走 keep-alive，跨源用一次性连接。 */
    private HttpResponse requestOnce(String scheme, String reqHost, int reqPort, String path,
                                     String query, String method, String body,
                                     String[] headers, int maxBody) throws Exception {
        boolean reqTls = "https".equals(scheme);
        boolean sameOrigin = reqTls == tls && reqPort == port
                && reqHost != null && host != null && reqHost.equalsIgnoreCase(host);

        // keep-alive 连接可能被服务器空闲关闭：复用失败且还没读到响应时，用新连接重试一次
        for (int attempt = 0; attempt < 2; attempt++) {
            boolean reused = false;
            Socket socket;
            BufferedInputStream in;
            OutputStream out;
            if (sameOrigin) {
                if (kaSocket == null || kaSocket.isClosed()) {
                    kaSocket = NetUtil.connect(reqHost, reqPort, reqTls, 8000);
                    kaSocket.setSoTimeout(15000);
                    kaIn = new BufferedInputStream(kaSocket.getInputStream(), 16384);
                    kaOut = kaSocket.getOutputStream();
                } else {
                    reused = true;
                }
                socket = kaSocket;
                in = kaIn;
                out = kaOut;
            } else {
                socket = NetUtil.connect(reqHost, reqPort, reqTls, 8000);
                socket.setSoTimeout(15000);
                in = new BufferedInputStream(socket.getInputStream(), 16384);
                out = socket.getOutputStream();
            }
            try {
                StringBuilder req = new StringBuilder();
                String encodedPath = encodePathPreserve(path);
                String reqLine = encodedPath.isEmpty() ? "/" : encodedPath;
                if (query != null && !query.isEmpty()) {
                    reqLine = reqLine + "?" + encodeQueryPreserve(query);
                }
                req.append(method).append(" ").append(reqLine).append(" HTTP/1.1\r\n");
                req.append("Host: ").append(NetUtil.hostHeader(reqHost, reqPort, reqTls)).append("\r\n");
                req.append("User-Agent: ").append(NetUtil.USER_AGENT).append("\r\n");
                req.append("Accept: */*\r\n");
                req.append("Accept-Encoding: identity\r\n");
                req.append("Connection: ").append(sameOrigin ? "keep-alive" : "close").append("\r\n");
                // http→https 同主机升级重定向仍带凭据（NAS 常见 301 升级）
                boolean authOrigin = sameOrigin || (reqTls && !tls
                        && reqHost != null && host != null
                        && reqHost.equalsIgnoreCase(host)
                        && (reqPort == 443 || reqPort == port));
                if (authHeader != null && authOrigin) {
                    req.append("Authorization: ").append(authHeader).append("\r\n");
                }
                if (headers != null) {
                    for (int i = 0; i + 1 < headers.length; i += 2) {
                        req.append(headers[i]).append(": ").append(headers[i + 1]).append("\r\n");
                    }
                }
                byte[] bodyBytes = (body != null && body.length() > 0)
                        ? body.getBytes("UTF-8") : null;
                if (bodyBytes != null) {
                    req.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
                }
                req.append("\r\n");
                out.write(req.toString().getBytes("UTF-8"));
                if (bodyBytes != null) out.write(bodyBytes);
                out.flush();

                HttpResponse resp = readResponse(in, method, maxBody);
                LogBus.mark("DAV", method + " -> " + resp.code
                        + " bytes=" + (resp.body == null ? -1 : resp.body.length)
                        + " @" + (reqTls ? "tls:" : "") + reqHost + ":" + reqPort
                        + (reused ? " (reuse)" : ""));
                if (!sameOrigin || !resp.reusable) {
                    NetUtil.closeQuiet(socket);
                    if (sameOrigin) {
                        kaSocket = null;
                        kaIn = null;
                        kaOut = null;
                    }
                }
                return resp;
            } catch (Exception e) {
                NetUtil.closeQuiet(socket);
                if (sameOrigin) {
                    kaSocket = null;
                    kaIn = null;
                    kaOut = null;
                }
                // 复用的旧连接已死（写失败/EOF 无响应）：换新连接重试一次；
                // 新连接失败或响应读到一半失败则直接抛，避免重复提交。
                if (reused && attempt == 0 && isStaleConnectionError(e)) {
                    continue;
                }
                throw e;
            }
        }
        throw new Exception("请求失败");
    }

    private static boolean isStaleConnectionError(Exception e) {
        if (e instanceof java.net.SocketException) return true;
        String m = String.valueOf(e.getMessage());
        return m.contains("服务器无响应") || m.contains("Broken pipe")
                || m.contains("Connection reset");
    }

    /**
     * 读响应：chunked/gzip 解码、Content-Length 读满校验、body 硬上限（流式计数）。
     * reusable=true 表示 body 已按帧精确读完且服务器允许 keep-alive。
     */
    private HttpResponse readResponse(InputStream is, String method, int maxBody) throws Exception {
        HttpResponse r = readResponseOnce(is, method, maxBody);
        // 1xx 是中间响应，真正的响应还在后面，不许当最终结果（keep-alive 会脱同步）
        while (r.code >= 100 && r.code < 200 && r.code != 101) {
            r = readResponseOnce(is, method, maxBody);
        }
        return r;
    }

    private HttpResponse readResponseOnce(InputStream is, String method, int maxBody) throws Exception {
        String statusLine = NetUtil.readLineLimited(is, 65536);
        if (statusLine == null || statusLine.isEmpty()) {
            throw new Exception("服务器无响应");
        }
        int code;
        try {
            code = Integer.parseInt(statusLine.split(" ")[1]);
        } catch (Exception e) {
            throw new Exception("服务器响应非法");
        }
        boolean http11 = statusLine.startsWith("HTTP/1.1");

        java.util.Map<String, String> respHeaders = new java.util.LinkedHashMap<String, String>();
        int headerCount = 0;
        while (true) {
            String line = NetUtil.readLineLimited(is, 65536);
            if (line == null || line.isEmpty()) break;
            if (++headerCount > 100) throw new IOException("响应头过多");
            int idx = line.indexOf(':');
            if (idx > 0) {
                respHeaders.put(line.substring(0, idx).trim().toLowerCase(Locale.ROOT),
                        line.substring(idx + 1).trim());
            }
        }

        HttpResponse resp = new HttpResponse();
        resp.code = code;
        resp.headers = respHeaders;

        boolean noBody = "HEAD".equals(method) || code == 204 || code == 304
                || (code >= 100 && code < 200);
        String conn = respHeaders.get("connection");
        boolean serverClose = conn != null && conn.toLowerCase(Locale.ROOT).contains("close");
        boolean serverKeepAlive = conn != null
                && conn.toLowerCase(Locale.ROOT).contains("keep-alive");

        if (noBody) {
            resp.body = new byte[0];
            resp.reusable = !serverClose && (http11 || serverKeepAlive);
            return resp;
        }

        String transferEncoding = respHeaders.get("transfer-encoding");
        String contentLength = respHeaders.get("content-length");
        String contentEncoding = respHeaders.get("content-encoding");
        boolean gzip = contentEncoding != null
                && contentEncoding.toLowerCase(Locale.ROOT).contains("gzip");

        InputStream framed;
        boolean framedExact;
        if (transferEncoding != null
                && transferEncoding.toLowerCase(Locale.ROOT).contains("chunked")) {
            framed = new NetUtil.ChunkedInputStream(is);
            framedExact = true;
        } else if (contentLength != null) {
            long len;
            try {
                len = Long.parseLong(contentLength.trim());
            } catch (NumberFormatException e) {
                throw new IOException("Content-Length 非法");
            }
            if (len < 0) throw new IOException("Content-Length 为负");
            if (!gzip && len > maxBody) {
                throw new IOException("响应过大（>" + (maxBody / 1024 / 1024) + "MB），已中止");
            }
            framed = new NetUtil.BoundedInputStream(is, len);
            framedExact = true;
        } else {
            framed = is;   // 无长度：读到 EOF，连接不可复用
            framedExact = false;
        }

        InputStream bodyStream = gzip ? new GZIPInputStream(framed) : framed;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[16384];
        int n;
        while ((n = bodyStream.read(buf)) != -1) {
            if (bos.size() + n > maxBody) {
                throw new IOException("响应过大（>" + (maxBody / 1024 / 1024) + "MB），已中止");
            }
            bos.write(buf, 0, n);
        }
        resp.body = bos.toByteArray();
        // gzip 解压流可能预读了帧外字节，保守起见不复用
        resp.reusable = framedExact && !gzip && !serverClose && (http11 || serverKeepAlive);
        return resp;
    }

    // ============ 工具方法 ============

    private static String joinPath(String prefix, String path) {
        String rel = normalizeRelPath(path == null ? "" : path);
        String pre = prefix == null ? "" : prefix;
        while (pre.endsWith("/")) pre = pre.substring(0, pre.length() - 1);
        if (rel.isEmpty()) return pre.isEmpty() ? "/" : pre + "/";
        return pre + rel;
    }

    /**
     * 把相对路径规范化成 /a/b 形式：解析 . 与 ..，.. 超出根时钳制在根，
     * 保证拼到 pathPrefix 后不逃出配置的根目录。
     */
    static String normalizeRelPath(String p) {
        if (p == null || p.isEmpty()) return "";
        boolean trailingSlash = p.endsWith("/");
        String[] parts = p.split("/");
        List<String> stack = new ArrayList<String>();
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) {
                if (!stack.isEmpty()) stack.remove(stack.size() - 1);
            } else {
                stack.add(part);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String part : stack) sb.append('/').append(part);
        if (trailingSlash && sb.length() > 0) sb.append('/');
        return sb.toString();
    }

    /** 只去掉空白与控制字符（粘贴地址时常见），不改全角字符——那可能是合法目录名。 */
    private static String cleanUrl(String s) {
        if (s == null) return null;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || c < 0x20 || c == 0x7f) continue;
            sb.append(c);
        }
        return sb.toString();
    }

    /** 逐段百分号编码：段内一切非未保留字符都编码（# ? % 空格中文），斜杠保留。 */
    static String encodePathSegments(String path) {
        if (path == null || path.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '/') {
                sb.append('/');
            } else if (isUnreserved(c)) {
                sb.append(c);
            } else if (Character.isHighSurrogate(c) && i + 1 < path.length()
                    && Character.isLowSurrogate(path.charAt(i + 1))) {
                encodeUtf8(sb, new String(new char[]{c, path.charAt(i + 1)}));
                i++;
            } else {
                encodeUtf8(sb, String.valueOf(c));
            }
        }
        return sb.toString();
    }

    private static boolean isUnreserved(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || "-._~".indexOf(c) >= 0;
    }

    /**
     * 对 HTTP 请求路径做编码：保留斜杠 /、已编码的 %XX、以及 ASCII 安全字符，
     * 只对中文等非 ASCII 字符和空格等做百分号编码。
     * 公开供 WebDavStreamProxy 等复用。
     */
    public static String encodePathPreserve(String path) {
        if (path == null || path.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '/') {
                sb.append('/');
            } else if (c == '%' && i + 2 < path.length()
                    && isHex(path.charAt(i + 1)) && isHex(path.charAt(i + 2))) {
                sb.append(c).append(path.charAt(i + 1)).append(path.charAt(i + 2));
                i += 2;
            } else if (isSafeChar(c)) {
                sb.append(c);
            } else if (Character.isHighSurrogate(c) && i + 1 < path.length()
                    && Character.isLowSurrogate(path.charAt(i + 1))) {
                encodeUtf8(sb, new String(new char[]{c, path.charAt(i + 1)}));
                i++;
            } else {
                encodeUtf8(sb, String.valueOf(c));
            }
        }
        return sb.toString();
    }

    /** query 编码：保留 %XX 与 query 安全字符（&=+ 等），编码空格/中文/#。 */
    static String encodeQueryPreserve(String query) {
        if (query == null || query.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < query.length(); i++) {
            char c = query.charAt(i);
            if (c == '%' && i + 2 < query.length()
                    && isHex(query.charAt(i + 1)) && isHex(query.charAt(i + 2))) {
                sb.append(c).append(query.charAt(i + 1)).append(query.charAt(i + 2));
                i += 2;
            } else if (isSafeChar(c) || "/?&=+".indexOf(c) >= 0) {
                sb.append(c);
            } else if (Character.isHighSurrogate(c) && i + 1 < query.length()
                    && Character.isLowSurrogate(query.charAt(i + 1))) {
                encodeUtf8(sb, new String(new char[]{c, query.charAt(i + 1)}));
                i++;
            } else {
                encodeUtf8(sb, String.valueOf(c));
            }
        }
        return sb.toString();
    }

    private static void encodeUtf8(StringBuilder sb, String s) {
        try {
            byte[] bs = s.getBytes("UTF-8");
            for (byte b : bs) {
                sb.append('%');
                String hex = Integer.toHexString(b & 0xFF).toUpperCase(Locale.ROOT);
                if (hex.length() == 1) sb.append('0');
                sb.append(hex);
            }
        } catch (Exception e) {
            sb.append(s);
        }
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static boolean isSafeChar(char c) {
        if (c >= 'a' && c <= 'z') return true;
        if (c >= 'A' && c <= 'Z') return true;
        if (c >= '0' && c <= '9') return true;
        return "-._~!$&'()*+,;=:@".indexOf(c) >= 0;
    }

    // ============ XML 解析 ============

    private List<FileItem> parsePropfind(String xml, String currentPath) throws Exception {
        List<FileItem> items = new ArrayList<FileItem>();

        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(true);
        // XXE fail-closed：每个 feature 独立设置；无法禁用 DOCTYPE 时，
        // 先预检 XML 里有没有 DOCTYPE，有就拒绝解析，绝不带着外部实体风险硬解析。
        boolean doctypeDisabled = false;
        try {
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            doctypeDisabled = true;
        } catch (Throwable ignored) {
        }
        try {
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        } catch (Throwable ignored) {
        }
        try {
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        } catch (Throwable ignored) {
        }
        try {
            dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        } catch (Throwable ignored) {
        }
        try {
            dbf.setExpandEntityReferences(false);
        } catch (Throwable ignored) {
        }
        try {
            dbf.setXIncludeAware(false);
        } catch (Throwable ignored) {
        }
        if (!doctypeDisabled && xml.toUpperCase(Locale.ROOT).contains("<!DOCTYPE")) {
            throw new Exception("服务器返回的目录 XML 含 DOCTYPE，已拒绝解析");
        }
        DocumentBuilder db = dbf.newDocumentBuilder();
        Document doc = db.parse(new java.io.ByteArrayInputStream(xml.getBytes("UTF-8")));

        NodeList responses = doc.getElementsByTagNameNS("DAV:", "response");
        if (responses.getLength() == 0) {
            responses = doc.getElementsByTagNameNS("*", "response");
        }
        if (responses.getLength() == 0) {
            responses = doc.getElementsByTagName("response");
        }
        String normalizedCurrent = normalizePath(currentPath);
        for (int i = 0; i < responses.getLength() && items.size() < MAX_ENTRIES; i++) {
            Element resp = (Element) responses.item(i);
            String href = getChildText(resp, "href");
            if (href == null) continue;

            // 先在编码形态剥 fragment/query，再解码：文件名里的 %23/%3F 不能被截断
            String rawHref = href.trim();
            int hash = rawHref.indexOf('#');
            if (hash >= 0) rawHref = rawHref.substring(0, hash);
            int qq = rawHref.indexOf('?');
            if (qq >= 0) rawHref = rawHref.substring(0, qq);
            String decodedHref = safeDecode(rawHref);
            // 归一化成「相对 pathPrefix 的路径」；.. 逃出根或 href 指向别的
            // 主机的条目直接丢弃，不让服务器把用户带出配置的根目录。
            String relPath = toRelativePath(decodedHref, currentPath);
            if (relPath == null) continue;
            if (relPath.equals(normalizedCurrent)) continue;

            boolean isDir = resp.getElementsByTagNameNS("DAV:", "collection").getLength() > 0
                    || resp.getElementsByTagNameNS("*", "collection").getLength() > 0
                    || resp.getElementsByTagName("collection").getLength() > 0;

            String displayName = getChildText(resp, "displayname");
            long size = 0;
            String sizeStr = getChildText(resp, "getcontentlength");
            if (sizeStr != null) {
                try { size = Long.parseLong(sizeStr.trim()); } catch (Exception ignored) {}
                if (size < 0) size = 0;
            }
            String modified = getChildText(resp, "getlastmodified");

            if (displayName == null || displayName.trim().isEmpty()) {
                displayName = extractNameFromHref(relPath);
            }
            if (displayName == null || displayName.trim().isEmpty()
                    || displayName.trim().equals("/") || displayName.trim().equals("..")) {
                continue;
            }
            // 显示名只取最后一段，防止服务器用 ../ 之类名字误导界面
            String name = displayName.trim();
            int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
            if (slash >= 0 && slash < name.length() - 1) name = name.substring(slash + 1);

            items.add(new FileItem(name, relPath, isDir, size, modified));
        }
        return items;
    }

    private static String getChildText(Element parent, String tagName) {
        NodeList list = parent.getElementsByTagNameNS("DAV:", tagName);
        if (list.getLength() == 0) list = parent.getElementsByTagNameNS("*", tagName);
        if (list.getLength() == 0) list = parent.getElementsByTagName(tagName);
        if (list.getLength() > 0) {
            Node n = list.item(0);
            if (n != null) return n.getTextContent();
        }
        return null;
    }

    /**
     * 把 PROPFIND 返回的 href 归一化成「相对 pathPrefix 的路径」（如 /电影）。
     * 兼容完整 URL、带前缀相对路径、不带前缀相对路径、相对当前目录四种形式。
     *
     * @return 归一化路径；href 含 .. 逃出根目录、或指向其它主机时返回 null（丢弃该条目）
     */
    private String toRelativePath(String href, String currentPath) {
        if (href == null) return null;
        String h = href.trim();
        if (h.isEmpty()) return null;
        int hash = h.indexOf('#');
        if (hash >= 0) h = h.substring(0, hash);
        int q = h.indexOf('?');
        if (q >= 0) h = h.substring(0, q);
        if (h.isEmpty()) return null;

        if (h.startsWith("http://") || h.startsWith("https://") || h.startsWith("//")) {
            String[] r = NetUtil.resolveRedirect(tls ? "https" : "http", host, port, "/", h);
            if (r == null) return null;
            // href 指向别的主机/端口：不是这个服务器的条目，丢弃
            if (!r[1].equalsIgnoreCase(host) || Integer.parseInt(r[2]) != port) return null;
            h = r[3];
        } else if (!h.startsWith("/")) {
            // 相对当前目录
            String base = normalizeRelPath(currentPath == null ? "" : currentPath);
            h = base + "/" + h;
        }

        // dot-segment 规范化，.. 超出根即判定逃逸
        String normalized = normalizeStrict(h);
        if (normalized == null) return null;

        String prefix = pathPrefix;
        if (prefix != null && !prefix.isEmpty() && !"/".equals(prefix)) {
            String normPrefix = normalizePath(prefix);
            if (normalized.equals(normPrefix)) return "";
            if (normalized.startsWith(normPrefix + "/")) {
                return normalized.substring(normPrefix.length());
            }
            // 不以 prefix 开头：服务器已剥掉前缀，按相对路径处理
            return normalized;
        }
        return normalized;
    }

    /** dot-segment 规范化；.. 超出根返回 null。 */
    private static String normalizeStrict(String p) {
        String[] parts = p.split("/");
        List<String> stack = new ArrayList<String>();
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) {
                if (stack.isEmpty()) return null;
                stack.remove(stack.size() - 1);
            } else {
                stack.add(part);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String part : stack) sb.append('/').append(part);
        return sb.toString();
    }

    private static String extractNameFromHref(String relPath) {
        if (relPath == null) return null;
        String s = relPath;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        int idx = s.lastIndexOf('/');
        if (idx >= 0 && idx < s.length() - 1) {
            return s.substring(idx + 1);
        }
        return s.isEmpty() ? null : s;
    }

    private static String safeDecode(String s) {
        try {
            // URLDecoder 会把 '+' 当空格，但 WebDAV href 里的 '+' 是字面加号，
            // 先把它转成 %2B 再解码，避免文件名里的 + 被破坏。
            return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String normalizePath(String p) {
        if (p == null) return "";
        String s = p;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) return "";
        if (!s.startsWith("/")) s = "/" + s;
        return s;
    }
}
