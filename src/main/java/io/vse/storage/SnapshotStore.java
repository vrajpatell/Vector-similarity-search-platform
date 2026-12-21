package io.vse.storage;

import io.vse.engine.Document;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32C;
import java.util.zip.CheckedInputStream;
import java.util.zip.CheckedOutputStream;

/**
 * Point-in-time copy of all live documents. Written to a temp file, fsynced, then atomically
 * renamed over the previous snapshot (and the directory fsynced), so a crash at any point leaves
 * either the old or the new snapshot intact, never a mix.
 *
 * <pre>
 *   int magic 'VSES' | int version | int count | count x encoded document | long crc32c
 * </pre>
 */
public final class SnapshotStore {

  private static final int MAGIC = 0x56534553; // "VSES"
  private static final int VERSION = 1;

  private SnapshotStore() {}

  public static void write(Path file, List<Document> docs) throws IOException {
    Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
    CRC32C crc = new CRC32C();
    try (OutputStream raw = Files.newOutputStream(tmp);
         CheckedOutputStream checked = new CheckedOutputStream(new BufferedOutputStream(raw, 1 << 16), crc);
         DataOutputStream out = new DataOutputStream(checked)) {
      out.writeInt(MAGIC);
      out.writeInt(VERSION);
      out.writeInt(docs.size());
      for (Document d : docs) {
        DocumentCodec.write(d, out);
      }
      out.flush();
      new DataOutputStream(raw).writeLong(crc.getValue());
    }
    try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
      ch.force(true);
    }
    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    fsyncDirectory(file.getParent());
  }

  /** A snapshot that exists but cannot be trusted. The file is left exactly as found. */
  public static final class CorruptedSnapshotException extends IOException {
    CorruptedSnapshotException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** The smallest possible encoded document: empty id, no vector, no text, "{}". */
  private static final int MIN_DOC_BYTES = 2 + 4 + 4 + 4 + 2;

  public static List<Document> read(Path file) throws IOException {
    if (!Files.exists(file)) {
      return List.of();
    }
    long size = Files.size(file);
    CRC32C crc = new CRC32C();
    try (var rawIn = new BufferedInputStream(Files.newInputStream(file), 1 << 16)) {
      CountingInputStream counted = new CountingInputStream(new CheckedInputStream(rawIn, crc));
      DataInputStream in = new DataInputStream(counted);
      if (in.readInt() != MAGIC) {
        throw new CorruptedSnapshotException("not a snapshot file: " + file, null);
      }
      int version = in.readInt();
      if (version != VERSION) {
        throw new IOException("unsupported snapshot version " + version + " in " + file
            + " (this build reads version " + VERSION + ")");
      }
      int count = in.readInt();
      if (count < 0 || (long) count * MIN_DOC_BYTES > size) {
        throw new CorruptedSnapshotException("snapshot " + file + " claims " + count
            + " documents in " + size + " bytes", null);
      }
      List<Document> docs = new ArrayList<>(count);
      for (int i = 0; i < count; i++) {
        docs.add(DocumentCodec.read(in, size - counted.count));
      }
      long expected = new DataInputStream(rawIn).readLong();
      if (expected != crc.getValue()) {
        throw new CorruptedSnapshotException("snapshot checksum mismatch in " + file, null);
      }
      return docs;
    } catch (CorruptedSnapshotException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      if (e instanceof IOException io && io.getMessage() != null
          && io.getMessage().startsWith("unsupported snapshot version")) {
        throw io;
      }
      // Truncation, impossible lengths and garbage JSON all mean the same thing: corruption.
      throw new CorruptedSnapshotException("corrupt snapshot " + file + ": " + e, e);
    }
  }

  /**
   * Removes a temporary file left by a snapshot that was interrupted before its atomic rename.
   * It never became the snapshot, and the previous snapshot plus the WAL are intact, so it holds
   * nothing that is not stored elsewhere.
   *
   * @return whether a leftover file was removed
   */
  public static boolean removeInterrupted(Path file) throws IOException {
    return Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".tmp"));
  }

  private static final class CountingInputStream extends java.io.FilterInputStream {
    long count;

    CountingInputStream(java.io.InputStream in) {
      super(in);
    }

    @Override
    public int read() throws IOException {
      int b = super.read();
      if (b >= 0) {
        count++;
      }
      return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int n = super.read(b, off, len);
      if (n > 0) {
        count += n;
      }
      return n;
    }
  }

  private static void fsyncDirectory(Path dir) {
    try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
      ch.force(true);
    } catch (IOException e) {
      // not supported on every platform/filesystem (e.g. Windows); rename is still atomic
    }
  }
}
