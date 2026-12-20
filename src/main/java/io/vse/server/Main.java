package io.vse.server;

import io.vse.engine.SearchEngine;
import java.nio.file.Path;

/**
 * Server entry point.
 *
 * <pre>
 *   java -jar target/vse.jar [--host 0.0.0.0] [--port 9400] [--data ./data]
 *                            [--flush-threshold-mb 64]
 * </pre>
 *
 * Every option can also be supplied as an environment variable: VSE_HOST, VSE_PORT, VSE_DATA,
 * VSE_FLUSH_THRESHOLD_MB.
 */
public final class Main {

  private Main() {}

  public static void main(String[] args) throws Exception {
    String host = option(args, "--host", "VSE_HOST", "0.0.0.0");
    int port = Integer.parseInt(option(args, "--port", "VSE_PORT", "9400"));
    Path data = Path.of(option(args, "--data", "VSE_DATA", "./data"));
    long flushMb = Long.parseLong(option(args, "--flush-threshold-mb", "VSE_FLUSH_THRESHOLD_MB", "64"));

    SearchEngine engine = new SearchEngine(data, flushMb * 1024 * 1024);
    HttpApi api = new HttpApi(engine, host, port);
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
    System.out.printf("vse %s listening on http://%s:%d (data: %s, %d indices loaded)%n",
        HttpApi.VERSION, host, api.port(), data.toAbsolutePath(), engine.all().size());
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
