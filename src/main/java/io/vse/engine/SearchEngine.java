package io.vse.engine;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Registry of named indices living under one data directory, plus background maintenance. */
public final class SearchEngine implements Closeable {

  private static final System.Logger LOG = System.getLogger(SearchEngine.class.getName());
  private static final Pattern VALID_NAME = Pattern.compile("[a-z0-9][a-z0-9_\\-.]{0,99}");

  private final Path dataDir;
  private final long flushThresholdBytes;
  private final ConcurrentHashMap<String, SearchIndex> indices = new ConcurrentHashMap<>();
  private final ScheduledExecutorService maintenance;

  /**
   * @param dataDir root directory, or {@code null} for a purely in-memory engine
   * @param flushThresholdBytes WAL size that triggers a background snapshot
   */
  public SearchEngine(Path dataDir, long flushThresholdBytes) throws IOException {
    this.dataDir = dataDir;
    this.flushThresholdBytes = flushThresholdBytes;
    if (dataDir != null) {
      Path root = dataDir.resolve("indices");
      Files.createDirectories(root);
      try (var dirs = Files.list(root)) {
        for (Path d : dirs.filter(Files::isDirectory).toList()) {
          String name = d.getFileName().toString();
          indices.put(name, SearchIndex.open(name, SearchIndex.readSettings(d), d));
        }
      }
    }
    maintenance = Executors.newSingleThreadScheduledExecutor(r -> {
      Thread t = new Thread(r, "engine-maintenance");
      t.setDaemon(true);
      return t;
    });
    maintenance.scheduleWithFixedDelay(this::backgroundFlush, 5, 5, TimeUnit.SECONDS);
  }

  public static SearchEngine inMemory() throws IOException {
    return new SearchEngine(null, Long.MAX_VALUE);
  }

  public SearchIndex create(String name, IndexSettings settings) throws IOException {
    if (!VALID_NAME.matcher(name).matches() || name.startsWith("_")) {
      throw new IllegalArgumentException("invalid index name [" + name
          + "]: must be lowercase alphanumerics, '-', '_' or '.', not starting with '_'");
    }
    synchronized (indices) {
      if (indices.containsKey(name)) {
        throw new IndexAlreadyExistsException(name);
      }
      SearchIndex index = dataDir == null ? SearchIndex.inMemory(name, settings)
          : SearchIndex.open(name, settings, dataDir.resolve("indices").resolve(name));
      indices.put(name, index);
      return index;
    }
  }

  public SearchIndex get(String name) {
    SearchIndex index = indices.get(name);
    if (index == null) {
      throw new IndexNotFoundException(name);
    }
    return index;
  }

  public boolean exists(String name) {
    return indices.containsKey(name);
  }

  public void delete(String name) throws IOException {
    synchronized (indices) {
      SearchIndex index = indices.remove(name);
      if (index == null) {
        throw new IndexNotFoundException(name);
      }
      index.destroy();
    }
  }

  public Collection<SearchIndex> all() {
    return new TreeMap<>(indices).values();
  }

  public Map<String, SearchIndex> snapshot() {
    return new TreeMap<>(indices);
  }

  private void backgroundFlush() {
    for (SearchIndex index : indices.values()) {
      try {
        index.maybeFlush(flushThresholdBytes);
      } catch (IOException | RuntimeException e) {
        LOG.log(System.Logger.Level.WARNING, "background flush of [" + index.name() + "] failed", e);
      }
    }
  }

  @Override
  public void close() throws IOException {
    maintenance.shutdownNow();
    for (SearchIndex index : indices.values()) {
      try {
        index.flush();
      } catch (IOException | RuntimeException e) {
        LOG.log(System.Logger.Level.WARNING, "flush on close of [" + index.name() + "] failed", e);
      }
      index.close();
    }
  }

  public static final class IndexNotFoundException extends RuntimeException {
    public IndexNotFoundException(String name) {
      super("no such index [" + name + "]");
    }
  }

  public static final class IndexAlreadyExistsException extends RuntimeException {
    public IndexAlreadyExistsException(String name) {
      super("index [" + name + "] already exists");
    }
  }
}
