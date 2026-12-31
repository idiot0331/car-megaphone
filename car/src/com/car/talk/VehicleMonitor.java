package com.car.talk;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.os.SystemClock;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.PowerManager;

import com.car.talk.link.Log;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 坦克 400 / GWM 车控状态只读监视器（基于 2026-12-24 实车验证的 ICarProperty 直连路线扩展）。
 *
 * 安全原则：
 *  1. 绝不连接 com.gwm.android.adapter.server，也绝不调用 ServiceManager("gwm_adapter_vehicle")
 *     （2026-12-05 实测非白名单包名订阅 adapter 会触发系统看门狗重启）。
 *  2. 仅通过已实车验证安全的 `Intent("android.car.ICar").setPackage("com.android.car")`
 *     获取 `ICarProperty` 官方代理，只读查询标准 VHAL 属性（车速、档位、中控锁、车门、转向灯、
 *     双闪、充电枪连接、点火电源档）并结合系统熄屏/亮屏广播感知休眠锁车与唤醒迎宾。
 *  3. 全部反射 + 全部异常静默降级：即使某个属性无权限或不存在，也不影响其余信号与喊话主链路。
 */
public final class VehicleMonitor {
    private static final String TAG = "VehicleMonitor";
    private static final String ICar_DESCRIPTOR = "android.car.ICar";
    private static final String LISTENER_DESCRIPTOR = "android.car.hardware.property.ICarPropertyEventListener";

    // 标准 Android Automotive VehiclePropertyIds
    public static final int PROP_SPEED = 0x11600207;         // PERF_VEHICLE_SPEED (float m/s)
    public static final int PROP_GEAR = 0x11400401;          // CURRENT_GEAR (int bitmask: 4=P, 2=R, 1=N, 8=D)
    public static final int PROP_GEAR_SEL = 0x11400400;      // GEAR_SELECTION
    public static final int PROP_IGNITION = 0x11400409;      // IGNITION_STATE (4=ON, <=2=OFF/LOCK)
    public static final int PROP_TURN = 0x11400408;          // TURN_SIGNAL_STATE (0=NONE, 1=RIGHT, 2=LEFT)
    public static final int PROP_HAZARD = 0x11400E03;        // HAZARD_LIGHTS_STATE (0=OFF 1=ON)
    public static final int PROP_HAZARD_SW = 0x11400E13;     // HAZARD_LIGHTS_SWITCH
    public static final int PROP_CHARGE_CONN = 0x1120030B;   // EV_CHARGE_PORT_CONNECTED (bool)
    public static final int PROP_DOOR_LOCK = 0x16200B02;     // DOOR_LOCK (zoned bool: true=locked)
    public static final int PROP_DOOR_POS = 0x16400B00;      // DOOR_POS (zoned int: >0=open)
    public static final int PROP_DOOR_MOVE = 0x16400B01;     // DOOR_MOVE
    public static final int PROP_BELT = 0x15200B82;          // SEAT_BELT_BUCKLED (按座位分的 bool)
    public static final int PROP_BATTERY = 0x11600309;       // EV_BATTERY_LEVEL (float Wh)
    public static final int PROP_CAPACITY = 0x11600106;      // INFO_EV_BATTERY_CAPACITY (float Wh)
    private static final int PROP_MAKE = 0x11100101;         // INFO_MAKE（厂牌，不是车架号）
    /** 读电量要用户点头的权限。车机系统里没有这一项时不用问 */
    static final String ENERGY = "android.car.permission.CAR_ENERGY";

    private static final int[] DEFAULT_DOOR_AREAS = {0x1, 0x4, 0x10, 0x40, 0x20000000, 0};

    public interface SignalListener {
        void onVehicleSignalUpdated();
        void onScreenInteractiveChanged(boolean interactive);
    }

    /** 静态缓存：任何线程可读，无需持锁 */
    private static volatile float speedMps = -1f;
    private static volatile int gear = -1, selectedGear = -1;
    static final String PEDALS = "android.car.permission.READ_CAR_PEDALS";
    private static final int PROP_GAS = 0x1160030f, PROP_BRAKE = 0x11600310;
    private static volatile boolean following;
    private static volatile int gas = -1, brake = -1;
    private static volatile long pedalAt, gearAt, speedAt;

    static void follow(boolean on) {
        following = on;
        if (!on) { gas = brake = -1; pedalAt = 0; }
    }

    static int pedal(boolean accelerator) {
        return following && bound && !toy && CarLog.recent(pedalAt, SystemClock.elapsedRealtime(), 1000) ? (accelerator ? gas : brake) : -1;
    }

