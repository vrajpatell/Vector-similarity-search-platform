package io.vse.storage;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.CRC32C;

/**
 * Append-only operation log that makes acknowledged writes durable before the (in-memory) index
 * structures are persisted by a snapshot.
 *
 * <p>Record framing: {@code [int length][int crc32c][byte op][payload]}, where length covers op +
 * payload. On replay the first record that is truncated or fails its checksum marks the end of
 * the log (a torn write from a crash) and the file is truncated back to the last good record.
 *
 * <p><b>Group commit:</b> with {@link Durability#REQUEST} each writer appends under a short lock
 * and then waits for an fsync covering its offset. One fsync covers every record appended before
 * it started, so N concurrent writers typically share one fsync instead of paying N.
 */
public final class WriteAheadLog implements Closeable {

  public static final byte OP_INDEX = 1;
  public static final byte OP_DELETE = 2;
  private static final int HEADER = 8;
  private static final System.Logger LOG = System.getLogger(WriteAheadLog.class.getName());

  public record Entry(byte op, byte[] payload) {}

  private final Path path;
  private final FileChannel channel;
  private final Durability durability;
  private final Object writeLock = new Object();
  private final Object syncLock = new Object();
  private final ScheduledExecutorService syncer;
  private long writtenPosition;
  private volatile long syncedPosition;
  private long fsyncCount;
  /** Sequence number of the next record; assigned under writeLock, so it follows log order. */
  private long nextSeq;

  public WriteAheadLog(Path path, Durability durability, long asyncIntervalMillis)
      throws IOException {
    this(path, durability, asyncIntervalMillis, 0);
  }

