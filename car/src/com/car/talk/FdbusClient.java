package com.car.talk;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Process;
import android.os.SystemClock;

import com.car.talk.link.Log;
import com.car.talk.link.Mind;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 纯 Java 只读 FDBus 客户端与采集器（零 JNI / .so）。
 *
 * 做两件事（全部严格只读，绝不发送任何写/控车指令）：
 *  1. 连接车机 FDBus name_server（优先本地抽象 Unix 套接字 @/data/misc/fdbus/fdb-ns，
 *     再试常见 TCP 端口 60001/60000），发 REQ_QUERY_SERVICE(3) 枚举车机与 QNX 上全部注册服务；
 *  2. 若发现 fdbus_mcu_ipc，只读连接并订阅事件 0x0100（MCU 原始 CAN 帧），
 *     实时解码 ABS3 车速（0x265）与发动机转速（0x111），并按 CAN ID 去重统计帧频供车型适配诊断。
 */
final class FdbusClient {
    private static final String TAG = "FdbusClient";
    private static final int CONNECT_TIMEOUT_MS = 600;
    private static final int QUERY_TIMEOUT_MS = 1400;
    private static final int STREAM_TIMEOUT_MS = 5000;
    private static final int MAX_CAN_IDS = 128;

    interface Listener {
        void onFdbusUpdated();
    }

    private static volatile FdbusClient I;
    private static volatile Listener listener;

    private static volatile float speedKph = -1f;
    private static volatile long speedAt;
    private static volatile int rpm = -1;
    private static volatile long rpmAt;
    private static volatile long lastFrameAt;
    private static volatile boolean online;
    private static volatile long totalFrames;
    private static volatile long decodeFails;

    static void setListener(Listener l) { listener = l; }

    static synchronized FdbusClient get(Context c) {
        if (I == null) I = new FdbusClient(c.getApplicationContext());
        return I;
    }

    static float speedKph() { return speedWithin(4000) ? speedKph : -1f; }
    static boolean speedWithin(long ms) { return speedKph >= 0 && CarLog.recent(speedAt, SystemClock.elapsedRealtime(), ms); }
    static int rpm() { return rpmWithin(4000) ? rpm : -1; }
    static boolean rpmWithin(long ms) { return rpm >= 0 && CarLog.recent(rpmAt, SystemClock.elapsedRealtime(), ms); }
    static boolean online() { return online && CarLog.recent(lastFrameAt, SystemClock.elapsedRealtime(), 5000); }

    private final Context app;
    private final AtomicInteger seq = new AtomicInteger(1);
    private final Object stateLock = new Object();
    private volatile boolean running;
    private Thread worker;
    private volatile Closeable activeConn;

    private volatile boolean probed;
    private volatile String nsEndpoint = "";
    private volatile String nsWire = "";
    private volatile String lastError = "";
    private volatile String mcuEndpoint = "";
    private volatile List<FdbusProto.ServiceInfo> services = Collections.emptyList();
    private final ConcurrentHashMap<Long, CanStat> canStats = new ConcurrentHashMap<Long, CanStat>();

    private static final class CanStat {
        final int ch, id, dlc;
        long count, changes;
        int lastHash;
        CanStat(int ch, int id, int dlc) { this.ch = ch; this.id = id; this.dlc = dlc; }
    }

    private FdbusClient(Context c) {
        app = c;
    }

    /** 启动后台只读探测与 MCU CAN 订阅（重复调用安全） */
    synchronized void start() {
        if (running) return;
        running = true;
        worker = new Thread(new Runnable() {
            @Override public void run() { runLoop(); }
        }, "fdbus-ro");
        worker.setDaemon(true);
        worker.start();
    }

    synchronized void stop() {
        running = false;
        online = false;
        closeQuiet(activeConn);
        activeConn = null;
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
    }

    /** 诊断报告（若尚未探测，先做一次限时只读 name_server 查询） */
    static String report(Context c) {
        FdbusClient fc = get(c);
        if (!fc.probed) fc.probeNameServer();
        return fc.formatReport();
    }

    /** 给车机指纹 JSON 用的简要状态 */
    static String brief(Context c) {
        FdbusClient fc = get(c);
        if (!fc.probed) return "未探测";
        if (fc.nsEndpoint.isEmpty()) return "未连通（" + (fc.lastError.isEmpty() ? "无应答" : fc.lastError) + "）";
        return fc.nsEndpoint + " " + fc.nsWire + "，服务 " + fc.services.size() + " 个"
                + (online ? "，MCU 在线，帧 " + totalFrames : fc.mcuEndpoint.isEmpty() ? "" : "，MCU 未连");
    }

    // ---------------------------------------------------------------- 后台主循环

