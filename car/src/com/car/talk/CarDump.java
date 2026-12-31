package com.car.talk;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 导出日志时，把车外系统的日志从头翻一遍。只读，一条命令。
 * 同一种行只留数字变过的，每种留最近的若干条；个人信息去掉（{@link CarTrace#clean}）。
 */
final class CarDump implements QnxClient.LineSink, QnxClient.Keep {
    private static final String OVER = "CTOVER_";
    /** 最多翻这么久，最多收这么多字节 */
    static long MS = 25000;
    private static final long TAKE = 24 << 20;
    /** 手上最多留这么多字；超了就每种少留几条 */
    private static final long HOLD = 4 << 20;

    /** 芯片、诊断那几个程序，每行数字都在变，和车的状态无关 */
    private static final String SKIP = "npa_drv|qcpe|qvm|DIAGNOSTIC|diagnose_|eth_dtc|res_monitor|resource_mon|FRPC|watchdog|slog2info";
    /** 时间、日期不算，去掉数字以后一样的是同一种；和上一条一字不差的不送 */
    private static final String PICK = "CTD='$4~n{next}{t=$0;$1=$2=$3=\"\";k=$0;gsub(/[0-9]+/,\"\",k);if(s[k]!=$0){s[k]=$0;print t}}'";
    static String[] asks() {
        return new String[]{"CTN='" + SKIP + "'", PICK, "slog2info 2>/dev/null|awk -v n=\"$CTN\" \"$CTD\";echo CT\"\"OVER_"};
    }

    private static final class Row { final int no; final String text; Row(int no, String text) { this.no = no; this.text = text; } }
    private final Map<String, ArrayDeque<Row>> kinds = new HashMap<String, ArrayDeque<Row>>();
    private final long until = System.nanoTime() / 1000000 + MS;
    private int each = 40, no, dropped;
    private long took, held;
    private boolean over;
    private String why = "";

    /** @return 能直接存成文件的字 */
    static String text() {
        if (ChannelConfig.needsAuth()) return "未读取车外日志：" + ChannelConfig.hint() + "。";
        if (!ChannelConfig.canReachQnx()) return "未读取车外日志：本机未见车内有线网卡（eth*），跳过远程连接。";
        CarDump d = new CarDump();
        QnxClient q = new QnxClient();
        try {
            q.connect();
            String[] a = asks();
            for (int i = 0; i < a.length - 1; i++) q.run(a[i], 3000);
            q.tail(a[a.length - 1], d, d);
        } catch (IOException e) { d.why = e.getMessage(); }
        finally { q.close(); }
        return d.all();
    }

    @Override public boolean on() {
        if (over) return false;
        if (System.nanoTime() / 1000000 > until) why = "翻得太久，后面的没有取";
        else if (took > TAKE) why = "内容太多，后面的没有取";
        else return true;
        return false;
    }

    @Override public void line(String s) {
        if (s.startsWith(OVER)) { over = true; return; }
        took += s.length() + 1;
        if (s.contains("CT\"\"") || s.contains("slog2info") || SignalMatch.spam(s)) return;
        String t = CarTrace.clean(s.replaceAll(" {2,}", " "));
        if (t.length() == 0) { dropped++; return; }
        String k = CarTrace.kind(CarTrace.body(t));
        ArrayDeque<Row> l = kinds.get(k);
        if (l == null) kinds.put(k, l = new ArrayDeque<Row>());
        l.add(new Row(no++, t));
        held += t.length();
        if (l.size() > each) held -= l.poll().text.length();
        while (held > HOLD && each > 1) {
            each = Math.max(1, each / 2);
            for (ArrayDeque<Row> x : kinds.values()) while (x.size() > each) held -= x.poll().text.length();
        }
    }

    private String all() {
        List<Row> l = new ArrayList<Row>();
        for (ArrayDeque<Row> x : kinds.values()) l.addAll(x);
        Collections.sort(l, new Comparator<Row>() { @Override public int compare(Row a, Row b) { return a.no - b.no; } });
        StringBuilder b = new StringBuilder("车外系统的日志。同一种行只留数字变过的，每种最近 " + each + " 条。电话、歌曲、导航、位置有关的已去掉，共 " + dropped + " 行。\n");
        b.append("没有取的程序：").append(SKIP.replace('|', ' ')).append('\n');
        if (why.length() > 0) b.append("没取全：").append(why).append('\n');
        b.append('\n');
        for (Row r : l) b.append(r.text).append('\n');
        return b.toString();
    }

    /** 自检用 */
    static List<String> skipped() { return Arrays.asList(SKIP.split("\\|")); }
}
