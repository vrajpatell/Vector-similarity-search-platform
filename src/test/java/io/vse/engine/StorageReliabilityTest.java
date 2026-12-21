package io.vse.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vse.core.VectorSimilarity;
import io.vse.storage.DocumentCodec;
import io.vse.storage.Durability;
import io.vse.storage.SnapshotStore;
import io.vse.storage.WriteAheadLog;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Storage failure modes: damaged files, interrupted operations, backups, disk and locking. */
class StorageReliabilityTest {

  @TempDir
  Path dir;

  static IndexSettings settings() {
    return new IndexSettings(3, VectorSimilarity.EUCLIDEAN, IndexSettings.IndexType.HNSW, null,
        null, Durability.REQUEST);
  }

  static Document doc(String id, int v) {
    return new Document(id, new float[] {v, v + 1, v + 2}, "doc " + id + " v" + v,
        Map.of("v", v, "id", id));
  }

  // --- bounded decoding --------------------------------------------------------------------

  @Test
  void corruptLengthsFailFastInsteadOfAllocating() throws Exception {
    // A WAL payload whose dims field claims 2^30 floats.
    java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(bytes);
    out.writeUTF("x");
    out.writeInt(1 << 30);
    assertThrows(java.io.UncheckedIOException.class, () -> DocumentCodec.decode(bytes.toByteArray()));

    // A snapshot that claims 2 billion documents, and one whose text length is absurd.
    Path snap = dir.resolve("snapshot.bin");
    try (DataOutputStream s = new DataOutputStream(Files.newOutputStream(snap))) {
      s.writeInt(0x56534553);
      s.writeInt(1);
      s.writeInt(Integer.MAX_VALUE);
      s.writeLong(0);
    }
    assertThrows(SnapshotStore.CorruptedSnapshotException.class, () -> SnapshotStore.read(snap));
    try (DataOutputStream s = new DataOutputStream(Files.newOutputStream(snap))) {
      s.writeInt(0x56534553);
      s.writeInt(1);
      s.writeInt(1);
      s.writeUTF("x");
      s.writeInt(-1);
      s.writeInt(Integer.MAX_VALUE - 8); // text length
      s.writeLong(0);
    }
    assertThrows(SnapshotStore.CorruptedSnapshotException.class, () -> SnapshotStore.read(snap));
  }

  @Test
  void walRecordWithImpossibleLengthIsTreatedAsDamageNotAllocated() throws Exception {
    Path p = dir.resolve("wal");
    try (WriteAheadLog wal = new WriteAheadLog(p, Durability.REQUEST, 1000)) {
      wal.append(WriteAheadLog.OP_INDEX, DocumentCodec.encode(doc("a", 1)));
    }
    long good = Files.size(p);
    try (RandomAccessFile f = new RandomAccessFile(p.toFile(), "rw")) {
      f.seek(good);
      f.writeInt(Integer.MAX_VALUE); // a torn header claiming a 2 GiB record
      f.writeInt(0);
    }
    assertEquals(1, WriteAheadLog.replay(p, e -> { }));
    assertEquals(good, Files.size(p), "the torn tail is cut back to the last good record");
  }

  // --- interrupted operations --------------------------------------------------------------

  @Test
  void interruptedSnapshotLeavesPreviousSnapshotAndLogUsable() throws Exception {
    Path d = dir.resolve("idx");
    try (SearchIndex idx = SearchIndex.open("i", settings(), d)) {
      idx.index(doc("a", 1));
      idx.flush();
      idx.index(doc("b", 2));
    }
    // A crash mid-snapshot leaves a half-written temporary file next to the real one.
    Files.write(d.resolve("snapshot.bin.tmp"), new byte[] {1, 2, 3, 4, 5});
    try (SearchIndex idx = SearchIndex.open("i", settings(), d)) {
      assertNotNull(idx.get("a"));
      assertNotNull(idx.get("b"));
      assertFalse(Files.exists(d.resolve("snapshot.bin.tmp")));
    }
  }