    private void runLoop() {
        int backoff = 3000;
        while (running) {
            try {
                if (services.isEmpty()) probeNameServer();
                List<String> targets = findMcuUrls();
                if (targets.isEmpty()) {
                    // 未发现 fdbus_mcu_ipc：保留已采到的服务列表，稍后再试一次即可，不空转
                    sleepQuiet(60000);
                    continue;
                }
                Exception last = null;
                for (String target : targets) {
                    if (!running) break;
                    mcuEndpoint = target;
                    try {
                        subscribeMcu(target);
                        last = null;
                        backoff = 3000;
                        break;
                    } catch (Exception e) {
                        last = e;
                        online = false;
                        closeQuiet(activeConn);
                        activeConn = null;
                    }
                }
                if (last != null) throw last;
            } catch (Exception e) {
                lastError = safeMsg(e);
                Log.w(TAG, "FDBus 监听中断: " + lastError);
            } finally {
                online = false;
                closeQuiet(activeConn);
                activeConn = null;
            }
            if (!running) break;
            sleepQuiet(backoff);
            backoff = Math.min(30000, backoff * 2);
        }
    }

    /** 依次探测本地与车内网常见 name_server 地址，取回全部 FDBus 服务表 */
    synchronized void probeNameServer() {
        probed = true;
        List<String> targets = new ArrayList<String>();
        targets.add("ipc://@/data/misc/fdbus/fdb-ns");
        targets.add("ipc:///data/misc/fdbus/fdb-ns");
        targets.add("ipc://@/tmp/fdb-ns");
        targets.add("ipc:///tmp/fdb-ns");
        targets.add("tcp://127.0.0.1:60001");
        targets.add("tcp://127.0.0.1:60000");
        String host = ChannelConfig.host();
        if (ChannelConfig.hasCarLan() || "127.0.0.1".equals(host)) {
            if (CarFile.inside(host)) {
                targets.add("tcp://" + host + ":60001");
                targets.add("tcp://" + host + ":60000");
            }
            if (!"193.18.1.200".equals(host)) {
                targets.add("tcp://193.18.1.200:60001");
                targets.add("tcp://193.18.1.200:60000");
            }
            targets.add("tcp://192.168.118.2:60001");
        }

        StringBuilder errs = new StringBuilder();
        long totalDeadline = SystemClock.elapsedRealtime() + 4500L;
        for (String url : targets) {
            if (SystemClock.elapsedRealtime() >= totalDeadline) break;
            for (int v = 0; v < 2; v++) {
                if (SystemClock.elapsedRealtime() >= totalDeadline) break;
                boolean v5 = v == 1;
                Conn conn = null;
                try {
                    conn = open(url, CONNECT_TIMEOUT_MS, QUERY_TIMEOUT_MS);
                    conn.out.write(FdbusProto.encodeSessionInfo(seq.getAndIncrement(), "cartalk_ro", Process.myPid(), v5));
                    conn.out.write(FdbusProto.encodeQueryServices(seq.getAndIncrement(), v5));
                    conn.out.flush();
                    long deadline = SystemClock.elapsedRealtime() + QUERY_TIMEOUT_MS;
                    while (SystemClock.elapsedRealtime() < deadline) {
                        byte[][] body = new byte[1][];
                        FdbusProto.Header h = FdbusProto.readFrame(conn.in, body);
                        if (h == null) break;
                        if (h.type == FdbusProto.MT_REPLY && h.code == FdbusProto.REQ_QUERY_SERVICE) {
                            List<FdbusProto.ServiceInfo> list = FdbusProto.parseServiceTable(body[0], h.v5);
                            synchronized (stateLock) {
                                services = list;
                                nsEndpoint = url;
                                nsWire = h.v5 ? "v5" : "v4";
                                lastError = "";
                            }
                            Log.i(TAG, "FDBus name_server 已连通 " + url + " (" + nsWire + ")，发现服务 " + list.size() + " 个");
                            return;
                        }
                    }
                } catch (Throwable e) {
                    if (v == 0 && errs.length() < 240) {
                        if (errs.length() > 0) errs.append("；");
                        errs.append(url).append(": ").append(safeMsg(e));
                    }
                    // 连接根本拒绝/不存在时不必再试 v5
                    if (v == 0 && isConnectFailure(e)) break;
                } finally {
                    closeQuiet(conn);
                }
            }
        }
        synchronized (stateLock) {
            lastError = errs.length() > 0 ? errs.toString() : "未发现可用的 name_server";
        }
        Log.i(TAG, "FDBus name_server 未连通: " + lastError);
    }

