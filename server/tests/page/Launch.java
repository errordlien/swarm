// Starts Swarm's server with its made-up model allowed on this machine. The server
// otherwise refuses to fetch from its own machine, which is right everywhere but here.
public class Launch {
  public static void main(String[] args) throws Exception {
    Thread server = new Thread(() -> { try { app.swarm.server.MainKt.main(); } catch (Throwable e) { e.printStackTrace(); System.exit(1); } });
    server.start();
    for (int i = 0; i < 100; i++) { Thread.sleep(100); app.swarm.core.Outbound.INSTANCE.setRefuse(null); }
    server.join();
  }
}
