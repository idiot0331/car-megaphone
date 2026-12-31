package com.car.talk;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ServiceInfo;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.IBinder;
import android.util.DisplayMetrics;

import com.car.talk.link.AppVersion;
import com.car.talk.link.Mind;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 车型适配深度只读探测桩（专为坦克 500、25 款坦克 300 等未完全打通车型采集线索）。
 *
 * 严格只读与隐私红线：
 *  1. 只扫车内局域网与本机回环的限定端口，仅被动读取首屏横幅，不发任何登录凭据或写命令；
 *  2. 只列系统 Binder 服务名与接口描述符，绝不 bind 或注册监听高危车厂服务；
 *  3. 只读包管理器组件清单、USB 设备类型/VID:PID（绝不采序列号）、文件系统可读性；
 *  4. 全部文本经过 Mind.noId 与 Mind.whose 去隐私清洗。
 */
final class CarProbe {
    private CarProbe() { }

    /** 车内局域网多端口只读探测清单 */
    static final int[] PORTS = {21, 22, 23, 80, 111, 2049, 4000, 5555, 8000, 13400, 30490, 50006, 60000, 60001};
    private static final int CONNECT_MS = 220;
    private static final int BANNER_MS = 260;

    /** 重点关注的系统 Binder 服务（只做 checkService + getInterfaceDescriptor） */
    private static final String[] WATCH_BINDERS = {
            "com.beantechs.adapterservice",
            "com.beantechs.intelligentvehiclecontrol",
            "com.beantechs.voice.adapter.VoiceAdapterService",
            "com.beantechs.inputservice",
            "car_service",
            "audio",
            "media.audio_flinger",
            "media.audio_policy",
            "vendor.audioext",
            "audioextserver",
            "autolink.clusterservice",
            "com.autolink.clusterservice"
    };

    /** 重点关注的原厂音频/诊断包（只读清单，不拉起、不连接） */
    private static final String[] WATCH_PACKAGES = {
            "com.gwm.car.eolaudiotest",
            "com.gwm.car.audiotuning",
            "com.gwm.QnxDataTrackServer",
            "com.beantechs.adapterservice.server.adapter",
            "com.gwm.car.miscserver",
            "com.gwm.engineermode",
            "com.gwm.app.promptservice",
            "com.autolink.clusterservice",
            "com.beantechs.voice.adapter"
    };

    private static final Pattern SAFE_BINDER = Pattern.compile(
            "(?i)car|audio|sound|avas|horn|speaker|bean|autolink|fdb|vehicle|can|mcu|cluster|input|misc|qnx|tbox|hvac|cabin");
    private static final Pattern SKIP_BINDER = Pattern.compile(
            "(?i)account|telecom|phone|sms|contact|location|gps|wifi|bluetooth|token|key|secret|auth|user");

    // ---------------------------------------------------------------- 纯计算工具（离线单测覆盖）

