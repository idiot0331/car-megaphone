package com.car.talk.link;

/**
 * 现在跑着的这份代码是哪一版，两个 App 一样。和两个 AndroidManifest.xml 保持一致（打包前的检查会核对）。
 * 这里只写三个数。版本号没变、又改了东西再发布时，后面多一个 pre 号当第四个数，由 tools/version.sh 在打包前写进来。
 * 给人看的写成「1.8.0 pre1」，见 {@link #show}；存下来的、发给对方的、文件名里的都用 1.8.0.1，好比大小。
 * CODE 给系统和 {@link Runs} 比大小，每发布一次都要变大，发布时也由它算。后两段不超过 9 时照着 NAME 写，1.8.0.1 → 10801：
 * 装着 1.8.0 pre1 的要从它倒推版本号（1.8.0 和更早的把后两位当修订号，10810 会说成 1.8.10，
 * 只有新版起不来、退回去时那句提示用得到）。超过 9 就比上一次大一，所以哪一段都没有上限。
 * 别去问系统：系统登记的是装着的那一版，跑着的可能是后来自己换上的新版，见 {@link Runs}。
 */
public final class AppVersion {
    public static final String NAME = "1.10.10";
    public static final int CODE = 11091;
    /** 给人看的 */
    public static final String TEXT = show(NAME);

    private AppVersion() { }

    /** 1.8.0.1 → 1.8.0 pre1，别的原样 */
    public static String show(String v) { return v.replaceFirst("^(\\d+\\.\\d+\\.\\d+)\\.(\\d+)$", "$1 pre$2"); }
}
