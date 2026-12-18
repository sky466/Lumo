package com.letvcast.player;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import jcifs.smb.NtlmPasswordAuthentication;
import jcifs.smb.SmbFile;
import jcifs.smb.SmbRandomAccessFile;

/**
 * SMB 客户端（门面）。
 *
 * <p>两套协议共存，自动择优：
 * <ul>
 *   <li>SMB2/SMB3 —— 自己实现的 {@link Smb2Client}，现代 Windows / macOS / NAS 都只开这个；</li>
 *   <li>SMB1(CIFS) —— jcifs 1.3.17，只给十几年不升级的老 NAS/XP 用。</li>
 * </ul>
 *
 * <p>v1.33 起默认先试 SMB2：macOS 13 之后系统共享已经把 SMB1 服务端彻底删掉，
 * 旧版本只带 jcifs（只会 SMB1），所以连 Mac 必然失败。
 */
public class SmbClient {

    /** 协议偏好：0 自动（先 SMB2 再 SMB1），1 只用 SMB2，2 只用 SMB1 */
    public static final int PROTO_AUTO = 0;
    public static final int PROTO_SMB2 = 1;
    public static final int PROTO_SMB1 = 2;

    /** 由 App 启动时从设置里读出来写这里，避免每次调用都传 Context（volatile：设置页在主线程改，后台线程读） */
    public static volatile int protocolPreference = PROTO_AUTO;

    static {
        try {
            jcifs.Config.setProperty("jcifs.smb.client.connTimeout", "6000");
            jcifs.Config.setProperty("jcifs.smb.client.responseTimeout", "15000");
            jcifs.Config.setProperty("jcifs.smb.client.soTimeout", "15000");
            jcifs.Config.setProperty("jcifs.netbios.retryTimeout", "1000");
            jcifs.Config.setProperty("jcifs.netbios.retryCount", "1");
            // 老 NAS 常见：中文文件名用 GBK
            jcifs.Config.setProperty("jcifs.encoding", "GBK");
        } catch (Throwable ignored) {
        }
    }

    private final String host;      // 192.168.1.100
    private final int port;         // 默认 445
    private final String share;     // 共享名
    private final String user;
    private final String pass;

    private Smb2Client smb2;        // 复用的 SMB2 会话
    private String protoInfo = "";  // 实际用的协议（诊断显示用）
    private CacheEntry heldEntry;   // 本实例持有的缓存引用
    private boolean acquiredFromCache;
    private boolean sessionProven;   // 本会话已成功完成过操作（断了值得重连重试）

    /* ---- SMB2 会话静态缓存 ----
     * 进文件夹卡顿的主因之一是每层都新建 SmbClient 反复协商+认证（Main 连接测试、
     * Browse、缩略图代理、播放代理各来一轮）。按 host+port+share+user+pass 共享
     * 同一条已认证会话，引用计数管理；close 只减计数，闲置保留下次直接用；
     * 出错 drop 时从缓存移除并关 socket，下次重连。key 是字段的 SHA-256，
     * 密码不以明文进 key、不落盘、不打日志。 */
    private static final Object CACHE_LOCK = new Object();
    private static final Map<String, CacheEntry> SESSION_CACHE = new HashMap<>();

    private static class CacheEntry {
        Smb2Client client;
        String protoInfo;
        int refs;
        boolean dead;
    }

    /** 指定端口（非 445 的 NAS / 测试环境） */
    public SmbClient(String host, int port, String share, String user, String password) {
        this.host = stripBrackets(host == null ? "" : host.trim());
        this.port = (port >= 1 && port <= 65535) ? port : 445;
        this.share = share == null ? "" : share.trim();
        this.user = user == null ? "" : user.trim();
        this.pass = password == null ? "" : password;
    }