  @Test
  void crashBetweenSnapshotRenameAndLogTruncationReplaysToTheSameState() throws Exception {
    Path d = dir.resolve("idx");
    byte[] walBeforeFlush;
    Map<String, Integer> expected = new HashMap<>();
    try (SearchIndex idx = SearchIndex.open("i", settings(), d)) {
      Random rnd = new Random(1);
      for (int i = 0; i < 300; i++) {
        String id = "d" + rnd.nextInt(60);
        if (rnd.nextInt(4) == 0) {
          idx.delete(id);
          expected.remove(id);
        } else {
          idx.index(doc(id, i));
          expected.put(id, i);
        }
      }
      walBeforeFlush = Files.readAllBytes(d.resolve("translog.wal"));
      idx.flush();
    }
    // Simulate the crash: the new snapshot is in place but the log was never truncated.
    Files.write(d.resolve("translog.wal"), walBeforeFlush);
    try (SearchIndex idx = SearchIndex.open("i", settings(), d)) {
      assertEquals(expected.size(), idx.docCount());
      for (var e : expected.entrySet()) {
        assertEquals(e.getValue(), idx.get(e.getKey()).fields().get("v"), e.getKey());
      }
    }
  }

  @Test
  void recoveryAfterForceMergeAndFurtherWrites() throws Exception {
    Path d = dir.resolve("idx");
    try (SearchIndex idx = SearchIndex.open("i", settings(), d)) {
      for (int i = 0; i < 200; i++) {
        idx.index(doc("d" + i, i));
      }
      for (int i = 0; i < 200; i += 3) {
        idx.delete("d" + i);
      }
      idx.forceMerge();
      idx.index(doc("d1", 1000));   // update after merge, only in the log
      idx.delete("d2");             // delete after merge, only in the log
      idx.index(doc("new", 7));
    } // closed without a flush: recovery must combine the merged snapshot with the log
    try (SearchIndex idx = SearchIndex.open("i", settings(), d)) {
      assertEquals(200 - 67 - 1 + 1, idx.docCount());
      assertEquals(1000, idx.get("d1").fields().get("v"));
      assertNull(idx.get("d2"));
      assertNull(idx.get("d3"));
      assertNotNull(idx.get("new"));
    }
  }

  @Test
  void repeatedIdsInOneBulkEndWithTheLastOperationAfterRestart() throws Exception {
    Path d = dir.resolve("idx");
    try (SearchIndex idx = SearchIndex.open("i", settings(), d)) {
      List<BulkOp> ops = new ArrayList<>();
      for (int i = 0; i < 50; i++) {
        ops.add(new BulkOp.Index(doc("same", i)));
        if (i % 7 == 0) {
          ops.add(new BulkOp.Delete("same"));
        }
      }
      ops.add(new BulkOp.Index(doc("same", 999)));
      ops.add(new BulkOp.Index(doc("gone", 1)));
      ops.add(new BulkOp.Delete("gone"));
      idx.bulk(ops);
      assertEquals(999, idx.get("same").fields().get("v"));
      assertNull(idx.get("gone"));
    }
    try (SearchIndex idx = SearchIndex.open("i", settings(), d)) {
      assertEquals(1, idx.docCount());
      assertEquals(999, idx.get("same").fields().get("v"));
    }
  }