    private List<String> findMcuUrls() {
        List<FdbusProto.ServiceInfo> snap = services;
        FdbusProto.ServiceInfo mcu = null;
        for (FdbusProto.ServiceInfo s : snap) {
            if ("fdbus_mcu_ipc".equals(s.serviceName)) { mcu = s; break; }
        }
        if (mcu == null) {
            for (FdbusProto.ServiceInfo s : snap) {
                String n = s.serviceName.toLowerCase(Locale.US);
                if (n.contains("mcu_ipc") || n.contains("fdbus_mcu")) { mcu = s; break; }
            }
        }
        return pickServiceUrls(mcu);
    }

    /**
     * 按本机/远程节点挑出可连地址顺序：
     *  - 本机服务（local=true）：优先抽象域套接字 ipc://@/，其次文件系统 ipc:///，最后内网 tcp://；
     *  - 远程节点（local=false，例如 QNX 侧 193.18.2.100）：忽略对方本机 ipc:///tmp/...，只走内网 tcp://。
     */
    static List<String> pickServiceUrls(FdbusProto.ServiceInfo svc) {
        List<String> out = new ArrayList<String>();
        if (svc == null || svc.urls.isEmpty()) return out;
        if (svc.local) {
            for (String u : svc.urls) if (u.startsWith("ipc://@")) out.add(u);
            for (String u : svc.urls) if (u.startsWith("ipc://") && !u.startsWith("ipc://@")) out.add(u);
        }
        for (String u : svc.urls) {
            if (u.startsWith("tcp://") && isSafeTcpUrl(u)) out.add(u);
        }
        return out;
    }

    private void subscribeMcu(String url) throws IOException {
        boolean v5 = "v5".equals(nsWire);
        Conn conn = open(url, 1000, STREAM_TIMEOUT_MS);
        activeConn = conn;
        conn.out.write(FdbusProto.encodeSessionInfo(seq.getAndIncrement(), "cartalk_ro", Process.myPid(), v5));
        conn.out.write(FdbusProto.encodeSubscribe(seq.getAndIncrement(), FdbusProto.MCU_CAN_EVENT, null, v5));
        conn.out.flush();
        online = true;
        Log.i(TAG, "已只读订阅 FDBus MCU CAN: " + url + " (event=0x0100)");

        long lastNotify = 0;
        byte[][] body = new byte[1][];
        while (running) {
            FdbusProto.Header h;
            try {
                h = FdbusProto.readFrame(conn.in, body);
            } catch (java.net.SocketTimeoutException e) {
                continue;
            }
            if (h == null) break;
            if (h.type != FdbusProto.MT_BROADCAST || h.code != FdbusProto.MCU_CAN_EVENT) continue;
            totalFrames++;
            FdbusProto.CanFrame cf = FdbusProto.parseMcuCanFrame(body[0]);
            if (cf == null) { decodeFails++; continue; }
            long now = SystemClock.elapsedRealtime();
            lastFrameAt = now;
            recordCanStat(cf);

            boolean changed = false;
            float spd = FdbusProto.decodeSpeedKph(cf);
            if (spd >= 0f) {
                if (speedKph < 0f || Math.abs(spd - speedKph) >= 0.25f) changed = true;
                speedKph = spd;
                speedAt = now;
            }
            int r = FdbusProto.decodeRpm(cf);
            if (r >= 0) {
                rpm = r;
                rpmAt = now;
            }
            if (changed || now - lastNotify >= 250) {
                lastNotify = now;
                Listener l = listener;
                if (l != null) l.onFdbusUpdated();
            }
        }
    }

    private void recordCanStat(FdbusProto.CanFrame cf) {
        long key = (((long) cf.channel) << 24) | (cf.id & 0xFFFFFFL);
        CanStat st = canStats.get(key);
        if (st == null) {
            if (canStats.size() >= MAX_CAN_IDS) return;
            CanStat n = new CanStat(cf.channel, cf.id, cf.data.length);
            CanStat prev = canStats.putIfAbsent(key, n);
            st = prev == null ? n : prev;
        }
        int hash = 1;
        for (int i = 0; i < cf.data.length; i++) hash = hash * 31 + (cf.data[i] & 0xff);
        synchronized (st) {
            if (st.count > 0 && hash != st.lastHash) st.changes++;
            st.lastHash = hash;
            st.count++;
        }
    }

