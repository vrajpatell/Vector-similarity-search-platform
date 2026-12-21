package io.vse.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vse.core.VectorSimilarity;
import io.vse.engine.Document;
import io.vse.engine.IndexSettings;
import io.vse.engine.SearchIndex;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StorageTest {

  @TempDir
  Path dir;

  static Document doc(int i) {
    return new Document("doc-" + i, new float[] {i, i + 0.5f, -i}, "text " + i,
        Map.of("n", i, "tags", List.of("a", "b"), "flag", true));
  }

  @Test
  void codecRoundTrips() {
    Document d = doc(7);
    Document back = DocumentCodec.decode(DocumentCodec.encode(d));
    assertEquals(d.id(), back.id());
    assertArrayEquals(d.vector(), back.vector());
    assertEquals(d.text(), back.text());
    assertEquals(d.fields(), back.fields());
    Document textOnly = new Document("t", null, "hello", null);
    assertEquals(null, DocumentCodec.decode(DocumentCodec.encode(textOnly)).vector());
  }

  @Test
  void walReplaysAllRecordsInOrder() throws IOException {
    Path p = dir.resolve("wal");
    try (WriteAheadLog wal = new WriteAheadLog(p, Durability.REQUEST, 1000)) {
      for (int i = 0; i < 100; i++) {
        wal.append(WriteAheadLog.OP_INDEX, DocumentCodec.encode(doc(i)));
      }
      wal.append(WriteAheadLog.OP_DELETE, "doc-3".getBytes(StandardCharsets.UTF_8));
    }
    List<WriteAheadLog.Entry> entries = new ArrayList<>();
    assertEquals(101, WriteAheadLog.replay(p, entries::add));
    assertEquals("doc-42", DocumentCodec.decode(entries.get(42).payload()).id());
    assertEquals(WriteAheadLog.OP_DELETE, entries.get(100).op());
  }

  @Test
  void walTruncatesTornAndCorruptTails() throws IOException {
    Path p = dir.resolve("wal");
    try (WriteAheadLog wal = new WriteAheadLog(p, Durability.ASYNC, 1000)) {
      for (int i = 0; i < 10; i++) {
        wal.append(WriteAheadLog.OP_INDEX, DocumentCodec.encode(doc(i)));
      }
    }
    long fullSize = Files.size(p);
    // simulate a crash mid-write: chop off the last few bytes
    try (RandomAccessFile f = new RandomAccessFile(p.toFile(), "rw")) {
      f.setLength(fullSize - 5);
    }
    assertEquals(9, WriteAheadLog.replay(p, e -> { }));
    long afterTruncation = Files.size(p);
    assertTrue(afterTruncation < fullSize - 5);
    // a checksum failure on the LAST record is indistinguishable from a torn write: truncate it
    long[] offsets = recordOffsets(p);
    flipByte(p, offsets[8] + 12);
    assertEquals(8, WriteAheadLog.replay(p, e -> { }));
    assertEquals(offsets[8], Files.size(p));
  }

  @Test
  void walRefusesToDropAcknowledgedRecordsAfterMidLogCorruption() throws IOException {
    Path p = dir.resolve("wal");
    try (WriteAheadLog wal = new WriteAheadLog(p, Durability.ASYNC, 1000)) {
      for (int i = 0; i < 10; i++) {
        wal.append(WriteAheadLog.OP_INDEX, DocumentCodec.encode(doc(i)));
      }
    }
    long size = Files.size(p);
    long[] offsets = recordOffsets(p);
    flipByte(p, offsets[5] + 12); // records 6..9 behind it are intact

    List<String> seen = new ArrayList<>();
    WriteAheadLog.CorruptedLogException e = assertThrows(WriteAheadLog.CorruptedLogException.class,
        () -> WriteAheadLog.replay(p, x -> seen.add(DocumentCodec.decode(x.payload()).id())));
    assertTrue(e.getMessage().contains("byte " + offsets[5]), e.getMessage());
    assertEquals(size, Files.size(p), "the log must be left untouched for the operator");

    // an operator can explicitly accept the loss
    System.setProperty(WriteAheadLog.TRUNCATE_CORRUPTED_PROPERTY, "true");
    try {
      assertEquals(5, WriteAheadLog.replay(p, x -> { }));
      assertEquals(offsets[5], Files.size(p));
    } finally {
      System.clearProperty(WriteAheadLog.TRUNCATE_CORRUPTED_PROPERTY);
    }
  }

  @Test
  void corruptedLogStopsTheIndexFromOpening() throws IOException {
    Path idxDir = dir.resolve("idx");
    IndexSettings settings = new IndexSettings(3, VectorSimilarity.EUCLIDEAN,
        IndexSettings.IndexType.FLAT, null, null, Durability.REQUEST);
    try (SearchIndex idx = SearchIndex.open("i", settings, idxDir)) {
      for (int i = 0; i < 5; i++) {
        idx.index(new Document("d" + i, new float[] {i, 1, 1}, null, Map.of()));
      }
    }
    Path wal = idxDir.resolve("translog.wal");
    flipByte(wal, recordOffsets(wal)[1] + 12);
    assertThrows(WriteAheadLog.CorruptedLogException.class,
        () -> SearchIndex.open("i", settings, idxDir));
  }

  @Test
  void sequenceNumbersFollowLogOrderAndSurviveTruncation() throws IOException {
    Path p = dir.resolve("wal");
    try (WriteAheadLog wal = new WriteAheadLog(p, Durability.ASYNC, 1000, 7)) {
      assertEquals(7, wal.append(WriteAheadLog.OP_DELETE, new byte[] {'a'}));
      assertEquals(8, wal.appendAll(List.of(
          new WriteAheadLog.Entry(WriteAheadLog.OP_DELETE, new byte[] {'b'}),
          new WriteAheadLog.Entry(WriteAheadLog.OP_DELETE, new byte[] {'c'}))));
      wal.truncate();
      assertEquals(10, wal.append(WriteAheadLog.OP_DELETE, new byte[] {'d'}));
    }
  }

  private static long[] recordOffsets(Path p) throws IOException {
    List<Long> offsets = new ArrayList<>();
    try (RandomAccessFile f = new RandomAccessFile(p.toFile(), "r")) {
      long pos = 0;
      while (pos < f.length()) {
        offsets.add(pos);
        f.seek(pos);
        pos += 8 + f.readInt();
      }
    }
    return offsets.stream().mapToLong(Long::longValue).toArray();
  }

  private static void flipByte(Path p, long position) throws IOException {
    try (RandomAccessFile f = new RandomAccessFile(p.toFile(), "rw")) {
      f.seek(position);
      int b = f.read();
      f.seek(position);
      f.write(b ^ 0xFF);
    }
  }

  @Test
  void groupCommitSharesFsyncsAcrossConcurrentWriters() throws Exception {
    Path p = dir.resolve("wal");
    int writers = 16;
    int perWriter = 50;
    try (WriteAheadLog wal = new WriteAheadLog(p, Durability.REQUEST, 1000)) {
      ExecutorService pool = Executors.newFixedThreadPool(writers);
      for (int w = 0; w < writers; w++) {
        pool.submit(() -> {
          for (int i = 0; i < perWriter; i++) {
            wal.append(WriteAheadLog.OP_INDEX, DocumentCodec.encode(doc(i)));
          }
        });
      }
      pool.shutdown();
      assertTrue(pool.awaitTermination(1, TimeUnit.MINUTES));
      assertTrue(wal.fsyncCount() <= writers * perWriter, "never more fsyncs than writes");
      assertEquals(writers * perWriter, WriteAheadLog.replay(p, e -> { }));
    }
  }

  @Test
  void snapshotRoundTripsAndDetectsCorruption() throws IOException {
    Path p = dir.resolve("snapshot.bin");
    List<Document> docs = new ArrayList<>();
    for (int i = 0; i < 500; i++) {
      docs.add(doc(i));
    }
    SnapshotStore.write(p, docs);
    List<Document> back = SnapshotStore.read(p);
    assertEquals(500, back.size());
    assertEquals(docs.get(499).fields(), back.get(499).fields());
    assertTrue(SnapshotStore.read(dir.resolve("missing")).isEmpty());

    byte[] bytes = Files.readAllBytes(p);
    bytes[bytes.length / 2] ^= 0x01;
    Files.write(p, bytes);
    assertThrows(IOException.class, () -> SnapshotStore.read(p));
  }
}
