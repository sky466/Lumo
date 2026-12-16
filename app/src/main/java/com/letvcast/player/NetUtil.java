package com.letvcast.player;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * 建连工具：明文 socket 或 TLS socket，并集中放 HTTP 客户端共用的小工具
 * （重定向解析、私网判定、限长读行、chunked 解码），避免 WebDavClient 与
 * WebDavStreamProxy 各写一份、行为不一致。
 *
 * TLS 策略（TOFU 指纹固定）：
 * <ul>
 *   <li>先严格校验（系统根证书 + 主机名）。</li>
 *   <li>网络类错误（DNS/拒绝/超时/协议协商失败）直接失败，绝不降级——
 *       降级救不了网络问题，只会把凭据送给中间人。</li>
 *   <li>只有证书类失败（自签/过期/主机名不匹配，老电视根证书库缺新根也算）
 *       才走宽松握手，并把对方证书 SHA-256 指纹按 host:port 固定下来
 *       （SharedPreferences 持久化，init 没被调用时退化为进程内记忆）。</li>
 *   <li>之后同一 host:port 只接受指纹相同的证书，不一致直接失败。</li>
 * </ul>
 */
final class NetUtil {

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    static final String USER_AGENT = UA;

    /** host:port（小写）→ 证书 SHA-256 指纹（hex）。进程内缓存，init 后与 prefs 同步。 */
    private static final Map<String, String> PINS = new ConcurrentHashMap<String, String>();
    private static volatile SharedPreferences pinPrefs;

    private NetUtil() {
    }

    /** App 启动时调用一次，让 TOFU 指纹能持久化；没调用也不崩，只是进程内记忆。 */
    static void init(Context ctx) {
        if (ctx == null || pinPrefs != null) return;
        try {
            pinPrefs = ctx.getApplicationContext()
                    .getSharedPreferences("netutil_tofu", Context.MODE_PRIVATE);
            Map<String, ?> all = pinPrefs.getAll();
            for (Map.Entry<String, ?> e : all.entrySet()) {
                if (e.getValue() instanceof String) {
                    PINS.put(e.getKey(), (String) e.getValue());
                }
            }
        } catch (Throwable ignored) {
            // 拿不到 prefs 就退化为进程内记忆
        }
    }

    private static String pinKey(String host, int port) {
        return host.toLowerCase(Locale.ROOT) + ":" + port;
    }

    private static void savePin(String key, String fingerprint) {
        PINS.put(key, fingerprint);
        SharedPreferences p = pinPrefs;
        if (p != null) {
            try {
                p.edit().putString(key, fingerprint).apply();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 证书类失败的标记异常，与网络类错误区分。 */
    private static class CertFailure extends IOException {
        CertFailure(String msg) {
            super(msg);
        }
    }

    /** 建立连接；tls=true 时完成 TLS 握手后返回 SSLSocket */
    static Socket connect(String host, int port, boolean tls, int connectTimeoutMs) throws IOException {
        if (!tls) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(host, port), connectTimeoutMs);
                s.setSoTimeout(30000);
                return s;
            } catch (IOException e) {
                closeQuiet(s);
                throw e;
            }
        }
        String key = pinKey(host, port);
        String pinned = PINS.get(key);
        if (pinned != null) {
            // 已固定过指纹：直接宽松握手 + 指纹比对，不再先试严格（省一次失败握手，
            // 进文件夹时少等一轮）。指纹不一致 = 证书换了或中间人，直接失败。
            SSLSocket ssl = lenientTls(host, port, connectTimeoutMs);
            String fp = fingerprint(ssl);
            if (fp == null || !fp.equals(pinned)) {
                closeQuiet(ssl);
                throw new IOException("证书指纹与首次记录不一致，已拒绝连接 " + host + ":" + port);
            }
            return ssl;
        }
        try {
            Socket s = strictTls(host, port, connectTimeoutMs);
            LogBus.mark("NET", "TLS ok " + host + ":" + port + " "
                    + ((SSLSocket) s).getSession().getProtocol());
            return s;
        } catch (CertFailure certErr) {
            LogBus.mark("NET", "TLS 证书校验失败(" + certErr.getMessage()
                    + ")，TOFU 固定指纹 " + host + ":" + port);
            SSLSocket ssl = lenientTls(host, port, connectTimeoutMs);
            String fp = fingerprint(ssl);
            if (fp == null) {
                closeQuiet(ssl);
                throw new IOException("TLS connect failed: 无法读取对方证书 " + host + ":" + port);
            }
            savePin(key, fp);
            LogBus.mark("NET", "TLS TOFU 已固定 " + host + ":" + port);
            return ssl;
        }
        // 网络类错误（UnknownHost/Connect/Timeout/协议协商）从 strictTls 原样抛出，不降级。
    }

