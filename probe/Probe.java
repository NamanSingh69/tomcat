import java.io.*; import java.lang.reflect.*; import java.net.*; import java.net.http.*; import java.util.*; import java.util.concurrent.*;
import org.apache.catalina.*; import org.apache.catalina.startup.Tomcat; import org.apache.catalina.ha.session.*; import org.apache.catalina.ha.tcp.*;
import org.apache.catalina.tribes.group.GroupChannel; import org.apache.catalina.tribes.group.interceptors.*; import org.apache.catalina.tribes.membership.StaticMember;
import org.apache.catalina.tribes.transport.nio.NioReceiver; import org.apache.catalina.tribes.tipis.*; import jakarta.servlet.http.*;

public class Probe {
    static boolean fixed;
    /** Same session, with resetDiff() as its Javadoc describes it. */
    public static class FixedSession extends DeltaSession {
        public FixedSession() { super(); }
        public FixedSession(Manager m) { super(m); }
        @Override public void resetDiff() { }
    }
    public static class Mgr extends BackupManager {
        @Override public Session createEmptySession() { return fixed ? new FixedSession(this) : new DeltaSession(this); }
        DeltaSession peek(String id) { return (DeltaSession) ((LazyReplicatedMap<String,Session>) (Map) sessions).getInternal(id).getValue(); }
    }
    static class S extends HttpServlet {
        @Override protected void doGet(HttpServletRequest q, HttpServletResponse r) throws IOException {
            HttpSession s = q.getSession(); String n = q.getParameter("name");
            if (n != null) {
                int v = Integer.parseInt(q.getParameter("value"));
                int size = Integer.parseInt(q.getParameter("size"));
                if (size == 0) s.setAttribute(n, v);
                else { ArrayList<String> l = new ArrayList<>(); l.add("" + v); for (int i = 0; i < size; i++) l.add("item " + i + " " + v); s.setAttribute(n, l); }
            }
            Object big = s.getAttribute("cart"); r.setContentType("text/plain");
            r.getWriter().print("cart=" + (big == null ? null : ((List<?>) big).get(0)) + " user=" + s.getAttribute("user"));
        }
    }
    static Object[] node(String base, int http, int rx, int otherRx) throws Exception {
        Tomcat t = new Tomcat(); t.setBaseDir(base); t.setPort(http); t.getConnector().setProperty("address", "127.0.0.1");
        t.getEngine().setName("Catalina" + http);
        SimpleTcpCluster c = new SimpleTcpCluster(); c.setClusterName("probe"); c.setChannelStartOptions(3);
        GroupChannel ch = new GroupChannel(); NioReceiver rcv = new NioReceiver(); rcv.setAddress("127.0.0.1"); rcv.setPort(rx); rcv.setAutoBind(1); ch.setChannelReceiver(rcv);
        ch.addInterceptor(new TcpFailureDetector());
        StaticMembershipInterceptor smi = new StaticMembershipInterceptor();
        StaticMember m = new StaticMember("127.0.0.1", otherRx, 0); m.setUniqueId(uid(otherRx)); smi.addStaticMember(m);
        StaticMember me = new StaticMember("127.0.0.1", rx, 0); me.setUniqueId(uid(rx)); smi.setLocalMember(me);
        ch.addInterceptor(smi); c.setChannel(ch); c.addValve(new ReplicationValve());
        t.getEngine().setCluster(c);
        Context ctx = t.addContext("", null); ctx.setDistributable(true); ctx.setSessionTimeout(30);
        Mgr mgr = new Mgr(); ctx.setManager(mgr);
        Tomcat.addServlet(ctx, "s", new S()); ctx.addServletMappingDecoded("/s", "s");
        t.start(); return new Object[] { t, mgr };
    }
    static String uid(int p) { return "{1,2,3,4,5,6,7,8,9,10,11,12,13,14," + (p >> 8) % 100 + "," + p % 100 + "}"; }
    static HttpResponse<String> get(HttpClient h, int port, String q, String cookie) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/s" + q)); if (cookie != null) b.header("Cookie", cookie);
        return h.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
    public static void main(String[] a) throws Exception {
        fixed = a[2].equals("fixed"); boolean concurrent = a[3].equals("concurrent"); int size = Integer.parseInt(a[4]); int rounds = Integer.parseInt(a[5]);
        java.util.logging.Logger.getLogger("").setLevel(java.util.logging.Level.WARNING);
        Object[] n1 = node(a[0], 18181, 14001, 14002), n2 = node(a[1], 18182, 14002, 14001);
        Thread.sleep(3000);
        HttpClient h = HttpClient.newHttpClient();
        String cookie = get(h, 18181, "", null).headers().firstValue("set-cookie").get().split(";")[0]; String id = cookie.split("=")[1];
        get(h, 18181, "?name=user&value=0&size=0", cookie); get(h, 18181, "?name=cart&value=0&size=" + size, cookie);
        ExecutorService ex = Executors.newFixedThreadPool(2); int lost = 0; int last = -1; long end = System.nanoTime() + 60_000_000_000L; int i = 1;
        for (; i <= rounds && System.nanoTime() < end; i++) {
            int v = i; CyclicBarrier bar = new CyclicBarrier(2);
            Callable<Object> x = () -> { bar.await(); return get(h, 18181, "?name=cart&value=" + v + "&size=" + size, cookie).statusCode(); };
            Callable<Object> y = () -> { bar.await(); return get(h, 18181, "?name=user&value=" + v + "&size=0", cookie).statusCode(); };
            if (concurrent) { Future<Object> f = ex.submit(x), g = ex.submit(y); f.get(); g.get(); }
            else { get(h, 18181, "?name=cart&value=" + v + "&size=" + size, cookie); get(h, 18181, "?name=user&value=" + v + "&size=0", cookie); }
            DeltaSession bak = ((Mgr) n2[1]).peek(id);
            Object u = bak.getAttribute("user"); Object c = ((List<?>) bak.getAttribute("cart")).get(0);
            if (!Integer.valueOf(v).equals(u) || !("" + v).equals(c)) { lost++; last = v; }
            if (a.length > 6 && lost > 0) { i++; break; }
        }
        System.out.println((fixed ? "fixed" : "released") + " " + a[3] + " size=" + size + ": rounds=" + (i - 1) + " rounds where the backup misses an update=" + lost);
        System.out.println("  node 1: " + get(h, 18181, "", cookie).body());
        ((Tomcat) n1[0]).stop();
        Thread.sleep(500);
        System.out.println("  node 2 after node 1 stopped: " + get(h, 18182, "", cookie).body());
        ((Tomcat) n2[0]).stop(); ex.shutdownNow(); System.exit(0);
    }
}
