package io.vse.engine;

import io.vse.core.VectorSimilarity;
import io.vse.storage.Durability;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Child process for {@link CrashRecoveryTest}: writes forever, printing {@code TRY} before and
 * {@code ACK} after every acknowledged operation, with flushes and force merges in between,
 * until the parent kills it with SIGKILL.
 */
public final class CrashWriter {

  public static void main(String[] args) throws Exception {
    Path data = Path.of(args[0]);
    Random rnd = new Random(Long.parseLong(args[1]));
    PrintStream out = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true);
    SearchEngine engine = new SearchEngine(data, Long.MAX_VALUE);
    SearchIndex idx = engine.exists("c") ? engine.get("c") : engine.create("c",
        new IndexSettings(3, VectorSimilarity.EUCLIDEAN, IndexSettings.IndexType.HNSW, null, null,
            Durability.REQUEST));
    out.println("READY");
    int seq = Integer.parseInt(args[2]);
    for (long op = 0; ; op++) {
      String id = "k" + rnd.nextInt(150);
      int v = seq++;
      int kind = rnd.nextInt(10);
      if (kind < 6) {
        out.println("TRY " + id + " " + v);
        idx.index(new Document(id, new float[] {v, 1, 2}, null, Map.of("v", v)));
        out.println("ACK " + id + " " + v);
      } else if (kind < 8) {
        out.println("TRY " + id + " DEL");
        idx.delete(id);
        out.println("ACK " + id + " DEL");
      } else {
        String id2 = "k" + rnd.nextInt(150);
        out.println("TRYBULK " + id + " " + v + " " + id2 + " DEL");
        idx.bulk(List.of(new BulkOp.Index(new Document(id, new float[] {v, 1, 2}, null,
            Map.of("v", v))), new BulkOp.Delete(id2)));
        out.println("ACKBULK " + id + " " + v + " " + id2 + " DEL");
      }
      if (op % 97 == 96) {
        idx.flush();
      }
      if (op % 401 == 400) {
        idx.forceMerge();
      }
    }
  }
}