    static int cog() {
        return freshGear() ? CarLog.forward(selectedGear, gear) : -1;
    }
    private static boolean freshGear() {
        return bound && !toy && CarLog.recent(gearAt, SystemClock.elapsedRealtime(), 4000);
    }
    static boolean manual() { return freshGear() && CarLog.numbered(selectedGear) > 0; }

    static boolean freshSpeed() { return speedWithin(4000); }

    static boolean speedWithin(long ms) {
        return bound && !toy && CarLog.recent(speedAt, SystemClock.elapsedRealtime(), ms);
    }

    /** 只有系统提供普通应用可申请的踏板权限才给入口。无信号或无权限时照旧估算。 */
    static String pedalAccess(Context app) {
        VehicleMonitor m = sharedInstance;
        if (toy || !bound || m == null) return "";
        /* 车型属性列表也受权限过滤。授权以后再刷新列表，不能先用列表决定是否允许申请。 */
        try {
            PackageManager pm = app.getPackageManager();
            if ((pm.getPermissionInfo(PEDALS, 0).protectionLevel & PermissionInfo.PROTECTION_MASK_BASE) != PermissionInfo.PROTECTION_DANGEROUS) return "";
            if (app.checkSelfPermission(PEDALS) == PackageManager.PERMISSION_GRANTED) return "ok";
            String[] req = pm.getPackageInfo(app.getPackageName(), PackageManager.GET_PERMISSIONS).requestedPermissions;
            return req != null && java.util.Arrays.asList(req).contains(PEDALS) ? "ask" : "old";
        } catch (PackageManager.NameNotFoundException | RuntimeException e) { return ""; }
    }
    private static volatile int ignition = -1;
    /** null = 该车型 VHAL 未开放此属性；Boolean = 实时中控锁状态（true=已上锁, false=已解锁） */
    private static volatile Boolean doorLocked = null;
    private static volatile Boolean doorOpen = null;
    private static volatile int turnState = -1; // -1=未知, 0=关, 1=右转, 2=左转
    /** null = 读不到 */
    private static volatile Boolean hazard = null;
    private static volatile long hazardAt;
    private static volatile Boolean chargeConnected = null;
    private static volatile Boolean belted = null;
    /** 动力电池还剩百分之几；-1 = 读不到 */
    private static volatile int battery = -1;
    private long batteryAt;
    private static volatile boolean screenInteractive = true;
    private static volatile long lastEventMs = 0L;
    private static volatile boolean bound = false;
    private static volatile int discoveredCount = 0;
    private static volatile SignalListener signalListener = null;
    private static volatile boolean fastPollRequested = false;
    /** 属性全是系统自带的样板数据，一项都信不得 */
    private static volatile boolean toy = false;

    private static volatile VehicleMonitor sharedInstance;

    private final Context ctx;
    private Object propIface;
    private Object listenerProxy;
    private IBinder carBinder;
    private ServiceConnection conn;
    private BroadcastReceiver screenReceiver;
    private PowerManager.WakeLock shortWakeLock;
    private boolean started;
    private Thread pollThread;
    private volatile boolean polling = true;
    private final Map<Integer, int[]> propAreas = new HashMap<Integer, int[]>();

