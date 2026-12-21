package io.vse.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;

/**
 * Offline backup verification and restore, for use while no server holds the data directory.
 *
 * <pre>
 *   java -cp vse.jar io.vse.engine.BackupTool verify  /backups/nightly-2026-12-21
 *   java -cp vse.jar io.vse.engine.BackupTool restore /backups/nightly-2026-12-21 products \
 *        --data /srv/vse-restore [--as products-restored]
 * </pre>
 *
 * Restore takes the data directory's lock, so it refuses to run against a directory a live
 * server is using, and it never overwrites an existing index. Restoring into a fresh, isolated
 * directory and inspecting it before switching a server over is the recommended practice.
 */
public final class BackupTool {

  private BackupTool() {}

  public static void main(String[] args) throws Exception {
    ObjectMapper json = new ObjectMapper();
    if (args.length >= 2 && args[0].equals("verify")) {
      System.out.println(json.writerWithDefaultPrettyPrinter()
          .writeValueAsString(Backups.verify(Path.of(args[1]))));
      System.out.println("OK: every checksum matches");
      return;
    }
    if (args.length >= 5 && args[0].equals("restore") && args[3].equals("--data")) {
      Path backup = Path.of(args[1]);
      String index = args[2];
      Path data = Path.of(args[4]);
      String as = args.length >= 7 && args[5].equals("--as") ? args[6] : index;
      try (SearchEngine engine = new SearchEngine(data, Long.MAX_VALUE)) {
        SearchIndex restored = Backups.restore(engine, backup, index, as);
        System.out.printf("restored [%s] from %s into %s as [%s]: %d documents%n", index, backup,
            data.toAbsolutePath(), as, restored.docCount());
      }
      return;
    }
    System.err.println("usage: BackupTool verify <backup-dir>");
    System.err.println("       BackupTool restore <backup-dir> <index> --data <data-dir> [--as <name>]");
    System.exit(2);
  }
}
