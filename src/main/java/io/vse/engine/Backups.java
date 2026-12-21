package io.vse.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.vse.storage.SnapshotStore;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Durable, verifiable backups of whole indices.
 *
 * <pre>
 *   {backup-root}/{name}/manifest.json
 *   {backup-root}/{name}/indices/{index}/settings.json
 *   {backup-root}/{name}/indices/{index}/snapshot.bin     (the regular snapshot format)
 * </pre>
 *
 * <p>Each index is copied at a single instant ({@link SearchIndex#pointInTimeDocs}); indices in
 * one backup are copied one after another, not at one shared instant. A backup is written into a
 * temporary directory, every file and directory is fsynced, the manifest (with a SHA-256 of
 * every file) is written last, and the directory is atomically renamed into place. A crash
 * therefore leaves either no backup or a complete one, plus possibly a {@code .tmp-*} directory
 * that is safe to delete. Restoring verifies every checksum and the snapshot's own CRC first,
 * and always creates a <em>new</em> index (through staging), never overwriting one.
 */
public final class Backups {

  public static final int FORMAT = 1;
  private static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_.-]{0,99}");
  private static final ObjectMapper JSON = new ObjectMapper();

  private Backups() {}

  /** The backup's manifest is missing, malformed, or a file does not match its checksum. */
  public static final class InvalidBackupException extends IOException {
    InvalidBackupException(String message) {
      super(message);
    }
  }

  public static Map<String, Object> create(SearchEngine engine, Path root, String name,
      Collection<String> indexNames, String version) throws IOException {
    if (name == null || !NAME.matcher(name).matches()) {
      throw new IllegalArgumentException("invalid backup name [" + name + "]: lowercase "
          + "alphanumerics, '-', '_' or '.'");
    }
    if (indexNames.isEmpty()) {
      throw new IllegalArgumentException("a backup needs at least one index");
    }
    Files.createDirectories(root);
    Path target = root.resolve(name);
    if (Files.exists(target)) {
      throw new IllegalStateException("backup [" + name + "] already exists");
    }
    List<SearchIndex> sources = new ArrayList<>();
    for (String index : indexNames) {
      sources.add(engine.get(index)); // fail before writing anything if one is missing
    }
    Path tmp = root.resolve(".tmp-" + name + "-" + Long.toHexString(System.nanoTime()));
    try {
      ObjectNode manifest = JSON.createObjectNode();
      manifest.put("format", FORMAT);
      manifest.put("name", name);
      manifest.put("vse_version", version);
      manifest.put("created_at", Instant.now().toString());
      ObjectNode indices = manifest.putObject("indices");
      for (SearchIndex idx : sources) {
        Path dir = Files.createDirectories(tmp.resolve("indices").resolve(idx.name()));
        Instant at = Instant.now();
        List<io.vse.engine.Document> docs = idx.pointInTimeDocs();
        Path settings = dir.resolve(SearchIndex.SETTINGS_FILE);
        Files.write(settings, JSON.writerWithDefaultPrettyPrinter()
            .writeValueAsBytes(idx.settings().toJson(JSON)));
        fsync(settings);
        SnapshotStore.write(dir.resolve(SearchIndex.SNAPSHOT_FILE), docs); // fsyncs file + dir
        ObjectNode entry = indices.putObject(idx.name());
        entry.put("docs", docs.size());
        entry.put("copied_at", at.toString());
        ObjectNode files = entry.putObject("files");
        files.put(SearchIndex.SETTINGS_FILE, sha256(settings));
        files.put(SearchIndex.SNAPSHOT_FILE, sha256(dir.resolve(SearchIndex.SNAPSHOT_FILE)));
        fsync(dir.getParent());
      }
      Path manifestFile = tmp.resolve("manifest.json");
      Files.write(manifestFile, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest));
      fsync(manifestFile);
      fsync(tmp);
      Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
      fsync(root);
      @SuppressWarnings("unchecked")
      Map<String, Object> out = JSON.convertValue(manifest, Map.class);
      return out;
    } catch (IOException | RuntimeException e) {
      deleteTree(tmp);
      throw e;
    }
  }

  /** Checks the manifest, every file's SHA-256 and every snapshot's CRC; returns the manifest. */
  public static Map<String, Object> verify(Path backup) throws IOException {
    JsonNode manifest = manifest(backup);
    for (var it = manifest.get("indices").fields(); it.hasNext(); ) {
      var e = it.next();
      Path dir = backup.resolve("indices").resolve(e.getKey());
      for (var f = e.getValue().path("files").fields(); f.hasNext(); ) {
        var file = f.next();
        Path p = dir.resolve(file.getKey());
        if (!Files.isRegularFile(p)) {
          throw new InvalidBackupException("backup " + backup + " is missing " + p);
        }
        if (!sha256(p).equals(file.getValue().asText())) {
          throw new InvalidBackupException("checksum mismatch for " + p);
        }
      }
      int docs = SnapshotStore.read(dir.resolve(SearchIndex.SNAPSHOT_FILE)).size();
      if (docs != e.getValue().path("docs").asInt(-1)) {
        throw new InvalidBackupException("index [" + e.getKey() + "] has " + docs
            + " documents, the manifest says " + e.getValue().path("docs"));
      }
    }
    @SuppressWarnings("unchecked")
    Map<String, Object> out = JSON.convertValue(manifest, Map.class);
    return out;
  }

  /** Lists backups under {@code root} with their manifests (invalid ones report an error). */
  public static List<Map<String, Object>> list(Path root) throws IOException {
    List<Map<String, Object>> out = new ArrayList<>();
    if (!Files.isDirectory(root)) {
      return out;
    }
    try (var dirs = Files.list(root)) {
      for (Path d : dirs.filter(Files::isDirectory).sorted().toList()) {
        if (d.getFileName().toString().startsWith(".tmp-")) {
          continue;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", d.getFileName().toString());
        try {
          JsonNode manifest = manifest(d);
          m.put("created_at", manifest.path("created_at").asText());
          List<String> names = new ArrayList<>();
          manifest.get("indices").fieldNames().forEachRemaining(names::add);
          m.put("indices", names);
        } catch (IOException e) {
          m.put("error", e.getMessage());
        }
        out.add(m);
      }
    }
    return out;
  }

  /**
   * Restores {@code index} from {@code backup} as a new index named {@code as}, after full
   * verification. Fails if {@code as} exists. The data is loaded into a staging index and only
   * promoted once complete.
   */
  public static SearchIndex restore(SearchEngine engine, Path backup, String index, String as)
      throws IOException {
    JsonNode manifest = manifest(backup);
    if (!manifest.path("indices").has(index)) {
      throw new IllegalArgumentException("backup " + backup.getFileName() + " has no index ["
          + index + "]");
    }
    verify(backup);
    if (engine.exists(as)) {
      throw new SearchEngine.IndexAlreadyExistsException(as);
    }
    Path dir = backup.resolve("indices").resolve(index);
    IndexSettings settings = SearchIndex.readSettings(dir);
    List<io.vse.engine.Document> docs = SnapshotStore.read(dir.resolve(SearchIndex.SNAPSHOT_FILE));
    SearchIndex staging = engine.createStaging(as, settings);
    try {
      for (int i = 0; i < docs.size(); i += 1000) {
        List<BulkOp> batch = new ArrayList<>();
        for (io.vse.engine.Document d : docs.subList(i, Math.min(docs.size(), i + 1000))) {
          batch.add(new BulkOp.Index(d));
        }
        List<String> errors = staging.bulk(batch);
        for (String err : errors) {
          if (err != null) {
            throw new InvalidBackupException("document rejected during restore: " + err);
          }
        }
      }
      staging.flush();
      return engine.promote(staging.name(), as, false);
    } catch (IOException | RuntimeException e) {
      try {
        if (engine.exists(staging.name())) {
          engine.delete(staging.name());
        }
      } catch (IOException | RuntimeException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  private static JsonNode manifest(Path backup) throws IOException {
    Path file = backup.resolve("manifest.json");
    if (!Files.isRegularFile(file)) {
      throw new InvalidBackupException("no manifest.json in " + backup
          + " (incomplete or not a backup)");
    }
    JsonNode m;
    try {
      m = JSON.readTree(file.toFile());
    } catch (IOException e) {
      throw new InvalidBackupException("unreadable manifest in " + backup + ": " + e.getMessage());
    }
    if (m == null || m.path("format").asInt() != FORMAT || !m.path("indices").isObject()) {
      throw new InvalidBackupException("unsupported or malformed manifest in " + backup);
    }
    return m;
  }

  static String sha256(Path file) throws IOException {
    try (InputStream in = new DigestInputStream(Files.newInputStream(file),
        MessageDigest.getInstance("SHA-256"))) {
      in.transferTo(java.io.OutputStream.nullOutputStream());
      return HexFormat.of().formatHex(((DigestInputStream) in).getMessageDigest().digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void fsync(Path p) {
    try (FileChannel ch = FileChannel.open(p, StandardOpenOption.READ)) {
      ch.force(true);
    } catch (IOException e) {
      // directories cannot be opened for fsync on every platform; file renames stay atomic
    }
  }

  private static void deleteTree(Path p) {
    if (!Files.exists(p)) {
      return;
    }
    try (var paths = Files.walk(p)) {
      for (Path x : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(x);
      }
    } catch (IOException ignored) {
      // a leftover .tmp-* directory is harmless and listed nowhere
    }
  }
}
