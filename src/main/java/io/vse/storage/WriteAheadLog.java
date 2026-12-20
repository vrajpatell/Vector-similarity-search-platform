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

  public WriteAheadLog(Path path, Durability durability, long asyncIntervalMillis)
      throws IOException {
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

  /** Appends one record and, under REQUEST durability, returns only once it is on disk. */
  public void append(byte op, byte[] payload) {
    long end;
    synchronized (writeLock) {
      end = write(op, payload);
    }
    if (durability == Durability.REQUEST) {
      syncTo(end);
    }
  }

  /** Appends a batch of records with a single fsync (used by the bulk API). */
  public void appendAll(Iterable<Entry> entries) {
    long end = -1;
    synchronized (writeLock) {
      for (Entry e : entries) {
        end = write(e.op(), e.payload());
      }
    }
    if (end >= 0 && durability == Durability.REQUEST) {
      syncTo(end);
    }
  }

  private long write(byte op, byte[] payload) {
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

  /**
   * Replays every intact record in order. A torn or corrupt tail is truncated away.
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
        if (len < 1 || pos + HEADER + len > size) {
          break;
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
        LOG.log(System.Logger.Level.WARNING,
            "truncating {0} bytes of torn/corrupt write-ahead log tail in {1}", size - pos, path);
        ch.truncate(pos);
        ch.force(true);
      }
    }
    return count;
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