    private static Socket strictTls(String host, int port, int timeout) throws IOException {
        Socket plain = new Socket();
        SSLSocket ssl = null;
        try {
            plain.connect(new InetSocketAddress(host, port), timeout);
            plain.setSoTimeout(30000);
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            ssl = (SSLSocket) f.createSocket(plain, host, port, true);
            enableModernProtocols(ssl);
            ssl.startHandshake();
            verifyHostname(host, ssl);
            return ssl;
        } catch (IOException e) {
            closeQuiet(ssl != null ? ssl : plain);
            if (isCertificateError(e)) {
                throw new CertFailure(String.valueOf(e));
            }
            throw e;
        } catch (RuntimeException e) {
            closeQuiet(ssl != null ? ssl : plain);
            throw e;
        }
    }

    private static SSLSocket lenientTls(String host, int port, int timeout) throws IOException {
        Socket plain = new Socket();
        SSLSocket ssl = null;
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{TRUST_ALL}, new SecureRandom());
            plain.connect(new InetSocketAddress(host, port), timeout);
            plain.setSoTimeout(30000);
            ssl = (SSLSocket) ctx.getSocketFactory().createSocket(plain, host, port, true);
            enableModernProtocols(ssl);
            ssl.startHandshake();
            return ssl;
        } catch (Exception e) {
            closeQuiet(ssl != null ? ssl : plain);
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("TLS connect failed: " + e);
        }
    }

    /** 证书链/过期/自签等证书类错误才返回 true；网络与协议错误返回 false。 */
    private static boolean isCertificateError(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof CertificateException) return true;
            String name = c.getClass().getName();
            if (name.contains("CertPathValidator") || name.contains("Certificate")) return true;
            if (c instanceof SSLHandshakeException) {
                String m = String.valueOf(c.getMessage()).toLowerCase(Locale.ROOT);
                if (m.contains("certificate") || m.contains("trust anchor")
                        || m.contains("certpath") || m.contains("hostname")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String fingerprint(SSLSocket ssl) {
        try {
            Certificate[] certs = ssl.getSession().getPeerCertificates();
            if (certs == null || certs.length == 0) return null;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(certs[0].getEncoded());
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** 只启用 TLS1.2（API18 默认不开）；设置失败则退回系统默认列表，不主动开 1.0/1.1。 */
    private static void enableModernProtocols(SSLSocket ssl) {
        try {
            ssl.setEnabledProtocols(new String[]{"TLSv1.2"});
        } catch (Throwable t) {
            LogBus.mark("NET", "setEnabledProtocols TLSv1.2 fail, use default: " + t);
        }
    }

    private static void verifyHostname(String host, SSLSocket ssl) throws IOException {
        HostnameVerifier hv = HttpsURLConnection.getDefaultHostnameVerifier();
        SSLSession session = ssl.getSession();
        if (hv != null && !hv.verify(host, session)) {
            // 主机名不匹配也走 TOFU：指纹固定后，换证书的中间人仍然进不来。
            throw new CertFailure("hostname verify failed: " + host);
        }
    }

    private static final X509TrustManager TRUST_ALL = new X509TrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    };

    static void closeQuiet(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (Throwable ignored) {
        }
    }

    static String schemeOf(String url) {
        if (url == null) return "http";
        return url.toLowerCase(Locale.ROOT).startsWith("https") ? "https" : "http";
    }

    // ================= HTTP 共用工具 =================

    /** Host 头：IPv6 字面量加方括号，非默认端口带端口。 */
    static String hostHeader(String host, int port, boolean tls) {
        String h = host == null ? "" : host;
        if (h.indexOf(':') >= 0 && !h.startsWith("[")) h = "[" + h + "]";
        if ((tls && port != 443) || (!tls && port != 80)) h = h + ":" + port;
        return h;
    }

    /**
     * host 是否为私网/回环/链路本地地址。只认 IP 字面量与 localhost；
     * 域名不做 DNS 解析（解析本身可能被 rebinding），按公网处理。
     */
    static boolean isPrivateOrLoopback(String host) {
        if (host == null || host.isEmpty()) return false;
        String h = host.toLowerCase(Locale.ROOT);
        if (h.equals("localhost") || h.endsWith(".localhost")) return true;
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.indexOf(':') >= 0) {
            // IPv6：::1 回环、fe80::/10 链路本地、fc00::/7 唯一本地、:: 未指定
            return h.equals("::1") || h.equals("::")
                    || h.startsWith("fe8") || h.startsWith("fe9")
                    || h.startsWith("fea") || h.startsWith("feb")
                    || h.startsWith("fc") || h.startsWith("fd");
        }
        int[] o = parseIpv4(h);
        if (o == null) return false;
        if (o[0] == 10 || o[0] == 127 || o[0] == 0) return true;
        if (o[0] == 172 && o[1] >= 16 && o[1] <= 31) return true;
        if (o[0] == 192 && o[1] == 168) return true;
        if (o[0] == 169 && o[1] == 254) return true;
        if (o[0] == 100 && o[1] >= 64 && o[1] <= 127) return true; // CGNAT
        return false;
    }

    static int[] parseIpv4(String h) {
        String[] p = h.split("\\.");
        if (p.length != 4) return null;
        int[] o = new int[4];
        for (int i = 0; i < 4; i++) {
            try {
                if (p[i].isEmpty() || p[i].length() > 3) return null;
                o[i] = Integer.parseInt(p[i]);
            } catch (NumberFormatException e) {
                return null;
            }
            if (o[i] < 0 || o[i] > 255) return null;
        }
        return o;
    }

    static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    /**
     * 按 RFC 3986 解析重定向 Location。
     *
     * @return {scheme, host, port, path, query}，path 已做 dot-segment 规范化
     *         （未编码，调用方发送前再百分号编码），query 可为 null；解析失败返回 null。
     */
    static String[] resolveRedirect(String curScheme, String curHost, int curPort,
                                    String curPath, String location) {
        if (location == null) return null;
        String loc = location.trim();
        if (loc.isEmpty()) return null;
        // fragment 不发送
        int hash = loc.indexOf('#');
        if (hash >= 0) loc = loc.substring(0, hash);
        if (loc.isEmpty()) return null;

        String scheme = curScheme;
        String host = curHost;
        int port = curPort;
        String rest = loc;

        int schemeEnd = loc.indexOf("://");
        if (schemeEnd > 0) {
            scheme = loc.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return null;
            rest = loc.substring(schemeEnd + 3);
            String[] auth = splitAuthority(rest);
            if (auth == null) return null;
            host = auth[0];
            port = parsePort(auth[1], scheme);
            rest = auth[2];
        } else if (loc.startsWith("//")) {
            rest = loc.substring(2);
            String[] auth = splitAuthority(rest);
            if (auth == null) return null;
            host = auth[0];
            port = parsePort(auth[1], scheme);
            rest = auth[2];
        }
        if (host == null || host.isEmpty() || port <= 0 || port > 65535) return null;

        String path;
        String query = null;
        int q = rest.indexOf('?');
        if (q >= 0) {
            path = rest.substring(0, q);
            query = rest.substring(q + 1);
            if (query.isEmpty()) query = null;
        } else {
            path = rest;
        }
        if (path.isEmpty()) {
            // 只有 query（如 "?page=2"）：路径沿用当前
            path = (curPath == null || curPath.isEmpty()) ? "/" : curPath;
        } else if (!path.startsWith("/")) {
            // 相对路径：与当前路径的目录合并
            String base = curPath == null ? "/" : curPath;
            int slash = base.lastIndexOf('/');
            path = (slash >= 0 ? base.substring(0, slash + 1) : "/") + path;
        }
        path = removeDotSegments(path);
        if (path.isEmpty()) path = "/";
        return new String[]{scheme, host, String.valueOf(port), path, query};
    }

    /** @return {host, portStrOrNull, remainder(path[?query])}，失败 null */
    private static String[] splitAuthority(String s) {
        int end = s.length();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '/' || c == '?') {
                end = i;
                break;
            }
        }
        String authority = s.substring(0, end);
        String remainder = s.substring(end);
        // 去掉 userinfo（重定向里带账号密码一律不采信、不转发）
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        String host;
        String portStr = null;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0) return null;
            host = authority.substring(1, close);
            if (close + 1 < authority.length()) {
                if (authority.charAt(close + 1) != ':') return null;
                portStr = authority.substring(close + 2);
            }
        } else {
            int colon = authority.lastIndexOf(':');
            if (colon >= 0) {
                host = authority.substring(0, colon);
                portStr = authority.substring(colon + 1);
            } else {
                host = authority;
            }
        }
        if (host.isEmpty()) return null;
        return new String[]{host, portStr, remainder};
    }

    private static int parsePort(String portStr, String scheme) {
        if (portStr == null || portStr.isEmpty()) {
            return "https".equals(scheme) ? 443 : 80;
        }
        try {
            return Integer.parseInt(portStr);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** RFC 3986 dot-segment 规范化；.. 超出根目录时钳制在根（重定向场景）。 */
    static String removeDotSegments(String path) {
        if (path == null || path.isEmpty()) return "";
        boolean trailingSlash = path.endsWith("/") || path.endsWith("/.")
                || path.endsWith("/..");
        String[] parts = path.split("/");
        java.util.List<String> stack = new java.util.ArrayList<String>();
        for (String p : parts) {
            if (p.isEmpty() || p.equals(".")) continue;
            if (p.equals("..")) {
                if (!stack.isEmpty()) stack.remove(stack.size() - 1);
            } else {
                stack.add(p);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String p : stack) sb.append('/').append(p);
        if (trailingSlash && sb.length() > 0) sb.append('/');
        if (sb.length() == 0 && path.startsWith("/")) sb.append('/');
        return sb.toString();
    }

    /** 限长读一行（不含 CRLF）；超长抛 IOException；EOF 且无数据返回 null。 */
    static String readLineLimited(InputStream is, int maxLen) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int c;
        while ((c = is.read()) != -1) {
            if (c == '\n') {
                byte[] data = bos.toByteArray();
                int len = data.length;
                if (len > 0 && data[len - 1] == '\r') len--;
                return new String(data, 0, len, "UTF-8");
            }
            bos.write(c);
            if (bos.size() > maxLen) {
                throw new IOException("HTTP 行过长（>" + maxLen + "）");
            }
        }
        if (bos.size() == 0) return null;
        byte[] data = bos.toByteArray();
        int len = data.length;
        if (len > 0 && data[len - 1] == '\r') len--;
        return new String(data, 0, len, "UTF-8");
    }

    /**
     * chunked 传输解码流。读到终止 chunk 并吃掉 trailer 后返回 -1，
     * 底层流恰好停在下一个响应开头，可 keep-alive 复用。
     */
    static class ChunkedInputStream extends FilterInputStream {
        private long remainingInChunk = 0;
        private boolean finished = false;
        private boolean started = false;

        ChunkedInputStream(InputStream in) {
            super(in);
        }

        private boolean nextChunk() throws IOException {
            String line = readLineLimited(in, 8192);
            if (line == null) throw new IOException("chunked 响应被截断");
            line = line.trim();
            int semi = line.indexOf(';');
            if (semi >= 0) line = line.substring(0, semi).trim();
            long size;
            try {
                size = Long.parseLong(line, 16);
            } catch (NumberFormatException e) {
                throw new IOException("chunked 大小非法: " + line);
            }
            if (size < 0) throw new IOException("chunked 大小为负");
            if (size == 0) {
                // trailer 头，读到空行
                int count = 0;
                String t;
                while ((t = readLineLimited(in, 8192)) != null && !t.isEmpty()) {
                    if (++count > 64) throw new IOException("chunked trailer 过多");
                }
                finished = true;
                return false;
            }
            remainingInChunk = size;
            return true;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n == -1 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (finished) return -1;
            if (remainingInChunk == 0) {
                if (started) {
                    // 上一个 chunk 数据后的 CRLF
                    String crlf = readLineLimited(in, 8192);
                    if (crlf == null) throw new IOException("chunked 响应被截断");
                }
                started = true;
                if (!nextChunk()) return -1;
            }
            int toRead = (int) Math.min(len, remainingInChunk);
            int n = in.read(b, off, toRead);
            if (n == -1) throw new IOException("chunked 响应被截断");
            remainingInChunk -= n;
            return n;
        }

        boolean isFinished() {
            return finished;
        }
    }

    /** 定长流：只读声明的字节数，提前 EOF 抛错（截断不能当成功）。 */
    static class BoundedInputStream extends FilterInputStream {
        private long remaining;

        BoundedInputStream(InputStream in, long length) {
            super(in);
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) return -1;
            int c = in.read();
            if (c == -1) throw new IOException("响应被截断（Content-Length 未读满）");
            remaining--;
            return c;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (remaining <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, remaining));
            if (n == -1) throw new IOException("响应被截断（Content-Length 未读满）");
            remaining -= n;
            return n;
        }

        boolean isFinished() {
            return remaining <= 0;
        }
    }
}