    private String formatReport() {
        StringBuilder s = new StringBuilder();
        if (nsEndpoint.isEmpty()) {
            s.append("name_server：未连通（").append(lastError.isEmpty() ? "未探测" : lastError).append("）\n");
            return Mind.noId(s.toString());
        }
        s.append("name_server：").append(nsEndpoint).append("（协议 ").append(nsWire).append("），注册服务 ")
                .append(services.size()).append(" 个\n");
        int shown = 0;
        for (FdbusProto.ServiceInfo svc : services) {
            if (++shown > 120) {
                s.append("  …其余 ").append(services.size() - 120).append(" 个略\n");
                break;
            }
            s.append("  ").append(svc.serviceName.isEmpty() ? "(unnamed)" : svc.serviceName)
                    .append(" @").append(svc.hostName).append(svc.local ? "(local)" : "(remote)");
            if (!svc.hostIp.isEmpty()) s.append(' ').append(svc.hostIp);
            if (!svc.urls.isEmpty()) s.append(" -> ").append(svc.urls);
            s.append('\n');
        }
        List<String> mcuUrls = findMcuUrls();
        String mcuShow = !mcuEndpoint.isEmpty() ? mcuEndpoint
                : !mcuUrls.isEmpty() ? "未开启后台订阅（候选 " + mcuUrls.get(0) + "）"
                : "未发现 fdbus_mcu_ipc";
        s.append("MCU CAN 订阅：").append(mcuShow)
                .append(online ? "（在线）" : "（离线）")
                .append("，累计帧 ").append(totalFrames)
                .append("，解析失败 ").append(decodeFails);
        if (speedWithin(10000)) s.append("，车速 ").append(String.format(Locale.US, "%.1f km/h", speedKph));
        if (rpmWithin(10000)) s.append("，转速 ").append(rpm).append(" rpm");
        s.append('\n');
        if (!canStats.isEmpty()) {
            List<CanStat> list = new ArrayList<CanStat>(canStats.values());
            Collections.sort(list, new Comparator<CanStat>() {
                @Override public int compare(CanStat a, CanStat b) { return Long.compare(b.count, a.count); }
            });
            s.append("捕获到的 CAN ID 统计（仅 ID 与变动次数，不含原始隐私载荷），共 ").append(list.size()).append(" 种：\n");
            int lim = Math.min(48, list.size());
            for (int i = 0; i < lim; i++) {
                CanStat c = list.get(i);
                s.append(String.format(Locale.US, "  ch%d 0x%03X dlc=%d count=%d changes=%d\n",
                        c.ch, c.id, c.dlc, c.count, c.changes));
            }
        }
        return Mind.noId(s.toString());
    }

    // ---------------------------------------------------------------- Socket 传输封装

    private static final class Conn implements Closeable {
        final Closeable raw;
        final InputStream in;
        final OutputStream out;
        Conn(Closeable raw, InputStream in, OutputStream out) { this.raw = raw; this.in = in; this.out = out; }
        @Override public void close() { closeQuiet(raw); }
    }

    private static Conn open(String url, int connectMs, int readMs) throws IOException {
        if (url.startsWith("ipc://")) {
            String path = url.substring(6);
            LocalSocketAddress.Namespace ns = path.startsWith("@")
                    ? LocalSocketAddress.Namespace.ABSTRACT
                    : LocalSocketAddress.Namespace.FILESYSTEM;
            if (path.startsWith("@")) path = path.substring(1);
            LocalSocket ls = new LocalSocket();
            try {
                ls.connect(new LocalSocketAddress(path, ns));
                ls.setSoTimeout(readMs);
                return new Conn(ls, ls.getInputStream(), ls.getOutputStream());
            } catch (IOException e) {
                closeQuiet(ls);
                throw e;
            }
        }
        if (url.startsWith("tcp://")) {
            String hp = url.substring(6);
            int idx = hp.lastIndexOf(':');
            if (idx <= 0) throw new IOException("地址格式错误: " + url);
            String host = hp.substring(0, idx);
            int port = Integer.parseInt(hp.substring(idx + 1));
            if (!"127.0.0.1".equals(host) && !CarFile.inside(host)) throw new IOException("非车内地址拒绝连接: " + host);
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(host, port), connectMs);
                s.setTcpNoDelay(true);
                s.setSoTimeout(readMs);
                return new Conn(s, s.getInputStream(), s.getOutputStream());
            } catch (IOException e) {
                closeQuiet(s);
                throw e;
            }
        }
        throw new IOException("不支持的协议: " + url);
    }

    private static boolean isSafeTcpUrl(String url) {
        String hp = url.substring(6);
        int idx = hp.lastIndexOf(':');
        if (idx <= 0) return false;
        String host = hp.substring(0, idx);
        return "127.0.0.1".equals(host) || CarFile.inside(host);
    }

    private static boolean isConnectFailure(Throwable e) {
        String m = String.valueOf(e.getMessage()).toLowerCase(Locale.US);
        // 仅在底层连接本身失败时跳过 v5 重试；读超时（Read timed out）说明已连上但对方可能只认 v5 帧头，应继续试 v5
        return m.contains("refused") || m.contains("no such file") || m.contains("permission")
                || m.contains("denied") || m.contains("unreachable") || m.contains("failed to connect");
    }

    private static String safeMsg(Throwable e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    private static void closeQuiet(Closeable c) {
        if (c != null) try { c.close(); } catch (Throwable ignore) { }
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
