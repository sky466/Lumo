package com.letvcast.player;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 局域网扫描：找同网段里开着 445（SMB）/ 139（NetBIOS）的机器。
 *
 * <p>老电视上打字太痛苦，很多人不是不会填，是根本不知道 IP 和共享名。
 * 这里只做「谁在 445 上应答」这一件事，1 秒内扫完 /24，点到哪个就把地址填进去。
 *
 * <p>只扫 RFC1918 私网网段（10/8、172.16/12、192.168/16）：电视若有公网/VPN
 * 地址，不去扫公网 /24。单飞：重复调用不叠加线程，后来的回调跟同一轮结果；
 * cancel() 可取消，取消后回调已找到的部分结果。
 */
public class LanScan {

    public interface Callback {
        void onDone(List<String> hosts);
    }

    private static final int THREADS = 64;
    private static final int CONNECT_TIMEOUT_MS = 350;

    private static final AtomicBoolean SCANNING = new AtomicBoolean(false);
    private static volatile boolean cancelled = false;
    private static final List<Callback> PENDING =
            Collections.synchronizedList(new ArrayList<Callback>());

    public static void scan(final Callback cb) {
        if (cb == null) return;
        synchronized (PENDING) {
            PENDING.add(cb);
            if (SCANNING.get()) return;   // 已在扫：等同一轮结果，不再起线程
            SCANNING.set(true);
            cancelled = false;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final List<String> found = Collections.synchronizedList(new ArrayList<String>());
                try {
                    final List<String> targets = candidates();
                    if (targets.isEmpty()) {
                        LogBus.mark("SCAN", "no private ipv4 interface");
                    } else {
                        LogBus.mark("SCAN", "scanning " + targets.size() + " hosts");
                    }
                    final AtomicInteger idx = new AtomicInteger(0);
                    int workers = Math.min(THREADS, Math.max(1, targets.size()));
                    final CountDownLatch done = new CountDownLatch(workers);
                    for (int i = 0; i < workers; i++) {
                        Thread w = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    while (!cancelled) {
                                        int i = idx.getAndIncrement();
                                        if (i >= targets.size()) break;
                                        String ip = targets.get(i);
                                        if (probe(ip, 445) || (!cancelled && probe(ip, 139))) {
                                            found.add(ip);
                                        }
                                    }
                                } finally {
                                    done.countDown();
                                }
                            }
                        }, "lan-scan");
                        w.setDaemon(true);
                        w.start();
                    }
                    done.await();
                } catch (Throwable t) {
                    LogBus.mark("SCAN", "scan failed: " + t);
                }
                List<String> out = new ArrayList<String>(found);
                Collections.sort(out, new java.util.Comparator<String>() {
                    @Override
                    public int compare(String a, String b) {
                        return lastOctet(a) - lastOctet(b);
                    }
                });
                LogBus.mark("SCAN", "found " + out.size() + " host(s)"
                        + (cancelled ? " (cancelled)" : ""));
                List<Callback> callbacks;
                synchronized (PENDING) {
                    callbacks = new ArrayList<Callback>(PENDING);
                    PENDING.clear();
                    SCANNING.set(false);
                }
                for (Callback c : callbacks) {
                    try {
                        c.onDone(out);
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "lan-scan-main");
        t.setDaemon(true);
        t.start();
    }

    /** 取消正在进行的扫描；已找到的结果仍会通过回调送达。 */
    public static void cancel() {
        cancelled = true;
    }

    public static boolean isScanning() {
        return SCANNING.get();
    }

    private static int lastOctet(String ip) {
        int i = ip.lastIndexOf('.');
        try {
            return i > 0 ? Integer.parseInt(ip.substring(i + 1)) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private static boolean probe(String ip, int port) {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new java.net.InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (s != null) {
                try {
                    s.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** RFC1918 私网地址判定 */
    private static boolean isRfc1918(int[] o) {
        if (o == null) return false;
        if (o[0] == 10) return true;
        if (o[0] == 172 && o[1] >= 16 && o[1] <= 31) return true;
        if (o[0] == 192 && o[1] == 168) return true;
        return false;
    }

    /** 本机私网 IPv4 所在 /24 段里的地址（去掉自己的和 .0/.255） */
    private static List<String> candidates() {
        List<String> list = new ArrayList<String>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface nif = ifs.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    InetAddress addr = ia.getAddress();
                    if (!(addr instanceof Inet4Address)) continue;
                    String ip = addr.getHostAddress();
                    int[] octets = NetUtil.parseIpv4(ip);
                    if (!isRfc1918(octets)) continue;   // 公网/VPN 公网段不扫
                    int cut = ip.lastIndexOf('.');
                    if (cut <= 0) continue;
                    String prefix = ip.substring(0, cut);
                    String self = ip.substring(cut + 1);
                    for (int i = 1; i <= 254; i++) {
                        if (String.valueOf(i).equals(self)) continue;
                        String x = prefix + "." + i;
                        if (!list.contains(x)) list.add(x);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return list;
    }
}