  @Test
  void concurrentUpdatesAndDeletesRecoverToTheAcknowledgedState() throws Exception {
    Path d = dir.resolve("idx");
    Map<String, Integer> last = new java.util.concurrent.ConcurrentHashMap<>();
    try (SearchIndex idx = SearchIndex.open("i", settings(), d)) {
      ExecutorService pool = Executors.newFixedThreadPool(6);
      for (int t = 0; t < 6; t++) {
        int thread = t;
        pool.execute(() -> {
          Random rnd = new Random(thread);
          for (int i = 0; i < 300; i++) {
            String id = "t" + thread + "-" + rnd.nextInt(40); // ids are per thread
            if (rnd.nextInt(5) == 0) {
              idx.delete(id);
              last.remove(id);
            } else {
              idx.index(doc(id, i));
              last.put(id, i);
            }
            if (thread == 0 && i % 100 == 99) {
              try {
                idx.flush(); // snapshots interleaved with concurrent writes
              } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            }
          }
        });
      }
      pool.shutdown();
      assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS));
    }
    try (SearchIndex idx = SearchIndex.open("i", settings(), d)) {
      assertEquals(last.size(), idx.docCount());
      for (var e : last.entrySet()) {
        assertEquals(e.getValue(), idx.get(e.getKey()).fields().get("v"));
      }
    }
  }

  // --- damaged files: isolate, never discard ------------------------------------------------

  @Test
  void corruptedSnapshotMakesOnlyThatIndexUnavailableAndLeavesItsFilesUntouched() throws Exception {
    Path data = dir.resolve("data");
    try (SearchEngine engine = new SearchEngine(data, Long.MAX_VALUE)) {
      engine.create("good", settings()).index(doc("g", 1));
      SearchIndex bad = engine.create("bad", settings());
      bad.index(doc("b", 1));
      bad.flush();
      bad.index(doc("b2", 2));
    }
    Path snap = data.resolve("indices/bad/snapshot.bin");
    byte[] original = Files.readAllBytes(snap);
    byte[] damaged = original.clone();
    damaged[damaged.length / 2] ^= 0x5a;
    Files.write(snap, damaged);
    byte[] wal = Files.readAllBytes(data.resolve("indices/bad/translog.wal"));

    try (SearchEngine engine = new SearchEngine(data, Long.MAX_VALUE)) {
      assertNotNull(engine.get("good").get("g"), "other indices keep serving");
      assertTrue(engine.failedIndices().containsKey("bad"));
      assertThrows(SearchEngine.IndexUnavailableException.class, () -> engine.get("bad"));
      assertThrows(SearchEngine.IndexAlreadyExistsException.class,
          () -> engine.create("bad", settings()), "the name cannot be reused over the damage");
      assertThrows(SearchEngine.IndexUnavailableException.class, () -> engine.delete("bad"));
    }
    assertArrayEquals(damaged, Files.readAllBytes(snap), "the damaged snapshot is preserved");
    assertArrayEquals(wal, Files.readAllBytes(data.resolve("indices/bad/translog.wal")),
        "the log is preserved, not truncated");

    Files.write(snap, original); // the operator restores the file
    try (SearchEngine engine = new SearchEngine(data, Long.MAX_VALUE)) {
      assertEquals(2, engine.get("bad").docCount());
    }
  }

  @Test
  void midLogCorruptionFollowedByValidRecordsIsIsolatedNotTruncated() throws Exception {
    Path data = dir.resolve("data");
    // SearchIndex.close() does not flush (SearchEngine.close() would), so the records stay in
    // the log as after a crash.
    try (SearchIndex idx = SearchIndex.open("logs", settings(), data.resolve("indices/logs"))) {
      for (int i = 0; i < 20; i++) {
        idx.index(doc("d" + i, i));
      }
    }
    Path wal = data.resolve("indices/logs/translog.wal");
    byte[] bytes = Files.readAllBytes(wal);
    bytes[30] ^= 0x01; // inside the first record
    Files.write(wal, bytes);
    try (SearchEngine engine = new SearchEngine(data, Long.MAX_VALUE)) {
      assertTrue(engine.failedIndices().get("logs").contains("corrupted"),
          engine.failedIndices().toString());
    }
    assertArrayEquals(bytes, Files.readAllBytes(wal), "acknowledged records after the damage are kept");
  }

  @Test
  void aSecondProcessCannotOpenTheSameDataDirectory() throws Exception {
    Path data = dir.resolve("data");
    try (SearchEngine first = new SearchEngine(data, Long.MAX_VALUE)) {
      IOException e = assertThrows(IOException.class, () -> new SearchEngine(data, Long.MAX_VALUE));
      assertTrue(e.getMessage().contains("in use"), e.getMessage());
    }
    new SearchEngine(data, Long.MAX_VALUE).close(); // released on close
  }

  // --- disk capacity ------------------------------------------------------------------------

  @Test
  void lowDiskBlocksNewDocumentsButNotReadsOrDeletes() throws Exception {
    try (SearchEngine engine = new SearchEngine(dir.resolve("data"), Long.MAX_VALUE)) {
      SearchIndex idx = engine.create("i", settings());
      idx.index(doc("a", 1));
      idx.index(doc("b", 2));
      engine.setMinFreeDiskBytes(100L << 20);
      engine.setFreeSpaceProbe(() -> 10L << 20);
      assertThrows(SearchIndex.WritesBlockedException.class, () -> idx.index(doc("c", 3)));
      assertThrows(SearchIndex.WritesBlockedException.class,
          () -> idx.bulk(List.of(new BulkOp.Index(doc("c", 3)))));
      assertTrue(idx.delete("b"), "deletes still work");
      assertNotNull(idx.get("a"), "reads still work");
      assertEquals(true, engine.diskStats().get("writes_blocked"));
      engine.setFreeSpaceProbe(() -> 10L << 30);
      idx.index(doc("c", 3));
      assertEquals(false, engine.diskStats().get("writes_blocked"));
    }
  }

  // --- backup and restore -------------------------------------------------------------------

  @Test
  void backupRestoresIntoAnIsolatedDirectoryAndDetectsTampering() throws Exception {
    Path backups = dir.resolve("backups");
    Map<String, Integer> expected = new HashMap<>();
    try (SearchEngine engine = new SearchEngine(dir.resolve("live"), Long.MAX_VALUE)) {
      SearchIndex idx = engine.create("products", settings());
      for (int i = 0; i < 500; i++) {
        idx.index(doc("p" + i, i));
        expected.put("p" + i, i);
      }
      for (int i = 0; i < 500; i += 5) {
        idx.delete("p" + i);
        expected.remove("p" + i);
      }
      Map<String, Object> manifest = Backups.create(engine, backups, "nightly", List.of("products"), "test");
      assertEquals(1, manifest.get("format"));
      idx.index(doc("after-backup", 1)); // not part of the backup
      assertThrows(IllegalStateException.class,
          () -> Backups.create(engine, backups, "nightly", List.of("products"), "test"));
      assertEquals(1, Backups.list(backups).size());
    }
    Path backup = backups.resolve("nightly");
    Backups.verify(backup);

    // Restore offline into a fresh directory, under another name.
    Path isolated = dir.resolve("restore");
    BackupTool.main(new String[] {"restore", backup.toString(), "products", "--data",
        isolated.toString(), "--as", "products-restored"});
    try (SearchEngine engine = new SearchEngine(isolated, Long.MAX_VALUE)) {
      SearchIndex r = engine.get("products-restored");
      assertEquals(expected.size(), r.docCount());
      assertNull(r.get("after-backup"));
      for (var e : expected.entrySet()) {
        assertEquals(e.getValue(), r.get(e.getKey()).fields().get("v"));
      }
      assertEquals(3, r.settings().dims());
      // Restoring over an existing index is refused.
      assertThrows(SearchEngine.IndexAlreadyExistsException.class,
          () -> Backups.restore(engine, backup, "products", "products-restored"));
      assertEquals(1, engine.all().size(), "no staging index left behind");
    }

    // Any change to a backed-up file is caught before restore touches anything.
    Path snap = backup.resolve("indices/products/snapshot.bin");
    byte[] b = Files.readAllBytes(snap);
    b[b.length - 20] ^= 1;
    Files.write(snap, b);
    assertThrows(Backups.InvalidBackupException.class, () -> Backups.verify(backup));
    try (SearchEngine engine = new SearchEngine(dir.resolve("restore2"), Long.MAX_VALUE)) {
      assertThrows(Backups.InvalidBackupException.class,
          () -> Backups.restore(engine, backup, "products", "products"));
      assertEquals(0, engine.all().size());
    }
  }

  @Test
  void backupDuringConcurrentWritesIsAValidPointInTimeCopy() throws Exception {
    Path backups = dir.resolve("backups");
    try (SearchEngine engine = new SearchEngine(dir.resolve("live"), Long.MAX_VALUE)) {
      SearchIndex idx = engine.create("p", new IndexSettings(3, VectorSimilarity.EUCLIDEAN,
          IndexSettings.IndexType.FLAT, null, null, Durability.ASYNC));
      Thread writer = new Thread(() -> {
        for (int i = 0; i < 5000; i++) {
          // Each write moves "counter" forward and adds one document: a consistent copy has
          // counter == number of docs - 1.
          idx.bulk(List.of(new BulkOp.Index(doc("d" + i, i)),
              new BulkOp.Index(new Document("counter", new float[] {0, 0, 0}, null, Map.of("v", i)))));
        }
      });
      writer.start();
      Thread.sleep(20);
      Backups.create(engine, backups, "b1", List.of("p"), "test");
      writer.join();
    }
    List<Document> docs = SnapshotStore.read(backups.resolve("b1/indices/p/snapshot.bin"));
    Document counter = docs.stream().filter(x -> x.id().equals("counter")).findFirst().orElseThrow();
    assertEquals(((Number) counter.fields().get("v")).intValue(), docs.size() - 2,
        "the copy is from one instant: the counter matches the documents present");
  }
}