    public SmbClient(String host, String share, String user, String password) {
        String h = host == null ? "" : host.trim();
        int p = 445;
        if (h.startsWith("[")) {
            // IPv6 字面量：[::1] 或 [::1]:1445
            int close = h.indexOf(']');
            if (close > 0) {
                String rest = h.substring(close + 1);
                if (rest.startsWith(":") && rest.length() > 1) {
                    int parsed = parsePort(rest.substring(1));
                    if (parsed > 0) p = parsed;
                }
                h = h.substring(1, close);
            }
        } else if (h.indexOf(':') == h.lastIndexOf(':') && h.indexOf(':') > 0) {
            // 支持 "192.168.1.10:1445"；多个冒号是裸 IPv6，不拆端口
            int colon = h.lastIndexOf(':');
            int parsed = parsePort(h.substring(colon + 1));
            if (parsed > 0) {
                p = parsed;
                h = h.substring(0, colon);
            }
        }
        this.host = h;
        this.port = p;
        this.share = share == null ? "" : share.trim();
        this.user = user == null ? "" : user.trim();
        this.pass = password == null ? "" : password;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public String getShare() {
        return share;
    }

    /* ============================================================
     *  SMB2 会话管理
     * ============================================================ */

    private synchronized Smb2Client smb2() throws IOException {
        if (smb2 != null) return smb2;
        validateHost();
        String key = cacheKey();
        synchronized (CACHE_LOCK) {
            CacheEntry e = SESSION_CACHE.get(key);
            if (e != null && !e.dead && e.client != null && e.client.isConnected()) {
                e.refs++;
                heldEntry = e;
                smb2 = e.client;
                protoInfo = e.protoInfo;
                acquiredFromCache = true;
                return smb2;
            }
            if (e != null) {
                SESSION_CACHE.remove(key);
                e.dead = true;
                if (e.client != null) e.client.close();
            }
        }
        // 缓存未命中：在缓存锁外建连，避免堵住其它服务器的会话获取
        Smb2Client c = connectSmb2();
        String info = protoInfo;
        synchronized (CACHE_LOCK) {
            CacheEntry e = SESSION_CACHE.get(key);
            if (e != null && !e.dead && e.client != null && e.client.isConnected()) {
                // 并发下别人先建好了：关掉自己这条，用现成的
                c.close();
                e.refs++;
                heldEntry = e;
                smb2 = e.client;
                protoInfo = e.protoInfo;
                acquiredFromCache = true;
                return smb2;
            }
            evictIdleLocked();
            CacheEntry ne = new CacheEntry();
            ne.client = c;
            ne.protoInfo = info;
            ne.refs = 1;
            SESSION_CACHE.put(key, ne);
            heldEntry = ne;
            smb2 = c;
            acquiredFromCache = false;
        sessionProven = false;
            return smb2;
        }
    }

    /** 新建一条 SMB2 会话（含 SMB3 签名被拒时降 2.1，降级后同样探测根目录） */
    private Smb2Client connectSmb2() throws IOException {
        Smb2Client c = new Smb2Client(host, port, share, user, pass, 0x0302);
        try {
            c.connect();
            // 探一下：SMB3 签名算法不对时，这里就会 ACCESS_DENIED，好过等到播放中途才暴露
            c.list("");
            protoInfo = c.dialectName();
            return c;
        } catch (Smb2Client.Smb2Exception e) {
            boolean downgrade = c.negotiatedDialect() >= 0x0300 && e.status == 0xC0000022;
            try {
                c.close();
            } catch (Throwable ignored) {
            }
            if (!downgrade) throw e;
            // 3.x 签名被拒 → 退回 2.1（HMAC-SHA256 签名，兼容性最好）
            Smb2Client d = new Smb2Client(host, port, share, user, pass, 0x0210);
            try {
                d.connect();
                d.list("");   // 降级后必须同样探测通过才用
            } catch (IOException e2) {
                try {
                    d.close();
                } catch (Throwable ignored) {
                }
                throw e2;
            }
            protoInfo = d.dialectName() + "（SMB3 签名被拒，已自动降级）";
            return d;
        } catch (IOException e) {
            boolean sigFail = c.negotiatedDialect() >= 0x0300
                    && e.getMessage() != null && e.getMessage().contains("签名校验失败");
            try {
                c.close();
            } catch (Throwable ignored) {
            }
            if (!sigFail) throw e;
            // SMB3 签名校验不过（如 macOS 签名实现差异）→ 退回 2.1 再试，
            // 2.1 同样带签名校验，不是放弃完整性保护
            Smb2Client d = new Smb2Client(host, port, share, user, pass, 0x0210);
            try {
                d.connect();
                d.list("");
            } catch (IOException e2) {
                try {
                    d.close();
                } catch (Throwable ignored) {
                }
                throw e2;
            }
            protoInfo = d.dialectName() + "（SMB3 签名校验失败，已自动降级）";
            return d;
        }
    }

    private String cacheKey() {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String material = host + "\u0000" + port + "\u0000" + share + "\u0000" + user + "\u0000";
            md.update(material.getBytes("UTF-8"));
            byte[] passBytes = pass.getBytes("UTF-8");
            md.update(passBytes);
            Arrays.fill(passBytes, (byte) 0);
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            // SHA-256 在 Android 上必然存在；真没了就退回不含密码的弱 key（只影响复用命中）
            return host + ":" + port + "/" + share + "@" + user;
        }
    }

