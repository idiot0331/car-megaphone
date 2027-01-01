package com.car.talk;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 一条 WebSocket 连接，只做客户端这一头，只发二进制。软件里不带第三方库，就自己写一份。
 * 有一条线程一直在收：对面每隔几秒来问一次还在不在，没人答应它就断开，而我们说话的时候是不看有没有回音的。
 */
final class Ws implements Closeable {
    private static final String MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int TEXT = 1, BIN = 2, CLOSE = 8, PING = 9, PONG = 10;
    /** 一条消息最大多少。一秒声音不到 0.1 MB */
    private static final int MOST = 8 << 20;
    private static final SecureRandom DICE = new SecureRandom();

    /** 连上了，但是对面不肯改说 WebSocket，回了一页普通的 */
    static final class Refused extends IOException {
        final int code;
        Refused(int code, String body) { super(body); this.code = code; }
    }

    private final Socket s;
    private final DataInputStream in;
    private final OutputStream out;
    private final LinkedBlockingQueue<byte[]> got = new LinkedBlockingQueue<byte[]>();
    /** 收的那条线程不收了：排在最后一条消息后面 */
    private static final byte[] END = new byte[0];
    private volatile IOException why;

    private Ws(Socket s) throws IOException {
        this.s = s;
        in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 16384));
        out = s.getOutputStream();
    }

    /**
     * @param head 请求头里另外要带的几行，中间用 \r\n 隔开
     * @param ms 连接、等回答，每一步最多等多久
     */
    static Ws open(String url, String head, int ms) throws IOException {
        URI u = URI.create(url);
        boolean safe = "wss".equals(u.getScheme());
        String host = u.getHost();
        int port = u.getPort() > 0 ? u.getPort() : safe ? 443 : 80;
        Socket raw = new Socket(), s = raw;
        try {
            raw.connect(new InetSocketAddress(host, port), ms);
            raw.setSoTimeout(ms);
            raw.setTcpNoDelay(true);
            if (safe) {
                SSLSocket t = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(raw, host, port, true);
                s = t;
                SSLParameters p = t.getSSLParameters();
                p.setEndpointIdentificationAlgorithm("HTTPS");          // 裸的加密连接只看证书真不真，不看是不是这个网站的
                t.setSSLParameters(p);
                t.startHandshake();
            }
            Ws w = new Ws(s);
            w.shake(u, host + (u.getPort() > 0 ? ":" + port : ""), head);
            s.setSoTimeout(0);
            return w;
        } catch (IOException | RuntimeException e) {
            shut(s);
            throw e instanceof IOException ? (IOException) e : new IOException(e);
        }
    }

    private void shake(URI u, String host, String head) throws IOException {
        byte[] k = new byte[16];
        DICE.nextBytes(k);
        String key = Base64.getEncoder().encodeToString(k);
        out.write(("GET " + u.getRawPath() + " HTTP/1.1\r\nHost: " + host + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + key
                + "\r\nSec-WebSocket-Version: 13\r\n" + head + "\r\n\r\n").getBytes("UTF-8"));
        out.flush();
        String first = line(), accept = "";
        int len = 0;
        for (String l; (l = line()).length() > 0; ) {
            int c = l.indexOf(':');
            if (c < 0) continue;
            String n = l.substring(0, c).trim().toLowerCase(java.util.Locale.US), v = l.substring(c + 1).trim();
            if (n.equals("sec-websocket-accept")) accept = v;
            if (n.equals("content-length") && v.matches("\\d{1,6}")) len = Integer.parseInt(v);
        }
        String[] a = first.split(" ");
        int code = a.length > 1 && a[1].matches("\\d{3}") ? Integer.parseInt(a[1]) : 0;
        if (code != 101) {
            byte[] b = new byte[Math.min(len, 2000)];
            try { in.readFully(b); } catch (IOException ignore) { }
            throw new Refused(code, new String(b, "UTF-8").trim());
        }
        if (!accept.equals(accept(key))) throw new IOException("WebSocket 回答不对");
        Thread t = new Thread(new Runnable() { @Override public void run() { listen(); } }, "ws-read");
        t.setDaemon(true);
        t.start();
    }

    static String accept(String key) throws IOException {
        try { return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + MAGIC).getBytes("UTF-8"))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
    }

    private String line() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0) throw new EOFException("连接断开");
            if (b.size() > 8000) throw new IOException("回答太长");
            if (c != '\r') b.write(c);
        }
        return b.toString("UTF-8");
    }

    private void listen() {
        ByteArrayOutputStream part = new ByteArrayOutputStream();          // 一条消息可以拆成几帧
        try {
            while (true) {
                int a = in.readUnsignedByte(), b = in.readUnsignedByte(), op = a & 15;
                long n = b & 127;
                if (n == 126) n = in.readUnsignedShort(); else if (n == 127) n = in.readLong();
                if ((b & 128) != 0 || n < 0 || n + part.size() > MOST) throw new IOException("收到的数据不对");
                byte[] p = new byte[(int) n];
                in.readFully(p);
                if (op == PING) { frame(PONG, p); continue; }
                if (op == PONG) continue;
                if (op == CLOSE) { frame(CLOSE, p.length > 2 ? java.util.Arrays.copyOf(p, 2) : p); throw new EOFException("连接断开"); }
                if (op != 0) part.reset();
                part.write(p);
                if ((a & 128) != 0) { got.add(part.toByteArray()); part.reset(); }
            }
        } catch (IOException | RuntimeException e) {
            why = e instanceof IOException ? (IOException) e : new IOException(e);
            got.add(END);
        }
    }

    private synchronized void frame(int op, byte[] p) throws IOException {
        int n = p.length, h = n < 126 ? 2 : n < 65536 ? 4 : 10;
        byte[] f = new byte[h + 4 + n], m = new byte[4];
        DICE.nextBytes(m);
        f[0] = (byte) (128 | op);
        f[1] = (byte) (128 | (n < 126 ? n : n < 65536 ? 126 : 127));
        for (int i = 2; i < h; i++) { int shift = (h - 1 - i) * 8; f[i] = shift > 31 ? 0 : (byte) (n >> shift); }
        System.arraycopy(m, 0, f, h, 4);
        for (int i = 0; i < n; i++) f[h + 4 + i] = (byte) (p[i] ^ m[i & 3]);
        out.write(f);
        out.flush();
    }

    /** 网断了又没人告诉我们的时候，会卡在这里，直到 close() */
    void send(byte[] p) throws IOException { frame(BIN, p); }

    /** 等下一条。到时间还没有抛 SocketTimeoutException，断开了抛断开的原因 */
    byte[] next(long ms) throws IOException {
        try {
            byte[] p = got.poll(Math.max(0, ms), TimeUnit.MILLISECONDS);
            if (p == null) throw new SocketTimeoutException("没有回答");
            if (p != END) return p;
            got.add(END);
            throw new IOException(why.getMessage(), why);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("被打断");
        }
    }

    /** 收的、发的都马上停。不和 send() 抢同一把锁：它可能正卡着 */
    @Override public void close() { shut(s); }

    private static void shut(final Socket s) { try { s.close(); } catch (IOException | RuntimeException ignore) { } }
}