    /** 清洗被动读取的端口横幅：去控制字符、压缩空白、去隐私并截断 */
    static String sanitizeBanner(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c < 0x7f) b.append(c);
            else if (c == '\r' || c == '\n' || c == '\t') b.append(' ');
        }
        String s = Mind.noId(b.toString().replaceAll("\\s+", " ").trim());
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    /** 解析 QNX 登录前横幅里的系统名、主机名与终端信息（不含登录凭据） */
    static String parseQnxBanner(String banner) {
        String s = sanitizeBanner(banner);
        if (s.isEmpty()) return "";
        StringBuilder o = new StringBuilder();
        Matcher os = Pattern.compile("(?i)(QNX\\s+Neutrino(?:\\s+[\\w.+-]+)?|QNX\\s+[\\d.]+)").matcher(s);
        if (os.find()) o.append("OS=").append(os.group(1));
        Matcher paren = Pattern.compile("\\(([^()]{1,32})\\)").matcher(s);
        int idx = 0;
        while (paren.find() && idx < 3) {
            String v = paren.group(1).trim();
            if (v.length() == 0) continue;
            if (o.length() > 0) o.append("，");
            o.append(idx == 0 ? "主机=" : idx == 1 ? "终端=" : "附加=").append(v);
            idx++;
        }
        if (s.toLowerCase(Locale.US).contains("login:")) o.append(o.length() > 0 ? "，提示=login" : "提示=login");
        if (QnxClient.asksForAuth(s)) o.append(o.length() > 0 ? "，要求认证" : "要求认证");
        return o.toString();
    }

    /** 过滤 ServiceManager.listServices 中的安全车控/音频相关服务名 */
    static boolean safeServiceName(String name) {
        if (name == null || name.isEmpty() || name.length() > 96) return false;
        return SAFE_BINDER.matcher(name).find() && !SKIP_BINDER.matcher(name).find();
    }

    /** 构造车内局域网候选扫描 IP（仅限私有内网与回环，严禁扫描公网） */
    static List<String> candidateHosts(String configuredHost, List<String> ethIps) {
        Set<String> out = new LinkedHashSet<String>();
        out.add("127.0.0.1");
        if (configuredHost != null && CarFile.inside(configuredHost)) out.add(configuredHost);
        String[] fixed = {"193.18.1.200", "193.18.1.1", "193.18.2.100", "193.18.2.200", "192.168.118.2"};
        for (String ip : fixed) out.add(ip);
        if (ethIps != null) {
            for (String ip : ethIps) {
                if (!CarFile.inside(ip)) continue;
                String net = ip.replaceFirst("\\.\\d+$", "");
                for (String last : new String[]{"1", "2", "100", "200"}) {
                    String h = net + "." + last;
                    if (!h.equals(ip) && CarFile.inside(h)) out.add(h);
                }
            }
        }
        return new ArrayList<String>(out);
    }

    // ---------------------------------------------------------------- 深度探测报告（写入 车机/深度探测.txt）

    static String deepReport(Context c, String vhalVendor) {
        StringBuilder s = new StringBuilder();
        s.append("鸣野深度只读探测 ").append(AppVersion.TEXT).append("（").append(Build.MANUFACTURER)
                .append(' ').append(Build.MODEL).append("，Android ").append(Build.VERSION.RELEASE).append("）\n");

        s.append("\n== 1. 车内局域网多端口探测（仅连内网并被动读首屏横幅）\n");
        s.append(scanLan());

        s.append("\n== 2. 系统 Binder 服务探测（只读 checkService / 描述符）\n");
        s.append(probeBinders());

        s.append("\n== 3. FDBus 服务清单与 MCU CAN 探测（纯 Java 只读）\n");
        s.append(FdbusClient.report(c));

        s.append("\n== 4. 平台适配服务只读快照（com.beantechs.adapterservice）\n");
        s.append(AdapterSignals.report(c));

        s.append("\n== 5. 原厂音频与诊断包组件清单（只读 PackageManager）\n");
        s.append(probePackages(c));

        s.append("\n== 6. CarAudioManager 只读反射探测\n");
        s.append(probeCarAudio(c));

        s.append("\n== 7. USB 音频通道与 USB Host 设备探测（不含序列号）\n");
        s.append(probeUsb(c));

        s.append("\n== 8. 文件系统 / IPC / ALSA 路径只读检查\n");
        s.append(probePaths());

        s.append("\n== 9. 车辆属性分类统计（含厂商属性抽样）\n");
        s.append(vhalVendor == null || vhalVendor.isEmpty() ? "未采集\n" : vhalVendor);

        return Mind.noId(s.toString());
    }

    /** 给 Diag.text() 附带的精简版探测摘要（避免把界面上的诊断全文拉得过长） */
    static String summary(Context c) {
        StringBuilder s = new StringBuilder("\n== 扩展只读探测摘要\n");
        s.append("USB 音频通道：").append(UsbSpeaker.summary(c)).append('\n');
        s.append("FDBus：").append(FdbusClient.brief(c)).append('\n');
        s.append("平台适配服务：").append(AdapterSignals.brief(c)).append('\n');
        s.append("路径检查：").append(quickPathFlags()).append('\n');
        return Mind.noId(s.toString());
    }

    /** 给 LogPack 写 车机/车机指纹.json（结构化，便于批量脚本统计同款车型） */
    static String fingerprintJson(Context c, String carTemplate, int vhalCount, boolean vhalToy) {
        JSONObject o = new JSONObject();
        try {
            DisplayMetrics m = c.getResources().getDisplayMetrics();
            o.put("app_version", AppVersion.TEXT);
            o.put("app_code", AppVersion.CODE);
            o.put("manufacturer", Build.MANUFACTURER);
            o.put("brand", Build.BRAND);
            o.put("model", Build.MODEL);
            o.put("device", Build.DEVICE);
            o.put("product", Build.PRODUCT);
            o.put("board", Build.BOARD);
            o.put("hardware", Build.HARDWARE);
            o.put("display", Build.DISPLAY);
            o.put("android_release", Build.VERSION.RELEASE);
            o.put("sdk_int", Build.VERSION.SDK_INT);
            o.put("screen", m.widthPixels + "x" + m.heightPixels + "@" + m.densityDpi);
            o.put("car_template", carTemplate == null ? "" : carTemplate);
            o.put("channel_ready", ChannelConfig.ready());
            o.put("channel_hint", ChannelConfig.hint());
            o.put("usb_audio", UsbSpeaker.summary(c));
            o.put("fdbus", FdbusClient.brief(c));
            o.put("adapter", AdapterSignals.brief(c));
            o.put("vhal_count", vhalCount);
            o.put("vhal_toy", vhalToy);
            JSONObject props = new JSONObject();
            String[] keys = {
                    "ro.vendor.gwm.coffee_os_version",
                    "persist.gwm.configure.code",
                    "persist.gwm.brand.id",
                    "ro.bean.gwm_osver",
                    "ro.bean.gwm_osver_alias",
                    "vendor.gwm.usb.mode",
                    "vendor.gwm.audio.init.state",
                    "ro.vendor.gwm.cfg.speaker"
            };
            for (String k : keys) {
                String v = getProp(k);
                if (v.length() > 0 && !Mind.whose(k, v)) props.put(k, v);
            }
            o.put("props", props);
            JSONArray eths = new JSONArray();
            for (String ip : ethAddresses()) eths.put(ip);
            o.put("eth_ips", eths);
        } catch (Exception ignore) { }
        return Mind.noId(o.toString());
    }

    // ---------------------------------------------------------------- 各专项只读探测

    /** 委托给纯 Java 的 ChannelConfig 判断，确保离线测试与实机共用同一口径 */
    static boolean carLanReachable(String host, List<String> ethIps, boolean linkedBefore) {
        return ChannelConfig.carLanReachable(host, ethIps, linkedBefore);
    }

    private static List<String> ethAddresses() { return ChannelConfig.ethAddresses(); }

    private static String scanLan() {
        List<String> eths = ethAddresses();
        boolean hasLan = ChannelConfig.canReachQnx();
        List<String> hosts = hasLan ? candidateHosts(ChannelConfig.host(), eths) : Collections.singletonList("127.0.0.1");
        if (hosts.size() > 14) hosts = hosts.subList(0, 14);
        final List<String[]> pairs = new ArrayList<String[]>();
        for (String h : hosts) {
            for (int p : PORTS) pairs.add(new String[]{h, String.valueOf(p)});
        }
        ExecutorService pool = Executors.newFixedThreadPool(16);
        Map<String, List<String>> openByHost = new LinkedHashMap<String, List<String>>();
        long t0 = System.currentTimeMillis();
        long deadline = t0 + 4000L;
        try {
            List<Future<String>> fs = new ArrayList<Future<String>>(pairs.size());
            for (final String[] pair : pairs) {
                fs.add(pool.submit(new Callable<String>() {
                    @Override public String call() {
                        return probePort(pair[0], Integer.parseInt(pair[1]));
                    }
                }));
            }
            for (int i = 0; i < fs.size(); i++) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                try {
                    String hit = fs.get(i).get(left, TimeUnit.MILLISECONDS);
                    if (hit == null) continue;
                    String h = pairs.get(i)[0];
                    List<String> l = openByHost.get(h);
                    if (l == null) openByHost.put(h, l = new ArrayList<String>());
                    l.add(hit);
                } catch (Throwable ignore) { }
            }
        } finally {
            pool.shutdownNow();
        }
        StringBuilder s = new StringBuilder();
        if (!hasLan) s.append("未见车内有线网卡（eth*），仅检查本机回环，跳过 193.18.x.x 扫描\n");
        s.append("扫描 ").append(hosts.size()).append(" 个内网地址 × ").append(PORTS.length)
                .append(" 端口，耗时 ").append(System.currentTimeMillis() - t0).append(" ms\n");
        if (openByHost.isEmpty()) {
            s.append("未发现开放端口\n");
        } else {
            for (Map.Entry<String, List<String>> e : openByHost.entrySet()) {
                s.append("  ").append(e.getKey()).append("：\n");
                for (String row : e.getValue()) s.append("    ").append(row).append('\n');
            }
        }
        return s.toString();
    }

    private static String probePort(String host, int port) {
        Socket sock = new Socket();
        try {
            sock.connect(new InetSocketAddress(host, port), CONNECT_MS);
            String note = ":" + port + " 开放";
            if (port == 21 || port == 22 || port == 23 || port == 4000) {
                sock.setSoTimeout(BANNER_MS);
                String banner = readPassiveBanner(sock.getInputStream(), port == 23);
                if (!banner.isEmpty()) {
                    note += " | 横幅=" + banner;
                    if (port == 23) {
                        String parsed = parseQnxBanner(banner);
                        if (!parsed.isEmpty()) note += " | 解析=" + parsed;
                    }
                }
            }
            return note;
        } catch (Throwable e) {
            return null;
        } finally {
            try { sock.close(); } catch (IOException ignore) { }
        }
    }

    private static String readPassiveBanner(InputStream in, boolean stripTelnet) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        byte[] buf = new byte[256];
        long end = System.currentTimeMillis() + BANNER_MS;
        while (System.currentTimeMillis() < end && out.size() < 256) {
            try {
                int n = in.read(buf);
                if (n <= 0) break;
                for (int i = 0; i < n; ) {
                    int b = buf[i] & 0xff;
                    if (stripTelnet && b == 0xff) {
                        if (i + 2 < n && (buf[i + 1] & 0xff) >= 0xfb && (buf[i + 1] & 0xff) <= 0xfe) i += 3;
                        else i += 2;
                    } else {
                        out.write(b);
                        i++;
                    }
                }
                if (out.size() >= 64) break;
            } catch (IOException e) {
                break;
            }
        }
        return sanitizeBanner(new String(out.toByteArray(), StandardCharsets.ISO_8859_1));
    }

    private static String probeBinders() {
        StringBuilder s = new StringBuilder();
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method check = sm.getMethod("checkService", String.class);
            s.append("重点服务检查：\n");
            for (String name : WATCH_BINDERS) {
                try {
                    IBinder b = (IBinder) check.invoke(null, name);
                    if (b == null) {
                        s.append("  [无] ").append(name).append('\n');
                    } else {
                        String desc = "";
                        try { desc = String.valueOf(b.getInterfaceDescriptor()); } catch (Throwable ignore) { }
                        boolean alive = false;
                        try { alive = b.isBinderAlive(); } catch (Throwable ignore) { }
                        s.append("  [有] ").append(name).append(" alive=").append(alive)
                                .append(desc.isEmpty() ? "" : " desc=" + desc).append('\n');
                    }
                } catch (Throwable t) {
                    s.append("  [错] ").append(name).append(' ').append(t.getClass().getSimpleName()).append('\n');
                }
            }
            Method listM = sm.getMethod("listServices");
            Object res = listM.invoke(null);
            if (res instanceof String[]) {
                String[] all = (String[]) res;
                TreeSet<String> matched = new TreeSet<String>();
                for (String n : all) if (safeServiceName(n)) matched.add(n);
                s.append("ServiceManager 总数 ").append(all.length).append("，匹配车控/音频相关 ").append(matched.size()).append(" 项：\n");
                int k = 0;
                for (String n : matched) {
                    if (++k > 80) { s.append("  …其余略\n"); break; }
                    s.append("  ").append(n).append('\n');
                }
            }
        } catch (Throwable t) {
            s.append("ServiceManager 不可读：").append(t.getClass().getSimpleName()).append('\n');
        }
        return s.toString();
    }

    private static String probePackages(Context c) {
        StringBuilder s = new StringBuilder();
        PackageManager pm = c.getPackageManager();
        int flags = PackageManager.GET_SERVICES | PackageManager.GET_ACTIVITIES
                | PackageManager.GET_PROVIDERS | PackageManager.GET_RECEIVERS;
        for (String pkg : WATCH_PACKAGES) {
            try {
                PackageInfo pi = pm.getPackageInfo(pkg, flags);
                s.append("[").append(pkg).append("] ver=").append(pi.versionName).append('\n');
                if (pi.services != null) {
                    for (ServiceInfo si : pi.services) {
                        s.append("  S ").append(shortName(pkg, si.name))
                                .append(" exp=").append(si.exported)
                                .append(si.permission == null ? "" : " perm=" + si.permission).append('\n');
                    }
                }
                if (pi.providers != null) {
                    for (ProviderInfo pr : pi.providers) {
                        s.append("  P ").append(shortName(pkg, pr.name))
                                .append(" auth=").append(pr.authority)
                                .append(" exp=").append(pr.exported).append('\n');
                    }
                }
                if (pi.receivers != null) {
                    int n = 0;
                    for (ActivityInfo ri : pi.receivers) {
                        if (++n > 12) { s.append("  R …其余略\n"); break; }
                        s.append("  R ").append(shortName(pkg, ri.name))
                                .append(" exp=").append(ri.exported).append('\n');
                    }
                }
            } catch (PackageManager.NameNotFoundException e) {
                s.append("[").append(pkg).append("] 未安装\n");
            } catch (Throwable t) {
                s.append("[").append(pkg).append("] 读不到：").append(t.getClass().getSimpleName()).append('\n');
            }
        }
        return s.toString();
    }

    private static String shortName(String pkg, String cls) {
        return cls != null && cls.startsWith(pkg) ? cls.substring(pkg.length()) : String.valueOf(cls);
    }

    private static String probeCarAudio(Context c) {
        StringBuilder s = new StringBuilder();
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder car = (IBinder) sm.getMethod("checkService", String.class).invoke(null, "car_service");
            if (car == null) return "car_service 不可见\n";
            android.os.Parcel d = android.os.Parcel.obtain(), r = android.os.Parcel.obtain();
            IBinder audioBinder = null;
            try {
                d.writeInterfaceToken("android.car.ICar");
                d.writeString("audio");
                if (car.transact(2, d, r, 0)) {
                    r.readException();
                    audioBinder = r.readStrongBinder();
                }
            } finally {
                d.recycle();
                r.recycle();
            }
            if (audioBinder == null) return "getCarService(audio) 返回空\n";
            String desc = "";
            try { desc = String.valueOf(audioBinder.getInterfaceDescriptor()); } catch (Throwable ignore) { }
            s.append("ICarAudio binder 可见，desc=").append(desc).append('\n');
            Class<?> stub = Class.forName("android.car.media.ICarAudio$Stub");
            Object iface = stub.getMethod("asInterface", IBinder.class).invoke(null, audioBinder);
            if (iface == null) return s.append("asInterface 返回空\n").toString();
            try {
                Object dyn = iface.getClass().getMethod("isDynamicRoutingEnabled").invoke(iface);
                s.append("dynamicRouting=").append(dyn).append('\n');
            } catch (Throwable ignore) { }
            try {
                Object cntObj = iface.getClass().getMethod("getVolumeGroupCount").invoke(iface);
                int cnt = cntObj instanceof Number ? ((Number) cntObj).intValue() : -1;
                s.append("volumeGroupCount=").append(cnt).append('\n');
                Method usagesM = null;
                try { usagesM = iface.getClass().getMethod("getUsagesForVolumeGroupId", int.class); } catch (Throwable ignore) { }
                for (int i = 0; i < cnt && i < 16; i++) {
                    String u = "";
                    if (usagesM != null) {
                        try {
                            Object arr = usagesM.invoke(iface, i);
                            if (arr instanceof int[]) u = Arrays.toString((int[]) arr);
                        } catch (Throwable ignore) { }
                    }
                    s.append("  group ").append(i).append(" usages=").append(u).append('\n');
                }
            } catch (Throwable t) {
                s.append("volumeGroupCount 不可读：").append(t.getClass().getSimpleName()).append('\n');
            }
            try {
                Method addrM = iface.getClass().getMethod("getOutputDeviceAddressForUsage", int.class);
                int[] probeUsages = {1, 3, 4, 11, 12, 13, 14, 16};
                for (int u : probeUsages) {
                    try {
                        Object addr = addrM.invoke(iface, u);
                        if (addr != null) s.append("  usage ").append(u).append(" -> ").append(addr).append('\n');
                    } catch (Throwable ignore) { }
                }
            } catch (Throwable ignore) { }
        } catch (Throwable t) {
            s.append("CarAudioManager 探测不可用：").append(t.getClass().getSimpleName()).append('\n');
        }
        return s.toString();
    }

    private static String probeUsb(Context c) {
        StringBuilder s = new StringBuilder();
        s.append("当前 USB 声卡通道状态：").append(UsbSpeaker.summary(c)).append('\n');
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            int usbAudio = 0;
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_ALL)) {
                int tp = d.getType();
                if (tp == AudioDeviceInfo.TYPE_USB_DEVICE || tp == AudioDeviceInfo.TYPE_USB_HEADSET || tp == AudioDeviceInfo.TYPE_USB_ACCESSORY) {
                    usbAudio++;
                    s.append("  音频 ").append(d.isSink() ? "输出" : "输入").append(" #").append(d.getId())
                            .append(" type=").append(tp)
                            .append(" 名称=").append(d.getProductName())
                            .append(" rates=").append(Arrays.toString(d.getSampleRates()))
                            .append(" ch=").append(Arrays.toString(d.getChannelCounts())).append('\n');
                }
            }
            if (usbAudio == 0) s.append("  AudioManager 暂未见已插入的 USB 音频设备\n");
        } catch (Throwable t) {
            s.append("  AudioManager 读取失败：").append(t.getClass().getSimpleName()).append('\n');
        }
        try {
            UsbManager um = (UsbManager) c.getSystemService(Context.USB_SERVICE);
            Map<String, UsbDevice> devs = um == null ? null : um.getDeviceList();
            if (devs == null || devs.isEmpty()) {
                s.append("  UsbManager 未见外接 USB 设备（或未接设备）\n");
            } else {
                s.append("  UsbManager 可见 USB 设备 ").append(devs.size()).append(" 个（不含序列号）：\n");
                for (UsbDevice d : devs.values()) {
                    StringBuilder ifc = new StringBuilder();
                    boolean audioClass = d.getDeviceClass() == 1;
                    for (int i = 0; i < d.getInterfaceCount() && i < 8; i++) {
                        UsbInterface ui = d.getInterface(i);
                        if (ui.getInterfaceClass() == 1) audioClass = true;
                        if (ifc.length() > 0) ifc.append(',');
                        ifc.append(ui.getInterfaceClass()).append('/').append(ui.getInterfaceSubclass());
                    }
                    s.append(String.format(Locale.US, "    %04X:%04X cls=%d/%d if=[%s]%s\n",
                            d.getVendorId(), d.getProductId(), d.getDeviceClass(), d.getDeviceSubclass(),
                            ifc.toString(), audioClass ? " [USB-AUDIO]" : ""));
                }
            }
        } catch (Throwable t) {
            s.append("  UsbManager 不可读：").append(t.getClass().getSimpleName()).append('\n');
        }
        return s.toString();
    }

    private static final String[] WATCH_PATHS = {
            "/data/vendor/nfs/mount",
            "/data/nfs",
            "/data/misc/fdbus",
            "/dev/shm",
            "/dev/shm/can_data_collect",
            "/vendor/etc/usb_audio_policy_configuration.xml",
            "/vendor/etc/car_audio_configuration.xml",
            "/proc/asound/cards"
    };

    private static String probePaths() {
        StringBuilder s = new StringBuilder();
        for (String p : WATCH_PATHS) {
            File f = new File(p);
            if (!f.exists()) {
                s.append("  [无] ").append(p).append('\n');
                continue;
            }
            s.append("  [有] ").append(p).append(f.isDirectory() ? " (dir)" : " (" + f.length() + " B)")
                    .append(f.canRead() ? " 可读" : " 不可读");
            if (f.isDirectory()) {
                String[] names = f.list();
                if (names != null) {
                    Arrays.sort(names);
                    int lim = Math.min(24, names.length);
                    s.append(" 项=").append(names.length).append(' ');
                    for (int i = 0; i < lim; i++) s.append(i > 0 ? "," : "[").append(names[i]);
                    if (names.length > lim) s.append(",…");
                    if (lim > 0) s.append(']');
                }
            }
            s.append('\n');
        }
        // 只读检查 /proc/asound/cards（揭示安卓侧可见 ALSA 声卡）
        File cards = new File("/proc/asound/cards");
        if (cards.isFile() && cards.canRead()) {
            s.append("ALSA 声卡 (/proc/asound/cards)：\n");
            s.append(readHead(cards, 2048));
        }
        // 只读检查 /dev/shm/can_data_collect 头部可读性（仅输出字节长度与是否全零，不转储隐私）
        File shmCan = new File("/dev/shm/can_data_collect");
        if (shmCan.isFile() && shmCan.canRead()) {
            s.append("/dev/shm/can_data_collect：可读，大小 ").append(shmCan.length()).append(" B");
            try (FileInputStream in = new FileInputStream(shmCan)) {
                byte[] buf = new byte[64];
                int n = in.read(buf);
                int nonZero = 0;
                for (int i = 0; i < n; i++) if (buf[i] != 0) nonZero++;
                s.append("，前 ").append(Math.max(0, n)).append(" 字节非零数=").append(nonZero);
            } catch (IOException e) {
                s.append("，读取异常=").append(e.getClass().getSimpleName());
            }
            s.append('\n');
        }
        return s.toString();
    }

    private static String quickPathFlags() {
        StringBuilder b = new StringBuilder();
        String[][] checks = {
                {"usb_xml", "/vendor/etc/usb_audio_policy_configuration.xml"},
                {"fdbus_dir", "/data/misc/fdbus"},
                {"nfs_vendor", "/data/vendor/nfs/mount"},
                {"nfs_data", "/data/nfs"},
                {"shm_can", "/dev/shm/can_data_collect"}
        };
        for (String[] pair : checks) {
            File f = new File(pair[1]);
            if (b.length() > 0) b.append("，");
            b.append(pair[0]).append('=').append(!f.exists() ? "无" : f.canRead() ? "可读" : "存在");
        }
        return b.toString();
    }

    private static String readHead(File f, int max) {
        StringBuilder s = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            for (String line; s.length() < max && (line = r.readLine()) != null; ) {
                s.append("  ").append(line).append('\n');
            }
        } catch (IOException e) {
            s.append("  读不到：").append(e.getClass().getSimpleName()).append('\n');
        }
        return s.toString();
    }

    private static String getProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = sp.getMethod("get", String.class, String.class).invoke(null, key, "");
            return v == null ? "" : String.valueOf(v).trim();
        } catch (Throwable t) {
            return "";
        }
    }
}