    /** 缓存条目过多时淘汰闲置（refs==0）的，调用方须持有 CACHE_LOCK */
    private static void evictIdleLocked() {
        if (SESSION_CACHE.size() < 8) return;
        Iterator<Map.Entry<String, CacheEntry>> it = SESSION_CACHE.entrySet().iterator();
        while (it.hasNext() && SESSION_CACHE.size() >= 8) {
            CacheEntry e = it.next().getValue();
            if (e.refs <= 0) {
                it.remove();
                e.dead = true;
                if (e.client != null) e.client.close();
            }
        }
    }

    private void validateHost() throws IOException {
        if (host.isEmpty() || host.indexOf('@') >= 0 || host.indexOf('/') >= 0
                || host.indexOf('?') >= 0 || host.indexOf(' ') >= 0) {
            throw new IOException("SMB 主机地址不合法：" + host);
        }
    }

    private static String stripBrackets(String h) {
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            return h.substring(1, h.length() - 1);
        }
        return h;
    }

    private static int parsePort(String s) {
        if (s == null || s.isEmpty() || s.length() > 5) return -1;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return -1;
        }
        int v = Integer.parseInt(s);
        return (v >= 1 && v <= 65535) ? v : -1;
    }

    /** 实际生效的协议描述，连上也顺便告诉用户走的是哪一版 */
    public String info() {
        if (!protoInfo.isEmpty()) return protoInfo;
        return "SMB1";
    }

    /** 会话出错时丢弃：从缓存移除并关 socket，其它持有者下次操作会失败并各自重连 */
    private synchronized void dropSmb2() {
        CacheEntry e = heldEntry;
        heldEntry = null;
        Smb2Client c = smb2;
        smb2 = null;
        acquiredFromCache = false;
        sessionProven = false;
        if (e != null) {
            synchronized (CACHE_LOCK) {
                if (!e.dead) {
                    e.dead = true;
                    Iterator<Map.Entry<String, CacheEntry>> it = SESSION_CACHE.entrySet().iterator();
                    while (it.hasNext()) {
                        if (it.next().getValue() == e) it.remove();
                    }
                }
            }
        }
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 只减引用计数，会话留在缓存里闲置复用（进文件夹不再反复协商认证） */
    public synchronized void close() {
        CacheEntry e = heldEntry;
        heldEntry = null;
        smb2 = null;
        acquiredFromCache = false;
        sessionProven = false;
        if (e != null) {
            synchronized (CACHE_LOCK) {
                if (e.refs > 0) e.refs--;
            }
        }
    }

    /** SMB2 是否可用（不被设置禁用） */
    private boolean smb2Allowed() {
        return protocolPreference != PROTO_SMB1;
    }

    private boolean smb1Allowed() {
        return protocolPreference != PROTO_SMB2;
    }

    /* ============================================================
     *  对外 API
     * ============================================================ */

    /** 列出目录 */
    public List<FileItem> list(String path) throws Exception {
        String p = path == null ? "" : path;
        if (smb2Allowed()) {
            try {
                return withSmb2Retry(new Smb2Op<List<FileItem>>() {
                    @Override
                    public List<FileItem> run(Smb2Client c) throws Exception {
                        return c.list(p);
                    }
                });
            } catch (Exception e) {
                if (!smb1Allowed() || !shouldFallbackToSmb1(e)) throw enrich(e);
            }
        }
        return listSmb1(p);
    }

    /** 列出主机上的共享（共享名留空时用，jcifs 枚举，隐藏 $ 结尾的系统共享） */
    public List<FileItem> listShares() throws Exception {
        validateHost();
        if (!smb1Allowed()) {
            throw new Exception("已设置只用 SMB2，无法枚举共享，请手动填写共享名");
        }
        String hostPart = host;
        if (hostPart.contains(":") && !hostPart.startsWith("[")) {
            hostPart = "[" + hostPart + "]";
        }
        String url = "smb://" + hostPart + (port != 445 ? ":" + port : "") + "/";
        SmbFile dir = new SmbFile(url, getAuth());
        SmbFile[] children = dir.listFiles();
        if (children == null) {
            throw new Exception("无法列出共享，请检查地址、账号或权限");
        }
        List<FileItem> items = new ArrayList<>();
        for (SmbFile f : children) {
            String name = f.getName();
            if (name == null || name.isEmpty()) continue;
            if (name.endsWith("/")) name = name.substring(0, name.length() - 1);
            if (name.endsWith("$")) continue;
            items.add(new FileItem(name, name, true, 0, ""));
        }
        return items;
    }

    public boolean hasShare() {
        return share != null && !share.isEmpty();
    }

    /** 测试连接（能列出共享根目录即视为通过；共享名空则能列出共享即通过） */
    public void testConnection() throws Exception {
        if (!hasShare()) {
            if (listShares().isEmpty()) {
                throw new Exception("这台主机上没有可访问的共享");
            }
            return;
        }
        if (smb2Allowed()) {
            try {
                withSmb2Retry(new Smb2Op<Void>() {
                    @Override
                    public Void run(Smb2Client c) throws Exception {
                        c.list("");
                        return null;
                    }
                });
                return;
            } catch (Exception e) {
                if (!smb1Allowed() || !shouldFallbackToSmb1(e)) throw enrich(e);
            }
        }
        // SMB1 兜底：老设备可能只认它
        SmbFile dir = new SmbFile(buildSmbUrl("", true), getAuth());
        SmbFile[] children = dir.listFiles();
        if (children == null) {
            throw new Exception("无法列出目录，请检查共享名、账号或权限");
        }
    }

    /** 打开文件用于随机读取（播放代理用） */
    public SmbHandle open(final String path) throws Exception {
        String p = path == null ? "" : path;
        if (smb2Allowed()) {
            try {
                return withSmb2Retry(new Smb2Op<SmbHandle>() {
                    @Override
                    public SmbHandle run(Smb2Client c) throws Exception {
                        return c.open(p);
                    }
                });
            } catch (Exception e) {
                if (!smb1Allowed() || !shouldFallbackToSmb1(e)) throw enrich(e);
            }
        }
        SmbFile f = new SmbFile(buildSmbUrl(p, false), getAuth());
        return new Smb1Handle(new SmbRandomAccessFile(f, "r"), f.length());
    }

    /** 读取整个小文件（字幕） */
    public InputStream getInputStream(String path) throws Exception {
        final int maxBytes = 8 << 20;   // 字幕上限 8MB，防整文件入内存 OOM
        SmbHandle h = open(path);
        try {
            long size = h.size();
            if (size > maxBytes) throw new IOException("文件过大（" + size + " 字节），超过 8MB 上限");
            ByteArrayOutputStream bos = new ByteArrayOutputStream(size > 0 && size < (1 << 20) ? (int) size : 8192);
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = h.read(buf, 0, buf.length)) > 0) {
                total += n;
                if (total > maxBytes) throw new IOException("文件过大，超过 8MB 上限");
                bos.write(buf, 0, n);
            }
            return new ByteArrayInputStream(bos.toByteArray());
        } finally {
            h.close();
        }
    }

    /** 文件大小 */
    public long size(String path) throws Exception {
        final String p = path == null ? "" : path;
        if (smb2Allowed()) {
            try {
                return withSmb2Retry(new Smb2Op<Long>() {
                    @Override
                    public Long run(Smb2Client c) throws Exception {
                        return c.size(p);
                    }
                });
            } catch (Exception e) {
                if (!smb1Allowed() || !shouldFallbackToSmb1(e)) throw enrich(e);
            }
        }
        return new SmbFile(buildSmbUrl(p, false), getAuth()).length();
    }

    /** 生成 smb:// URL（百分号编码，供内部解析 / 日志显示） */
    public String getFileUrl(String path) throws Exception {
        return buildSmbUrl(path == null ? "" : path, false);
    }

    /* ============================================================
     *  SMB1（jcifs）实现
     * ============================================================ */

    private List<FileItem> listSmb1(String path) throws Exception {
        List<FileItem> items = new ArrayList<>();
        SmbFile dir = new SmbFile(buildSmbUrl(path, true), getAuth());
        SmbFile[] children = dir.listFiles();
        if (children == null) {
            throw new Exception("SMB1 无法列出目录，请检查共享名、账号或权限");
        }
        for (SmbFile f : children) {
            String name = f.getName();
            if (name == null || name.isEmpty()) continue;
            boolean isDir = f.isDirectory();
            long size = isDir ? 0 : f.length();
            long lastMod = f.lastModified();
            String modified = lastMod > 0
                    ? new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                    .format(new java.util.Date(lastMod))
                    : "";
            String cleanName = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
            if (cleanName.isEmpty() || ".".equals(cleanName) || "..".equals(cleanName)
                    || cleanName.indexOf('/') >= 0 || cleanName.indexOf('\\') >= 0) continue;
            String childPath = (path == null || path.isEmpty() || "/".equals(path))
                    ? "/" + cleanName
                    : (path.endsWith("/") ? path + cleanName : path + "/" + cleanName);
            items.add(new FileItem(cleanName, childPath, isDir, size, modified));
        }
        return items;
    }

    private NtlmPasswordAuthentication getAuth() {
        if (user == null || user.isEmpty()) {
            return NtlmPasswordAuthentication.ANONYMOUS;
        }
        // 与 SMB2 一致的账号解析：DOMAIN\\user 与 user@domain
        String domain = null;
        String u = user;
        int bs = u.indexOf('\\');
        if (bs >= 0) {
            domain = u.substring(0, bs);
            u = u.substring(bs + 1);
        } else {
            int at = u.indexOf('@');
            if (at > 0) {
                domain = u.substring(at + 1);
                u = u.substring(0, at);
            }
        }
        return new NtlmPasswordAuthentication(domain, u, pass);
    }

    private String buildSmbUrl(String path, boolean directory) throws Exception {
        validateHost();
        if (share.isEmpty() || share.indexOf('/') >= 0 || share.indexOf('\\') >= 0
                || "..".equals(share)) {
            throw new IOException("SMB 共享名不合法：" + share);
        }
        String hostPart = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        String base = "smb://" + hostPart + (port != 445 ? ":" + port : "") + "/" + encodeSegment(share);
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return base + "/";
        }
        StringBuilder sb = new StringBuilder(base);
        for (String seg : path.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg) || seg.indexOf('\\') >= 0) {
                throw new IOException("路径不合法：" + path);
            }
            sb.append('/').append(encodeSegment(seg));
        }
        if (directory) sb.append('/');
        return sb.toString();
    }

    private static String encodeSegment(String seg) throws Exception {
        return java.net.URLEncoder.encode(seg, "UTF-8").replace("+", "%20");
    }

    /* ============================================================
     *  内部工具
     * ============================================================ */

    private interface Smb2Op<T> {
        T run(Smb2Client c) throws Exception;
    }

    /** SMB2 操作：连接断了（NAS 休眠/空闲超时）就重连重试一次 */
    private <T> T withSmb2Retry(Smb2Op<T> op) throws Exception {
        Smb2Client c = smb2();
        // 缓存复用的会话可能是闲置期间被 NAS 掐掉的：第一次失败要给重连机会；
        // 刚新建的会话失败则不重试，避免把「连不上」的等待翻倍
        boolean hadSession;
        synchronized (this) {
            hadSession = acquiredFromCache || sessionProven;
        }
        try {
            T result = op.run(c);
            synchronized (this) {
                sessionProven = true;
            }
            return result;
        } catch (Smb2Client.Smb2Exception e) {
            // 会话/树连接失效类状态：死会话不许留缓存，重连重试一次
            if (hadSession && (e.status == 0xC0000203   // USER_SESSION_DELETED
                    || e.status == 0xC000035C           // NETWORK_SESSION_EXPIRED
                    || e.status == 0xC00000C9)) {       // NETWORK_NAME_DELETED
                dropSmb2();
                T result = op.run(smb2());
                synchronized (this) {
                    sessionProven = true;
                }
                return result;
            }
            throw e;   // 其余协议级错误（认证/权限/路径）不重试
        } catch (IOException io) {
            if (!hadSession) throw io;
            dropSmb2();
            try {
                T result = op.run(smb2());
                synchronized (this) {
                    sessionProven = true;
                }
                return result;
            } catch (Exception again) {
                dropSmb2();
                throw again;
            }
        }
    }

    /** 只有「对方不认 SMB2」才值得退回 SMB1；认证失败退回也没用 */
    private static boolean shouldFallbackToSmb1(Exception e) {
        // 只在服务器明确表示不支持 SMB2 方言/操作时才降级 SMB1。
        // 超时、断连、解析异常一律不降级：否则攻击者干扰 SMB2 连接就能
        // 诱使客户端改用 SMB1 重新提交凭据（协议降级攻击）。
        if (e instanceof Smb2Client.Smb2Exception) {
            int st = ((Smb2Client.Smb2Exception) e).status;
            return st == 0xC00000BB          // NOT_SUPPORTED（含协商返回 0x02FF SMB1-only）
                    || st == 0xC0000002      // NOT_IMPLEMENTED
                    || st == 0xC00000C2;     // INVALID_SMB
        }
        return false;
    }

    /** 把底层异常翻译成人话 + 给出下一步怎么做 */
    private Exception enrich(Exception e) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (e instanceof java.net.ConnectException) {
            return new Exception("连不上 " + host + ":" + port
                    + " —— 请确认机器已开机、和电视在同一局域网、且开了文件共享（macOS："
                    + "系统设置 → 通用 → 共享 → 文件共享 打开）", e);
        }
        if (e instanceof java.net.SocketTimeoutException) {
            return new Exception(host + " 响应超时 —— 网络太慢或防火墙拦了 445 端口", e);
        }
        if (e instanceof java.net.UnknownHostException) {
            return new Exception("找不到主机 " + host + " —— 建议直接填 IP 地址，不要用机器名", e);
        }
        // jcifs 的英文原文对用户没意义，翻成能直接照做的中文
        String low = msg.toLowerCase(java.util.Locale.ROOT);
        if (low.contains("invalid operation for") || low.contains("smbservice")) {
            return new Exception("SMB1 无法访问该共享 —— 服务器很可能已经关闭 SMB1"
                    + "（macOS 13+/Win10+ 默认如此），请把「设置 → SMB 协议」改回「自动」", e);
        }
        if (low.contains("logon failure") || low.contains("account is not authorized")
                || low.contains("0xc000006d") || low.contains("0xc000006a")) {
            return new Exception("用户名或密码不对（SMB1）", e);
        }
        if (low.contains("access is denied") || low.contains("0xc0000022")) {
            return new Exception("拒绝访问 —— 账号没有该共享的权限", e);
        }
        if (low.contains("the network name cannot be found") || low.contains("0xc00000cc")) {
            return new Exception("共享名不存在：" + share, e);
        }
        return new Exception(msg, e);
    }

    /** 解析 smb:// URL → 供播放代理使用。非法（端口越界/穿越段/host 含 @ 等）返回 null */
    public static String[] parseUrl(String smbUrl) {
        // smb://host[:port]/share/a/b%20c.mkv → {host, port, share, path}
        // IPv6：smb://[::1]:445/share/file
        if (smbUrl == null) return null;
        String s = smbUrl;
        if (s.startsWith("smb://")) s = s.substring(6);
        int slash = s.indexOf('/');
        if (slash < 0) return null;
        String hostPart = s.substring(0, slash);
        String rest = s.substring(slash + 1);
        String port = "445";
        if (hostPart.startsWith("[")) {
            int close = hostPart.indexOf(']');
            if (close <= 0) return null;
            String tail = hostPart.substring(close + 1);
            if (!tail.isEmpty()) {
                if (!tail.startsWith(":")) return null;
                int parsed = parsePort(tail.substring(1));
                if (parsed < 0) return null;
                port = String.valueOf(parsed);
            }
            hostPart = hostPart.substring(1, close);
        } else {
            int colon = hostPart.lastIndexOf(':');
            if (colon > 0 && hostPart.indexOf(':') == colon) {
                int parsed = parsePort(hostPart.substring(colon + 1));
                if (parsed < 0) return null;
                port = String.valueOf(parsed);
                hostPart = hostPart.substring(0, colon);
            }
        }
        if (hostPart.isEmpty() || hostPart.indexOf('@') >= 0 || hostPart.indexOf('?') >= 0
                || hostPart.indexOf(' ') >= 0) {
            return null;
        }
        String[] parts = rest.split("/");
        if (parts.length == 0) return null;
        String shareName = decode(parts[0]);
        if (shareName.isEmpty() || "..".equals(shareName)
                || shareName.indexOf('/') >= 0 || shareName.indexOf('\\') >= 0) {
            return null;
        }
        StringBuilder path = new StringBuilder();
        for (int i = 1; i < parts.length; i++) {
            if (parts[i].isEmpty()) continue;
            String seg = decode(parts[i]);
            if ("..".equals(seg) || seg.indexOf('/') >= 0 || seg.indexOf('\\') >= 0) {
                return null;
            }
            path.append('/').append(seg);
        }
        return new String[]{hostPart, port, shareName, path.toString()};
    }

    /** 百分号解码（UTF-8）；不用 URLDecoder，字面 + 不能变空格 */
    private static String decode(String s) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bos.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            if (c < 0x80) {
                bos.write(c);
            } else {
                try {
                    byte[] b = String.valueOf(c).getBytes("UTF-8");
                    bos.write(b, 0, b.length);
                } catch (Exception ignored) {
                    bos.write('?');
                }
            }
        }
        try {
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }
}
