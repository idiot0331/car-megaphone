import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;
import java.util.Map;

/**
 * 跑一组检查，保证会结束。用法：Run <最多几秒> <类名> <参数...>
 * 检查中途抛了异常，假服务的线程还在等人连，Java 不会自己退出，所以在这里接住再退出。
 * 到时间还没跑完，打出每个线程停在哪一行，算没过。
 */
public class Run {
    public static void main(String[] a) throws Exception {
        final int most = Integer.parseInt(a[0]);
        final String[] rest = Arrays.copyOfRange(a, 2, a.length);
        final String name = a[1].substring(a[1].lastIndexOf('.') + 1) + (rest.length > 0 ? " " + rest[0] : "");
        Thread dog = new Thread("dog") { @Override public void run() {
            try { Thread.sleep(most * 1000L); } catch (InterruptedException e) { return; }
            System.out.println("  失败  " + name + "：" + most + " 秒还没跑完，停掉了。停在：");
            for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                if (e.getKey() == this || e.getValue().length == 0) continue;
                System.out.println("    线程 " + e.getKey().getName());
                for (StackTraceElement s : e.getValue()) System.out.println("      " + s);
            }
            System.out.flush();
            Runtime.getRuntime().halt(1);
        } };
        dog.setDaemon(true);
        dog.start();
        int rc = 0;
        try { Class.forName(a[1]).getMethod("main", String[].class).invoke(null, (Object) rest); }
        catch (InvocationTargetException e) {
            System.out.println("  失败  " + name + "：中途出错");
            System.out.flush();
            e.getCause().printStackTrace();
            rc = 1;
        }
        System.exit(rc);
    }
}
