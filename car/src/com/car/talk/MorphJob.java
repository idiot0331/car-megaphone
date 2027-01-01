package com.car.talk;

import com.car.talk.link.Log;

import java.io.IOException;
import java.util.Arrays;

/**
 * 一句话的变声。按下就把识别和合成都连上，边说边把声音送去识别；松手就有文字，马上拿去合成。
 * 中途断了重新连一次，从头再送。一开始就没连上的，松手后不再多等，网络不好时不让人干等。
 */
final class MorphJob {
    private static final String TAG = "Morph";
    /** 这么久一点进展都没有，就不等了 */
    static int QUIET_MS = 6000;
    /** 还没连上的，松手以后最多再等这么久 */
    static int OPEN_MS = 2500;
    /** 一直有进展，最多也只等这么久，另加这句话本身那么长 */
    static int MOST_MS = 8000;
    /** 一次送 0.2 秒 */
    private static final int PIECE = Volc.IN / 5 * 2;

    interface Stop {
        /** 不用等了：有人喊停，或者又放了别的 */
        boolean now();
    }

    private final Volc.Site site;
    private final Object lock = new Object();
    /** 到现在说的，16 kHz 16 位单声道，前 size 个字节有用。留着，断了要从头再送 */
    private byte[] said = new byte[Volc.IN * 2 * 10];
    private int size;
    /** 说完了，后面没有了 */
    private boolean full;
    private volatile String text;
    private volatile Volc.Line ear, mouth;
    private final long born = Fuse.now();
    /** 什么时候连上的、什么时候有文字的，0 = 还没有 */
    private volatile long ready, heard;
    private volatile boolean off, done;
    private volatile byte[] out;
    private volatile Throwable bad;
    private volatile String why = "";

    /**
     * 马上开始连。
     * @param text 空 = 听 feed() 送来的；不空 = 不用听，直接念这句
     */
    MorphJob(Volc.Site site, String text) {
        this.site = site;
        this.text = text;
        mouth = new Volc.Mouth(site);
        mouth.early();
        new Thread(new Runnable() { @Override public void run() { work(); } }, "morph").start();
    }

    /** 刚录到的一小片，随录随送，不会卡住 */
    void feed(byte[] pcm, int n) {
        synchronized (lock) {
            if (size + n > said.length) said = Arrays.copyOf(said, size + n + said.length);
            System.arraycopy(pcm, 0, said, size, n);
            size += n;
            lock.notifyAll();
        }
    }

    private void work() {
        try {
            if (text.length() == 0) text = listen();
            heard = Fuse.now();
            boolean word = false;
            for (int i = 0; i < text.length(); i++) word |= Character.isLetterOrDigit(text.charAt(i));
            if (!word) throw new Volc.Bad(Volc.NOTHING, false);
            out = speak();
        } catch (IOException | RuntimeException e) { bad = e; }
        finally { shut(); done = true; }
    }

    private String listen() throws IOException {
        for (int no = 0; ; no++) {
            Volc.Ear e = new Volc.Ear(site, no == 0);
            ear = e;
            try {
                check();
                e.open();
                if (ready == 0) ready = Fuse.now();
                for (int at = 0; ; ) {
                    byte[] p;
                    boolean end;
                    synchronized (lock) {
                        while (!off && !full && size - at < PIECE) lock.wait(1000);
                        p = Arrays.copyOfRange(said, at, Math.min(size, at + PIECE));
                        end = full && at + p.length == size;
                    }
                    check();
                    e.send(p, end);
                    at += p.length;
                    if (end) break;
                }
                return e.text();
            } catch (InterruptedException x) { throw new IOException(x); }
            catch (IOException x) { again(x, no, "识别"); }
            finally { e.stop(); }
        }
    }

    private byte[] speak() throws IOException {
        for (int no = 0; ; no++) {
            Volc.Mouth m = (Volc.Mouth) mouth;
            try {
                check();
                m.ready();
                return m.say(text);
            } catch (IOException x) { again(x, no, "合成"); }
            finally { m.stop(); }
            mouth = m = new Volc.Mouth(site);
            m.early();
        }
    }

    /** 再试一次有没有用，没有用就照原样抛出去 */
    private void again(IOException e, int no, String what) throws IOException {
        if (off || no > 0 || ready == 0 && ear != null || e instanceof Volc.Bad && !((Volc.Bad) e).again) throw e;
        Log.w(TAG, what + "断了，重新连: " + e.getMessage());
    }

    private void check() throws IOException { if (off) throw new IOException("已停止"); }

    /** 不要了。录了又不播、等的时候有人喊停 */
    void cancel() {
        off = true;
        shut();
        synchronized (lock) { lock.notifyAll(); }
    }
    private void shut() {
        Volc.Line e = ear;
        if (e != null) e.stop();
        mouth.stop();
    }

    private long moved() { Volc.Line e = ear; return Math.max(e == null ? 0 : e.moved, mouth.moved); }

    /**
     * 说完了，等它念好。
     * @return 念好的，采样率是 Volc.OUT；没成是 null，原因见 why()
     */
    byte[] turn(Stop stop) {
        long t0 = Fuse.now(), most;
        synchronized (lock) { full = true; most = size * 500L / Volc.IN; lock.notifyAll(); }
        while (!done) {
            long now = Fuse.now(), moved = moved();
            boolean slow = ready == 0 ? now > Math.max(moved + QUIET_MS, t0 + OPEN_MS) : now > Math.max(moved, t0) + QUIET_MS;
            if (stop.now() || slow || now - t0 > most + MOST_MS) {
                cancel();
                why = stop.now() ? "已停止" : "网络太慢";
                return null;
            }
            try { Thread.sleep(15); } catch (InterruptedException e) { Thread.currentThread().interrupt(); cancel(); return null; }
        }
        if (bad != null) { why = Volc.say(bad); Log.w(TAG, "没成: " + bad); return null; }
        Log.i(TAG, "一句 " + most + " 毫秒，" + text.length() + " 个字，松手后 " + Math.max(0, heard - t0) + " 毫秒有文字，" + (Fuse.now() - t0) + " 毫秒念好" + (ready > 0 ? "，连接用了 " + (ready - born) + " 毫秒" : ""));
        return out;
    }

    /** 没成的原因 */
    String why() { return why; }
    /** 听到的是什么，没听出来是空的。只给界面看，不写进日志 */
    String text() { return text; }
}
