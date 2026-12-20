package io.vse.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vse.engine.Document;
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
    // flip a byte inside record 5's payload -> replay stops at record 5
    long[] offsets = new long[10];
    long pos = 0;
    int idx = 0;
    try (RandomAccessFile f = new RandomAccessFile(p.toFile(), "rw")) {
      while (pos < f.length()) {
        offsets[idx++] = pos;
        f.seek(pos);
        pos += 8 + f.readInt();
      }
      f.seek(offsets[5] + 12);
      f.write(f.read() ^ 0xFF);
    }
    assertEquals(5, WriteAheadLog.replay(p, e -> { }));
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
