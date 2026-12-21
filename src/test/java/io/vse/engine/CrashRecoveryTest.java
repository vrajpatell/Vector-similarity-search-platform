package io.vse.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Kills a writing process with SIGKILL at random points, possibly mid-write, mid-snapshot or
 * mid-force-merge, and checks that every acknowledged operation survives. Only the one
 * operation in flight at the kill may go either way.
 */
class CrashRecoveryTest {

  @TempDir
  Path dir;

  @Test
  void everyAcknowledgedWriteSurvivesSigkill() throws Exception {
    Path data = dir.resolve("data");
    Map<String, Integer> expected = new HashMap<>(); // id -> value; absent = deleted/never
    Random rnd = new Random(2026);
    int nextValue = 0;
    int totalAcks = 0;
    for (int round = 0; round < 5; round++) {
      String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
      Path log = dir.resolve("round-" + round + ".log");
      Process child = new ProcessBuilder(javaBin, "-Xmx256m", "-cp",
          System.getProperty("java.class.path"), CrashWriter.class.getName(), data.toString(),
          Long.toString(round * 31L + 7), Integer.toString(nextValue))
          .redirectOutput(log.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
      int killAfter = 200 + rnd.nextInt(1500);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (countAcks(log) < killAfter) {
        assertTrue(child.isAlive(), "child exited early (round " + round + ")");
        assertTrue(System.nanoTime() < deadline, "child too slow (round " + round + ")");
        Thread.sleep(5);
      }
      child.destroyForcibly(); // SIGKILL: no shutdown hooks, no flush
      assertTrue(child.waitFor(30, TimeUnit.SECONDS));

      // Everything the child printed is in the file, in order. Apply each ACK; remember the
      // operation that was tried but never acknowledged.
      Set<String> inFlight = new HashSet<>();
      Map<String, Integer> inFlightValues = new HashMap<>();
      int acks = 0;
      String text = java.nio.file.Files.readString(log);
      // A line cut by the kill has no newline: drop it. A cut TRY means the operation never
      // started; a cut ACK leaves the operation in flight, which accepts either outcome.
      text = text.substring(0, text.lastIndexOf('\n') + 1);
      for (String line : text.lines().toList()) {
        String[] p = line.split(" ");
        if (p[0].startsWith("TRY")) {
          inFlight.clear();
          inFlightValues.clear();
          for (int i = 1; i + 1 < p.length; i += 2) {
            inFlight.add(p[i]);
            if (!p[i + 1].equals("DEL")) {
              inFlightValues.put(p[i], Integer.parseInt(p[i + 1]));
              nextValue = Math.max(nextValue, Integer.parseInt(p[i + 1]) + 1);
            }
          }
          if (p[0].equals("TRYBULK") && p[1].equals(p[3])) {
            inFlightValues.remove(p[1]); // index then delete of one id ends deleted
          }
        } else if (p[0].startsWith("ACK")) {
          for (int i = 1; i + 1 < p.length; i += 2) {
            if (p[i + 1].equals("DEL")) {
              expected.remove(p[i]);
            } else {
              expected.put(p[i], Integer.parseInt(p[i + 1]));
            }
          }
          if (p[0].equals("ACKBULK") && p[1].equals(p[3])) {
            expected.remove(p[1]);
          }
          inFlight.clear();
          acks++;
        }
      }
      totalAcks += acks;

      try (SearchEngine engine = new SearchEngine(data, Long.MAX_VALUE)) {
        SearchIndex idx = engine.get("c");
        for (int k = 0; k < 150; k++) {
          String id = "k" + k;
          Document d = idx.get(id);
          Integer got = d == null ? null : ((Number) d.fields().get("v")).intValue();
          if (inFlight.contains(id)) {
            // The unacknowledged operation may or may not have reached the log.
            Integer before = expected.get(id);
            Integer after = inFlightValues.get(id);
            assertTrue(java.util.Objects.equals(got, before) || java.util.Objects.equals(got, after),
                "round " + round + " " + id + ": got " + got + ", expected " + before + " or " + after);
            if (got == null) {
              expected.remove(id);
            } else {
              expected.put(id, got);
            }
          } else {
            assertEquals(expected.get(id), got, "round " + round + " id " + id);
          }
        }
        assertEquals(expected.size(), idx.docCount(), "round " + round);
      }
    }
    assertTrue(totalAcks > 1000, "acks " + totalAcks);
  }

  private static int countAcks(Path log) throws java.io.IOException {
    if (!java.nio.file.Files.exists(log)) {
      return 0;
    }
    int n = 0;
    for (String l : java.nio.file.Files.readAllLines(log)) {
      if (l.startsWith("ACK")) {
        n++;
      }
    }
    return n;
  }
}
