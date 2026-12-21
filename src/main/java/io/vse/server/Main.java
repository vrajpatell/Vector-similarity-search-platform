package io.vse.server;

import io.vse.engine.SearchEngine;
import io.vse.server.security.Security;
import java.nio.file.Path;

/**
 * Server entry point.
 *
 * <pre>
 *   java -jar target/vse.jar [--host 127.0.0.1] [--port 9400] [--data ./data]
 *                            [--flush-threshold-mb 64]
 *                            [--security open|api-key|read-only] [--api-keys-file keys.json]
 *                            [--backup-dir ./backups] [--disk-min-free-mb 512]
 * </pre>
 *
 * Every option can also be supplied as an environment variable: VSE_HOST, VSE_PORT, VSE_DATA,
 * VSE_FLUSH_THRESHOLD_MB, VSE_SECURITY, VSE_API_KEYS_FILE, VSE_BACKUP_DIR,
 * VSE_DISK_MIN_FREE_MB.
 *
 * <p>The server binds to loopback by default. Listening on another address needs an explicit
 * security choice (see {@link Security#configure}); otherwise it refuses to start.
 */
public final class Main {

  private Main() {}

  public static void main(String[] args) throws Exception {
    String host = option(args, "--host", "VSE_HOST", "127.0.0.1");
    int port = Integer.parseInt(option(args, "--port", "VSE_PORT", "9400"));
    Path data = Path.of(option(args, "--data", "VSE_DATA", "./data"));
    long flushMb = Long.parseLong(option(args, "--flush-threshold-mb", "VSE_FLUSH_THRESHOLD_MB", "64"));

    Security security;
    try {
      security = Security.configure(option(args, "--security", "VSE_SECURITY", null),
          option(args, "--api-keys-file", "VSE_API_KEYS_FILE", null), host);
    } catch (IllegalArgumentException e) {
      System.err.println("vse: " + e.getMessage());
      System.exit(2);
      return;
    }
    SearchEngine engine = new SearchEngine(data, flushMb * 1024 * 1024);
    engine.setMinFreeDiskBytes(Long.parseLong(
        option(args, "--disk-min-free-mb", "VSE_DISK_MIN_FREE_MB", "512")) << 20);
    String backups = option(args, "--backup-dir", "VSE_BACKUP_DIR", null);
    if (backups != null) {
      engine.setBackupDir(Path.of(backups));
    }
    if (!engine.failedIndices().isEmpty()) {
      System.out.println("WARNING: indices unavailable (files left untouched): "
          + engine.failedIndices().keySet());
    }
    HttpApi api = new HttpApi(engine, host, port, security);
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      System.out.println("shutting down: flushing indices...");
      api.close();
      try {
        engine.close();
      } catch (Exception e) {
        e.printStackTrace();
      }
    }, "shutdown"));
    api.start();
    System.out.printf("vse %s listening on http://%s:%d (data: %s, %d indices loaded, "
        + "security: %s)%n", HttpApi.VERSION, host, api.port(), data.toAbsolutePath(),
        engine.all().size(), security.mode().name().toLowerCase());
    if (security.mode() == Security.Mode.OPEN && !Security.isLoopback(host)) {
      System.out.println("WARNING: unauthenticated writes are accepted from the network "
          + "(--security open). Use --api-keys-file for anything but a private network.");
    }
  }

  static String option(String[] args, String flag, String env, String def) {
    for (int i = 0; i < args.length - 1; i++) {
      if (args[i].equals(flag)) {
        return args[i + 1];
      }
    }
    String v = System.getenv(env);
    return v != null && !v.isBlank() ? v : def;
  }
}
