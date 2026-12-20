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

  public static List<Document> read(Path file) throws IOException {
    if (!Files.exists(file)) {
      return List.of();
    }
    CRC32C crc = new CRC32C();
    try (var rawIn = new BufferedInputStream(Files.newInputStream(file), 1 << 16)) {
      DataInputStream in = new DataInputStream(new CheckedInputStream(rawIn, crc));
      if (in.readInt() != MAGIC) {
        throw new IOException("not a snapshot file: " + file);
      }
      int version = in.readInt();
      if (version != VERSION) {
        throw new IOException("unsupported snapshot version " + version);
      }
      int count = in.readInt();
      List<Document> docs = new ArrayList<>(count);
      for (int i = 0; i < count; i++) {
        docs.add(DocumentCodec.read(in));
      }
      long expected = new DataInputStream(rawIn).readLong();
      if (expected != crc.getValue()) {
        throw new IOException("snapshot checksum mismatch in " + file);
      }
      return docs;
    } catch (RuntimeException e) {
      // garbage lengths in a corrupt file surface as runtime exceptions from the decoders
      throw new IOException("corrupt snapshot " + file + ": " + e, e);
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