    private VehicleMonitor(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public static synchronized VehicleMonitor getShared(Context ctx) {
        if (sharedInstance == null) {
            sharedInstance = new VehicleMonitor(ctx.getApplicationContext());
        }
        return sharedInstance;
    }

    public static void setSignalListener(SignalListener l) { signalListener = l; }
    public static void setFastPollRequested(boolean fast) { fastPollRequested = fast; }

    public static float speedMps() { return speedMps; }
    public static float speedKmh() { return speedMps < 0 ? -1f : speedMps * 3.6f; }
    public static int gear() { return gear; }
    public static String gearCanonical() {
        if (!freshGear()) return "";
        int g = CarLog.selected(selectedGear, gear);
        if (g == 4) return "P";
        if (g == 2) return "R";
        if (g == 1) return "N";
        if (g == 3 || g == 8 || g >= 16) return "D";
        return "";
    }
    public static int ignition() { return ignition; }
    public static Boolean doorLocked() { return doorLocked; }
    public static Boolean doorOpen() { return doorOpen; }
    public static Boolean hazard() { return SystemClock.elapsedRealtime() - hazardAt <= 5000 ? hazard : null; }
    /** -1 读不到，0 没打，1 右转，2 左转。双闪不算转向 */
    public static int turnState() { return Boolean.TRUE.equals(hazard()) && turnState > 0 ? 0 : turnState; }
    public static Boolean chargeConnected() { return chargeConnected; }
    /** 主驾的安全带系上没有 */
    public static Boolean belted() { return belted; }
    public static int battery() { return battery; }
    public static boolean isScreenInteractive() { return screenInteractive; }
    public static boolean isAvailable() { return bound && (speedMps >= 0 || gear >= 0); }
    /** 车机 GWM 档位：4=P（实车静止读数），2=R，1=N，8/3=D；仅 4 认作驻车 */
    public static boolean isParked() { return "P".equals(gearCanonical()); }
    public static long lastEventMs() { return lastEventMs; }
    public static int discoveredCount() { return discoveredCount; }
    static boolean toy() { return toy; }

    private long awakeUntil;

    /**
     * 短时间不让车机睡过去：锁车熄屏的那几秒要把声音放完，识别信号、试车时要一直记录。到时自动放开。
     * 已经说好要醒着更久的，不会被后来的改短：试车、识别锁车时一定会熄屏，熄屏又只要几秒。
     */
    public void acquireShortWakeLock(long timeoutMs) { awake(timeoutMs, false); }

    /** 试车提前结束了，不用再一直醒着。留几秒把手里的声音放完 */
    void letSleep() { awake(8000, true); }

    private void awake(long ms, boolean sooner) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            synchronized (this) {
                if (shortWakeLock == null) {
                    shortWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cartalk:scene");
                    shortWakeLock.setReferenceCounted(false);
                }
                long now = android.os.SystemClock.elapsedRealtime(), until = now + Math.max(500L, ms);
                awakeUntil = sooner ? until : Math.max(until, awakeUntil);
                shortWakeLock.acquire(awakeUntil - now);
            }
        } catch (Throwable ignore) { }
    }

    /** 任意线程可调用，bindService 自动切主线程 */
    public void start() {
        if (started) return;
        started = true;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) screenInteractive = pm.isInteractive();
        } catch (Throwable ignore) { }
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                registerScreenReceiver();
                doBind();
            }
        });
    }

    private void registerScreenReceiver() {
        if (screenReceiver != null) return;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_OFF);
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_USER_PRESENT);
            screenReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    String act = intent == null ? "" : intent.getAction();
                    if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                        screenInteractive = false;
                        acquireShortWakeLock(4500L);
                        pollOnceAsync();
                        SignalListener l = signalListener;
                        if (l != null) l.onScreenInteractiveChanged(false);
                    } else if (Intent.ACTION_SCREEN_ON.equals(act) || Intent.ACTION_USER_PRESENT.equals(act)) {
                        boolean changed = !screenInteractive;
                        screenInteractive = true;
                        pollOnceAsync();
                        if (changed) {
                            SignalListener l = signalListener;
                            if (l != null) l.onScreenInteractiveChanged(true);
                        }
                    }
                }
            };
            ctx.registerReceiver(screenReceiver, f);
        } catch (Throwable t) {
            Log.w(TAG, "注册屏幕状态广播失败: " + t);
        }
    }

    private void doBind() {
        try {
            Intent i = new Intent(ICar_DESCRIPTOR).setPackage("com.android.car");
            conn = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder service) {
                    carBinder = service;
                    bound = true;
                    onCarConnected(service);
                }
                @Override public void onServiceDisconnected(ComponentName name) {
                    bound = false;
                    polling = false;
                    propIface = null;
                    speedAt = gearAt = pedalAt = 0;
                    /* 转向灯没有新鲜度判断，不归零会一直停在断线前的样子，转向提示音停不下来 */
                    turnState = -1;
                    hazard = null;
                    hazardAt = 0;
                    Log.w(TAG, "CarService 断开");
                }
            };
            bound = ctx.bindService(i, conn, Context.BIND_AUTO_CREATE);
            Log.w(TAG, "bindService 返回 " + bound);
        } catch (Throwable t) {
            Log.w(TAG, "start 异常 " + t);
        }
    }

    private void onCarConnected(IBinder car) {
        try {
            // ICar code=2 = getCarService(String) → ICarProperty
            Parcel d = Parcel.obtain(), r = Parcel.obtain();
            IBinder prop;
            try {
                d.writeInterfaceToken(ICar_DESCRIPTOR);
                d.writeString("property");
                car.transact(2, d, r, 0);
                r.readException();
                prop = r.readStrongBinder();
            } finally { d.recycle(); r.recycle(); }
            if (prop == null) { Log.w(TAG, "getCarService(property)=null"); return; }

            Class<?> stub = Class.forName("android.car.hardware.property.ICarProperty$Stub");
            propIface = stub.getMethod("asInterface", IBinder.class).invoke(null, prop);
            if (propIface == null) return;
            Log.w(TAG, "ICarProperty 已连接 " + propIface.getClass().getSimpleName());

            discoverAvailableProperties();
            /* 坦克 400 的车辆服务没接到真车上：厂牌是「Toy Vehicle」，挡位永远是 P、电量永远是 100%、手刹永远拉着。
               2026-12-27 实车查到的，每一项的状态也都是「不可用」。这种车只听车外日志，见 CarLog */
            toy = "Toy Vehicle".equals(String.valueOf(value(PROP_MAKE, 0)));
            if (toy) { Log.w(TAG, "车辆属性是系统自带的样板数据，不用它"); return; }
            installListener();
            pollOnce();
            polling = true;
            pollThread = new Thread(new Runnable() {
                @Override public void run() {
                    long full = 0;
                    while (polling && Thread.currentThread() == pollThread) {
                        long waitMs = fastPollRequested ? 250L : 2000L;
                        try { Thread.sleep(following ? 100L : waitMs); } catch (InterruptedException e) { break; }
                        if (!polling || Thread.currentThread() != pollThread) break;
                        long now = SystemClock.elapsedRealtime();
                        if (!following || now - full >= waitMs) { pollOnce(); full = now; }
                        else pollRoad();
                    }
                }
            }, "vehicle-poll");
            pollThread.setDaemon(true);
            pollThread.start();
        } catch (Throwable t) {
            Log.w(TAG, "onCarConnected 异常 " + t);
        }
    }

    /** 只读枚举当前 UID 可见的 CarPropertyConfig 列表，记下分区属性（车门/门锁）的真实 areaId */
    private void discoverAvailableProperties() {
        Object p = propIface;
        if (p == null) return;
        try {
            Method getList = p.getClass().getMethod("getPropertyList");
            Object listObj = getList.invoke(p);
            if (!(listObj instanceof List)) return;
            List<?> list = (List<?>) listObj;
            synchronized (propAreas) {
                propAreas.clear();
                for (Object cfg : list) {
                    if (cfg == null) continue;
                    try {
                        int pid = ((Number) cfg.getClass().getMethod("getPropertyId").invoke(cfg)).intValue();
                        int[] areas = null;
                        try {
                            Object ao = cfg.getClass().getMethod("getAreaIds").invoke(cfg);
                            if (ao instanceof int[]) areas = (int[]) ao;
                        } catch (Throwable ignore) { }
                        if (areas == null || areas.length == 0) areas = new int[]{0};
                        propAreas.put(pid, areas);
                    } catch (Throwable ignore) { }
                }
                discoveredCount = propAreas.size();
            }
            Log.w(TAG, "ICarProperty 可见属性数=" + discoveredCount);
        } catch (Throwable t) {
            Log.w(TAG, "getPropertyList 不可用（按标准属性直接读取）: " + t);
        }
    }

    /** 动态代理 ICarPropertyEventListener + 原生 Binder 接收 onEvent(List) */
    private void installListener() {
        try {
            final Class<?> lcls = Class.forName(LISTENER_DESCRIPTOR);
            final Binder lb = new Binder() {
                @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                        throws android.os.RemoteException {
                    if (code == 1) {
                        /* 本车 HAL 的 ON_CHANGE 包里 CarPropertyValue 的 className 为空，
                           官方 CREATOR 会 Class.forName("") 抛 NPE。事件本身只当「数据变了」
                           的信号，异步回读已验证可用的 getProperty，既实时又零解析风险。 */
                        pollOnceAsync();
                        if (reply != null) reply.writeNoException();
                        return true;
                    }
                    return super.onTransact(code, data, reply, flags);
                }
            };
            InvocationHandler h = new InvocationHandler() {
                @Override public Object invoke(Object proxy, Method m, Object[] args) {
                    String n = m.getName();
                    if ("asBinder".equals(n)) return lb;
                    if ("toString".equals(n)) return "VehicleMonitorListener";
                    if ("hashCode".equals(n)) return System.identityHashCode(proxy);
                    if ("equals".equals(n)) return proxy == args[0];
                    return null;
                }
            };
            listenerProxy = Proxy.newProxyInstance(lcls.getClassLoader(),
                    new Class<?>[]{lcls, IInterface.class}, h);
            Method reg = propIface.getClass().getMethod("registerListener",
                    int.class, float.class, lcls, boolean.class);
            int[] watchProps = {
                PROP_SPEED, PROP_GEAR, PROP_GEAR_SEL, PROP_IGNITION,
                PROP_TURN, PROP_HAZARD, PROP_CHARGE_CONN, PROP_DOOR_LOCK, PROP_DOOR_POS, PROP_BELT
            };
            for (int pid : watchProps) {
                try { reg.invoke(propIface, pid, 0f, listenerProxy, true); }
                catch (Throwable ignore) { }
            }
            Log.w(TAG, "ON_CHANGE 监听已注册 SPEED/GEAR 及车身状态属性");
        } catch (Throwable t) {
            Log.w(TAG, "registerListener 失败（退回定时轮询） " + t);
        }
    }

    private void pollOnceAsync() {
        new Thread(new Runnable() {
            @Override public void run() { pollOnce(); }
        }, "vehicle-event").start();
    }

    /** 读不到的属性记下来，一分钟内不再问，免得每秒几十次无效调用刷满车机日志 */
    private static final Map<Long, Long> SKIP = new java.util.concurrent.ConcurrentHashMap<Long, Long>();

    /**
     * 当前能读到的全部车辆属性，「prop:编号:分区」→ 值。识别锁车信号时用来找变化。
     * 只读；读不到的跳过。
     */
    static Map<String, String> readAll() {
        Map<String, String> out = new HashMap<String, String>();
        VehicleMonitor m = sharedInstance;
        if (m == null || m.propIface == null || toy) return out;
        Map<Integer, int[]> list;
        synchronized (m.propAreas) { list = new HashMap<Integer, int[]>(m.propAreas); }
        for (Map.Entry<Integer, int[]> e : list.entrySet()) {
            for (int area : e.getValue()) {
                String v = m.readText(e.getKey(), area);
                if (v != null) out.put("prop:" + Integer.toHexString(e.getKey()) + ":" + Integer.toHexString(area), v);
            }
        }
        return out;
    }

    /** 读一个「prop:编号:分区」；读不到返回 null */
    static String read(String key) {
        VehicleMonitor m = sharedInstance;
        String[] p = key.split(":");
        if (m == null || p.length != 3) return null;
        return m.readText((int) Long.parseLong(p[1], 16), (int) Long.parseLong(p[2], 16));
    }

    private String readText(int prop, int area) {
        Object p = propIface;
        if (p == null || toy) return null;
        try {
            Object v = safeGetVal(p.getClass().getMethod("getProperty", int.class, int.class), p, prop, area);
            if (v == null || v.getClass().isArray()) return null;
            String s = String.valueOf(v);
            return s.length() > 40 ? null : s;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 不管状态，读到什么是什么；读不到返回 null */
    private Object value(int prop, int area) {
        try {
            Object v = propIface.getClass().getMethod("getProperty", int.class, int.class).invoke(propIface, prop, area);
            return v == null ? null : v.getClass().getMethod("getValue").invoke(v);
        } catch (Throwable t) { return null; }
    }

    /** 跟随行车时加快这四个只读量的采样。门窗等状态保持原有频率。 */
    private synchronized void pollRoad() {
        Object p = propIface;
        if (p == null || toy || !following) return;
        try { road(p, p.getClass().getMethod("getProperty", int.class, int.class)); }
        catch (ReflectiveOperationException | RuntimeException ignore) { }
    }

    private void road(Object p, Method get) {
        Object sv = safeGetVal(get, p, PROP_SPEED, 0);
        if (sv instanceof Number) apply(PROP_SPEED, ((Number) sv).doubleValue());
        Object gv = safeGetVal(get, p, PROP_GEAR, 0);
        Object choice = safeGetVal(get, p, PROP_GEAR_SEL, 0);
        if (gv instanceof Number || choice instanceof Number) {
            selectedGear = choice instanceof Number ? ((Number) choice).intValue() : -1;
            apply(PROP_GEAR, gv instanceof Number ? ((Number) gv).intValue() : selectedGear);
        }
        if (!following || ctx.checkSelfPermission(PEDALS) != PackageManager.PERMISSION_GRANTED) return;
        boolean g, b;
        synchronized (propAreas) { g = propAreas.containsKey(PROP_GAS); b = propAreas.containsKey(PROP_BRAKE); }
        if (!g && !b) return;
        gas = g ? percent(safeGetVal(get, p, PROP_GAS, 0)) : -1;
        brake = b ? percent(safeGetVal(get, p, PROP_BRAKE, 0)) : -1;
        pedalAt = SystemClock.elapsedRealtime();
    }

    private static int percent(Object v) { return v instanceof Number ? CarLog.percent(((Number) v).doubleValue()) : -1; }

    static void pedalsGranted() {
        final VehicleMonitor m = sharedInstance;
        if (m == null || toy || !bound) return;
        new Thread(new Runnable() {
            @Override public void run() { m.discoverAvailableProperties(); m.pollRoad(); }
        }, "pedals").start();
    }

    private synchronized void pollOnce() {
        Object p = propIface;
        if (p == null || toy) return;
        try {
            Method get = p.getClass().getMethod("getProperty", int.class, int.class);
            // 1. 车速与档位（实车核心链路）
            road(p, get);

            // 2. 点火电源档
            Object ig = safeGetVal(get, p, PROP_IGNITION, 0);
            if (ig instanceof Number) ignition = ((Number) ig).intValue();

            // 3. 转向灯与双闪
            Object hz = safeGetVal(get, p, PROP_HAZARD, 0);
            if (hz == null) hz = safeGetVal(get, p, PROP_HAZARD_SW, 0);
            if (hz instanceof Boolean || hz instanceof Number) {
                hazard = hz instanceof Boolean ? (Boolean) hz : ((Number) hz).intValue() != 0;
                hazardAt = SystemClock.elapsedRealtime();
            }

            Object tr = safeGetVal(get, p, PROP_TURN, 0);
            if (tr instanceof Number) turnState = ((Number) tr).intValue();

            // 4. 充电枪连接状态
            Object cg = safeGetVal(get, p, PROP_CHARGE_CONN, 0);
            if (cg instanceof Boolean) chargeConnected = (Boolean) cg;
            else if (cg instanceof Number) chargeConnected = Boolean.valueOf(((Number) cg).intValue() != 0);

            // 5. 分区属性：中控门锁 & 车门开合
            readDoorLockState(get, p);
            readDoorOpenState(get, p);

            // 6. 主驾安全带；电量变得慢，几秒读一次
            Boolean bl = yes(safeGetVal(get, p, PROP_BELT, driver()));
            if (bl != null) belted = bl;
            long now = android.os.SystemClock.elapsedRealtime();
            if (batteryAt == 0 || now - batteryAt > 5000) {
                batteryAt = now;
                Object lv = safeGetVal(get, p, PROP_BATTERY, 0), cap = safeGetVal(get, p, PROP_CAPACITY, 0);
                int left = SceneLogic.percent(lv instanceof Number ? ((Number) lv).floatValue() : -1, cap instanceof Number ? ((Number) cap).floatValue() : 0);
                if (left >= 0) battery = left;
            }

            SignalListener l = signalListener;
            if (l != null) l.onVehicleSignalUpdated();
        } catch (Throwable t) {
            Log.w(TAG, "pollOnce 异常 " + t);
        }
    }

    /** 主驾的座位号：标准是 1（第一排左边）；车机没按标准编号时用它列出来的头一个 */
    private int driver() {
        synchronized (propAreas) {
            int[] a = propAreas.get(PROP_BELT);
            if (a != null) for (int x : a) if (x == 1) return 1;
            return a == null || a.length == 0 ? 1 : a[0];
        }
    }

    private static Boolean yes(Object v) {
        return v instanceof Boolean ? (Boolean) v : v instanceof Number ? (Boolean) (((Number) v).intValue() != 0) : null;
    }

    /** 刚得到新的权限：之前读不到的都再问一遍 */
    static void retry() {
        SKIP.clear();
        VehicleMonitor m = sharedInstance;
        if (m == null) return;
        m.batteryAt = 0;
        m.pollOnceAsync();
    }

    /** 常见的标准属性，一项一项问，看这台车给不给。只读。车架号（0x11100100）不问 */
    private static final Object[][] KNOWN = {
            {"车速", PROP_SPEED, 0}, {"挡位", PROP_GEAR, 0}, {"挡位选择", PROP_GEAR_SEL, 0}, {"电源状态", PROP_IGNITION, 0},
            {"转向灯", PROP_TURN, 0}, {"双闪", PROP_HAZARD, 0}, {"双闪开关", PROP_HAZARD_SW, 0}, {"大灯", 0x11400E00, 0}, {"远光", 0x11400E01, 0},
            {"驻车制动", 0x11200402, 0}, {"夜间", 0x11200407, 0},
            {"安全带 主驾", PROP_BELT, 0x1}, {"安全带 副驾", PROP_BELT, 0x4}, {"主驾有人", 0x15400BB0, 0x1},
            {"车门锁 左前", PROP_DOOR_LOCK, 0x1}, {"车门锁 右前", PROP_DOOR_LOCK, 0x4}, {"车门 左前", PROP_DOOR_POS, 0x1}, {"尾门", PROP_DOOR_POS, 0x20000000},
            {"电量", PROP_BATTERY, 0}, {"电池容量", PROP_CAPACITY, 0}, {"充电枪", PROP_CHARGE_CONN, 0}, {"充电功率", 0x1160030C, 0},
            {"油量", 0x11600307, 0}, {"油量低", 0x11200405, 0}, {"续航", 0x11600308, 0}, {"车外温度", 0x11600703, 0},
            {"发动机转速", 0x11600305, 0}, {"水温", 0x11600301, 0}, {"总里程", 0x11600204, 0}, {"车窗 左前", 0x13400BC0, 0x10},
    };

    /** 标准属性里这一项现在的值。样板数据、读不到的返回空 */
    static String known(String name) {
        VehicleMonitor m = sharedInstance;
        if (m == null || m.propIface == null || toy) return "";
        for (Object[] k : KNOWN) if (k[0].equals(name)) {
            String v = m.readText((Integer) k[1], (Integer) k[2]);
            return v == null ? "" : v;
        }
        return "";
    }

    static String table() {
        VehicleMonitor m = sharedInstance;
        Object p = m == null ? null : m.propIface;
        if (p == null) return "没连上车辆服务\n";
        StringBuilder s = new StringBuilder("车辆服务开放了 ").append(discoveredCount).append(" 项\n");
        for (Object[] k : KNOWN) {
            s.append(k[0]).append('（').append(Integer.toHexString((Integer) k[1])).append("） ");
            try {
                Object v = p.getClass().getMethod("getProperty", int.class, int.class).invoke(p, k[1], k[2]);
                if (v == null) s.append("没有");
                else s.append(v.getClass().getMethod("getValue").invoke(v)).append("，状态 ").append(v.getClass().getMethod("getStatus").invoke(v));
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable t = e.getCause();
                s.append(t instanceof SecurityException ? "没权限" : "读不出来 " + t);
            } catch (Throwable t) { s.append("读不出来 ").append(t); }
            s.append('\n');
        }
        return s.toString();
    }

    /** 统计标准属性（0x1...）与厂商自定义属性（0x2...）数量，并抽样可读的厂商属性（不含车架号/长串隐私） */
    static String vendorSummary() {
        VehicleMonitor m = sharedInstance;
        if (m == null || m.propIface == null) return "未连接车辆服务\n";
        Map<Integer, int[]> snap;
        synchronized (m.propAreas) { snap = new HashMap<Integer, int[]>(m.propAreas); }
        int std = 0, vendor = 0, other = 0;
        java.util.List<Integer> vendorIds = new java.util.ArrayList<Integer>();
        for (Integer pid : snap.keySet()) {
            int g = pid.intValue() & 0xF0000000;
            if (g == 0x10000000) std++;
            else if (g == 0x20000000) { vendor++; vendorIds.add(pid); }
            else other++;
        }
        java.util.Collections.sort(vendorIds);
        StringBuilder s = new StringBuilder();
        s.append("总计 ").append(snap.size()).append(" 项（标准 ").append(std)
                .append("，厂商 ").append(vendor).append("，其他 ").append(other)
                .append("），样板判定=").append(toy).append('\n');
        if (vendorIds.isEmpty()) return s.toString();
        Object p = m.propIface;
        int okCount = 0, tried = 0, printed = 0;
        try {
            Method get = p.getClass().getMethod("getProperty", int.class, int.class);
            for (Integer pid : vendorIds) {
                if (tried >= 120 || printed >= 40) break;
                int id = pid.intValue();
                // 跳过字符串类型属性（0x00100000），避免读到 VIN/车牌/账号类文本
                if ((id & 0x00FF0000) == 0x00100000) continue;
                int[] areas = snap.get(pid);
                int area = areas != null && areas.length > 0 ? areas[0] : 0;
                tried++;
                try {
                    Object pv = get.invoke(p, id, area);
                    if (pv == null) continue;
                    int st = -1;
                    try { st = ((Number) pv.getClass().getMethod("getStatus").invoke(pv)).intValue(); } catch (Throwable ignore) { }
                    Object val = pv.getClass().getMethod("getValue").invoke(pv);
                    if (val == null || val.getClass().isArray()) continue;
                    String text = String.valueOf(val);
                    if (text.length() > 40) continue;
                    if (st == 0) okCount++;
                    if (st == 0 || printed < 15) {
                        s.append("  0x").append(Integer.toHexString(id)).append(" area=0x").append(Integer.toHexString(area))
                                .append(" val=").append(text).append(" status=").append(st).append('\n');
                        printed++;
                    }
                } catch (Throwable ignore) { }
            }
            s.append("厂商属性抽样 ").append(tried).append(" 项，其中 status=0（可用）").append(okCount).append(" 项\n");
        } catch (Throwable t) {
            s.append("厂商属性抽样异常：").append(t.getClass().getSimpleName()).append('\n');
        }
        return s.toString();
    }

    private void readDoorLockState(Method get, Object p) {
        int[] areas = areasFor(PROP_DOOR_LOCK);
        boolean sawAny = false;
        boolean allLocked = true;
        for (int area : areas) {
            Object v = safeGetVal(get, p, PROP_DOOR_LOCK, area);
            if (v instanceof Boolean) {
                sawAny = true;
                if (!((Boolean) v).booleanValue()) allLocked = false;
            } else if (v instanceof Number) {
                sawAny = true;
                if (((Number) v).intValue() == 0) allLocked = false;
            }
        }
        if (sawAny) doorLocked = Boolean.valueOf(allLocked);
    }

    private void readDoorOpenState(Method get, Object p) {
        int[] areas = areasFor(PROP_DOOR_POS);
        boolean sawAny = false;
        boolean anyOpen = false;
        for (int area : areas) {
            Object v = safeGetVal(get, p, PROP_DOOR_POS, area);
            if (v == null) v = safeGetVal(get, p, PROP_DOOR_MOVE, area);
            if (v instanceof Number) {
                sawAny = true;
                if (((Number) v).floatValue() > 0.01f) anyOpen = true;
            } else if (v instanceof Boolean) {
                sawAny = true;
                if (((Boolean) v).booleanValue()) anyOpen = true;
            }
        }
        if (sawAny) doorOpen = Boolean.valueOf(anyOpen);
    }

    private int[] areasFor(int propId) {
        synchronized (propAreas) {
            int[] a = propAreas.get(propId);
            if (a != null && a.length > 0) return a;
        }
        return DEFAULT_DOOR_AREAS;
    }

    private static Object safeGetVal(Method get, Object propIface, int propId, int areaId) {
        Long id = ((long) propId << 32) | (areaId & 0xFFFFFFFFL);
        Long until = SKIP.get(id);
        if (until != null && System.currentTimeMillis() < until) return null;
        Object v = getVal(get, propIface, propId, areaId);
        if (v == null) SKIP.put(id, System.currentTimeMillis() + 60000);
        else if (until != null) SKIP.remove(id);
        return v == DOUBT ? null : v;
    }

    /** 状态不是「可用」的读数先不信，等它自己变过一次：有的车机拿固定的假数据填着 */
    private static final Object DOUBT = new Object(), PROVEN = new Object();
    private static final Map<Long, Object> FIRST = new java.util.concurrent.ConcurrentHashMap<Long, Object>();

    private static Object getVal(Method get, Object propIface, int propId, int areaId) {
        try {
            Object pv = get.invoke(propIface, propId, areaId);
            if (pv == null) return null;
            int st = 0;
            try { st = ((Number) pv.getClass().getMethod("getStatus").invoke(pv)).intValue(); } catch (Throwable ignore) { }
            if (st >= 2) return null;
            Object v = pv.getClass().getMethod("getValue").invoke(pv);
            if (st == 0 || v == null) return v;
            Long id = ((long) propId << 32) | (areaId & 0xFFFFFFFFL);
            Object f = FIRST.get(id);
            if (f == PROVEN) return v;
            if (f != null && !f.equals(v)) { FIRST.put(id, PROVEN); return v; }
            FIRST.put(id, v);
            return DOUBT;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static void apply(int prop, double v) {
        if (prop == PROP_SPEED && v >= 0 && v < 140) { speedMps = (float) v; speedAt = SystemClock.elapsedRealtime(); }
        else if (prop == PROP_GEAR) { gear = (int) Math.round(v); gearAt = SystemClock.elapsedRealtime(); }
        else return;
        lastEventMs = System.currentTimeMillis();
    }

    public void stop() {
        polling = false;
        if (screenReceiver != null) {
            try { ctx.unregisterReceiver(screenReceiver); } catch (Throwable ignored) {}
            screenReceiver = null;
        }
        if (propIface != null && listenerProxy != null) {
            try {
                Class<?> lcls = Class.forName(LISTENER_DESCRIPTOR);
                Method unreg = propIface.getClass().getMethod("unregisterListener",
                        int.class, lcls);
                unreg.invoke(propIface, PROP_SPEED, listenerProxy);
                unreg.invoke(propIface, PROP_GEAR, listenerProxy);
            } catch (Throwable ignored) {}
        }
        if (conn != null) {
            try { ctx.unbindService(conn); } catch (Throwable ignored) {}
            conn = null;
        }
        started = false;
        bound = false;
    }
}