  /**
   * @param firstSeq sequence number for the first record appended by this instance. Sequence
   *     numbers keep increasing across {@link #truncate()}, so callers that compare them (to
   *     order concurrent writes to one document) never see them go backwards.
   */
  public WriteAheadLog(Path path, Durability durability, long asyncIntervalMillis, long firstSeq)
      throws IOException {
    this.nextSeq = firstSeq;
    this.path = path;
    this.durability = durability;
    this.channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
        StandardOpenOption.READ);
    this.writtenPosition = channel.size();
    this.syncedPosition = writtenPosition;
    channel.position(writtenPosition);
    if (durability == Durability.ASYNC) {
      syncer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "wal-sync-" + path.getFileName());
        t.setDaemon(true);
        return t;
      });
      syncer.scheduleWithFixedDelay(this::syncQuietly, asyncIntervalMillis, asyncIntervalMillis,
          TimeUnit.MILLISECONDS);
    } else {
      syncer = null;
    }
  }

  /**
   * Appends one record and, under REQUEST durability, returns only once it is on disk.
   *
   * @return the record's sequence number: records appended later always get larger numbers
   */
  public long append(byte op, byte[] payload) {
    long end;
    long seq;
    synchronized (writeLock) {
      end = write(op, payload);
      seq = nextSeq++;
    }
    if (durability == Durability.REQUEST) {
      syncTo(end);
    }
    return seq;
  }

  /**
   * Appends a batch of records with a single fsync (used by the bulk API).
   *
   * @return the sequence number of the first record; the batch's records are numbered
   *     consecutively in iteration order
   */
  public long appendAll(Iterable<Entry> entries) {
    long end = -1;
    long first;
    synchronized (writeLock) {
      first = nextSeq;
      for (Entry e : entries) {
        end = write(e.op(), e.payload());
        nextSeq++;
      }
    }
    if (end >= 0 && durability == Durability.REQUEST) {
      syncTo(end);
    }
    return first;
  }

  private long write(byte op, byte[] payload) {
    if (payload.length + 1 > MAX_RECORD_BYTES) {
      // Replay treats longer records as damage, so never write one.
      throw new IllegalArgumentException("record of " + payload.length + " bytes exceeds the "
          + MAX_RECORD_BYTES + "-byte write-ahead log limit");
    }
    ByteBuffer buf = ByteBuffer.allocate(HEADER + 1 + payload.length);
    CRC32C crc = new CRC32C();
    crc.update(op);
    crc.update(payload);
    buf.putInt(1 + payload.length).putInt((int) crc.getValue()).put(op).put(payload).flip();
    try {
      while (buf.hasRemaining()) {
        channel.write(buf);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("failed to append to " + path, e);
    }
    writtenPosition += buf.limit();
    return writtenPosition;
  }

  private void syncTo(long position) {
    if (syncedPosition >= position) {
      return;
    }
    synchronized (syncLock) {
      if (syncedPosition >= position) {
        return; // someone else's fsync already covered us
      }
      long target;
      synchronized (writeLock) {
        target = writtenPosition;
      }
      try {
        channel.force(false);
      } catch (IOException e) {
        throw new UncheckedIOException("fsync failed for " + path, e);
      }
      fsyncCount++;
      syncedPosition = target;
    }
  }

  public void sync() {
    long target;
    synchronized (writeLock) {
      target = writtenPosition;
    }
    syncTo(target);
  }

  private void syncQuietly() {
    try {
      sync();
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "background wal sync failed", e);
    }
  }

  /** Discards all records; called once a snapshot has made them redundant. */
  public void truncate() {
    synchronized (syncLock) {
      synchronized (writeLock) {
        try {
          channel.truncate(0);
          channel.position(0);
          channel.force(true);
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
        writtenPosition = 0;
        syncedPosition = 0;
      }
    }
  }

  public long sizeInBytes() {
    synchronized (writeLock) {
      return writtenPosition;
    }
  }

  public long fsyncCount() {
    synchronized (syncLock) {
      return fsyncCount;
    }
  }

  @Override
  public void close() throws IOException {
    if (syncer != null) {
      syncer.shutdownNow();
    }
    sync();
    channel.close();
  }

  /** Thrown when a damaged record is followed by intact ones: truncating would lose writes. */
  public static final class CorruptedLogException extends IOException {
    CorruptedLogException(String message) {
      super(message);
    }
  }

  /**
   * Set to {@code true} to make replay truncate a corrupted log at the damage instead of failing,
   * accepting the loss of every record after it. An operator's decision, never a default.
   */
  public static final String TRUNCATE_CORRUPTED_PROPERTY = "vse.wal.truncateCorrupted";

  /** Largest record (op + payload) written or accepted on replay. */
  public static final int MAX_RECORD_BYTES = 256 << 20;
  private static final int SCAN_WINDOW_BYTES = 64 << 20;

  /**
   * Replays every intact record in order.
   *
   * <p>A damaged <em>tail</em> (the last record is cut short or fails its checksum, as happens
   * when the process dies mid-write) is truncated away: those writes were never acknowledged
   * under REQUEST durability. A damaged record <em>followed by intact records</em> is different:
   * it is corruption of data that was acknowledged, and truncating there would silently drop
   * every later write. Replay then fails with {@link CorruptedLogException} unless the
   * {@value #TRUNCATE_CORRUPTED_PROPERTY} system property opts in to the loss.
   *
   * @return number of records replayed
   */
  public static long replay(Path path, Consumer<Entry> consumer) throws IOException {
    if (!Files.exists(path)) {
      return 0;
    }
    long count = 0;
    try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
      long size = ch.size();
      long pos = 0;
      ByteBuffer header = ByteBuffer.allocate(HEADER);
      while (pos + HEADER <= size) {
        header.clear();
        readFully(ch, header, pos);
        header.flip();
        int len = header.getInt();
        int expectedCrc = header.getInt();
        if (len < 1 || len > MAX_RECORD_BYTES || pos + HEADER + len > size) {
          break; // a length no writer produces: damage, handled below
        }
        ByteBuffer body = ByteBuffer.allocate(len);
        readFully(ch, body, pos + HEADER);
        byte[] bytes = body.array();
        CRC32C crc = new CRC32C();
        crc.update(bytes);
        if ((int) crc.getValue() != expectedCrc) {
          break;
        }
        byte[] payload = new byte[len - 1];
        System.arraycopy(bytes, 1, payload, 0, payload.length);
        consumer.accept(new Entry(bytes[0], payload));
        count++;
        pos += HEADER + len;
      }
      if (pos < size) {
        long intact = findIntactRecord(ch, pos + 1, size);
        if (intact >= 0) {
          String message = "write-ahead log " + path + " is corrupted at byte " + pos
              + ", and intact data follows (from byte " + intact + "); truncating would lose "
              + "acknowledged writes. Restore the file from a backup, or start with -D"
              + TRUNCATE_CORRUPTED_PROPERTY + "=true to accept losing the "
              + (size - pos) + " bytes after the damage.";
          if (!Boolean.getBoolean(TRUNCATE_CORRUPTED_PROPERTY)) {
            throw new CorruptedLogException(message);
          }
          LOG.log(System.Logger.Level.ERROR, message + " Truncating as requested.");
        }
        LOG.log(System.Logger.Level.WARNING,
            "truncating {0} bytes of torn/corrupt write-ahead log tail in {1}", size - pos, path);
        ch.truncate(pos);
        ch.force(true);
      }
    }
    return count;
  }

  /**
   * Returns the offset of the first complete record with a valid checksum at or after
   * {@code from}, or -1 if there is none. A torn tail is at most one partial record, so in the
   * crash case this scans a few bytes. At most {@link #SCAN_WINDOW_BYTES} are scanned; a longer
   * tail with nothing intact in that window is reported as {@code from}, i.e. treated as
   * corruption, because a single torn write is never that long in practice.
   */
  static long findIntactRecord(FileChannel ch, long from, long size) throws IOException {
    if (from >= size) {
      return -1;
    }
    ByteBuffer tail = ByteBuffer.allocate((int) Math.min(size - from, SCAN_WINDOW_BYTES));
    readFully(ch, tail, from);
    byte[] b = tail.array();
    int n = tail.capacity();
    for (int i = 0; i + HEADER + 1 <= n; i++) {
      int len = ((b[i] & 0xff) << 24) | ((b[i + 1] & 0xff) << 16) | ((b[i + 2] & 0xff) << 8)
          | (b[i + 3] & 0xff);
      if (len < 1 || len > MAX_RECORD_BYTES || i + HEADER + len > n) {
        continue;
      }
      int expected = ((b[i + 4] & 0xff) << 24) | ((b[i + 5] & 0xff) << 16)
          | ((b[i + 6] & 0xff) << 8) | (b[i + 7] & 0xff);
      CRC32C crc = new CRC32C();
      crc.update(b, i + HEADER, len);
      if ((int) crc.getValue() == expected) {
        return from + i;
      }
    }
    return size - from > SCAN_WINDOW_BYTES ? from : -1;
  }

  private static void readFully(FileChannel ch, ByteBuffer buf, long position) throws IOException {
    while (buf.hasRemaining()) {
      int n = ch.read(buf, position + buf.position());
      if (n < 0) {
        throw new IOException("unexpected end of file");
      }
    }
  }
}
