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
          if (isStaging(name)) {
            LOG.log(System.Logger.Level.WARNING, "index [" + name + "] is a staging index left "
                + "by an interrupted load; it was kept. Delete it once you have checked it.");
          }
        }
      }
      Path replaced = dataDir.resolve("replaced");
      if (Files.isDirectory(replaced)) {
        try (var left = Files.list(replaced)) {
          left.forEach(d -> LOG.log(System.Logger.Level.WARNING, "kept [" + d + "]: an index "
              + "moved aside by an interrupted replacement. Restore or delete it manually."));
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

  public static void validateName(String name) {
    if (name == null || !VALID_NAME.matcher(name).matches() || name.startsWith("_")) {
      throw new IllegalArgumentException("invalid index name [" + name
          + "]: must be lowercase alphanumerics, '-', '_' or '.', not starting with '_'");
    }
  }

  /** Whether {@code name} is a staging index created by {@link #createStaging}. */
  public static boolean isStaging(String name) {
    return name.contains(STAGING_MARK);
  }

  private static final String STAGING_MARK = ".staging-";

  /**
   * Creates an empty index under a unique staging name. Fill it, then either
   * {@link #promote} it to its target name or {@link #delete} it. Staging indices survive a
   * crash like any other index (their data is never discarded automatically); the startup log
   * lists any that are left over.
   */
  public SearchIndex createStaging(String target, IndexSettings settings) throws IOException {
    validateName(target);
    String suffix = Long.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextLong()
        & 0xffffffffL);
    return create(target + STAGING_MARK + suffix, settings);
  }

  /**
   * Makes the staging index {@code staging} available as {@code target}. If {@code target}
   * exists it is replaced only when {@code replace} is set; until the swap completes, readers
   * keep using the old index. For persistent engines the old directory is moved aside first and
   * moved back if the swap fails, so a failure never leaves the target without data.
   */
  public SearchIndex promote(String staging, String target, boolean replace) throws IOException {
    validateName(target);
    synchronized (indices) {
      SearchIndex next = indices.get(staging);
      if (next == null || !isStaging(staging)) {
        throw new IndexNotFoundException(staging);
      }
      SearchIndex previous = indices.get(target);
      if (previous != null && !replace) {
        throw new IndexAlreadyExistsException(target);
      }
      if (dataDir == null) {
        next.rename(target);
        indices.put(target, next);
        indices.remove(staging);
        if (previous != null) {
          previous.close();
        }
        return next;
      }
      Path root = dataDir.resolve("indices");
      Path targetDir = root.resolve(target);
      Path stagingDir = next.directory();
      Path aside = dataDir.resolve("replaced").resolve(target + "-" + System.currentTimeMillis());
      next.flush();
      next.close();
      if (previous != null) {
        previous.flush();
        previous.close();
        Files.createDirectories(aside.getParent());
        Files.move(targetDir, aside, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
      }
      try {
        Files.move(stagingDir, targetDir, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
      } catch (IOException e) {
        if (previous != null) {
          Files.move(aside, targetDir, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
          indices.put(target, SearchIndex.open(target, SearchIndex.readSettings(targetDir),
              targetDir));
        }
        indices.put(staging, SearchIndex.open(staging, SearchIndex.readSettings(stagingDir),
            stagingDir));
        throw e;
      }
      SearchIndex opened = SearchIndex.open(target, SearchIndex.readSettings(targetDir), targetDir);
      indices.put(target, opened);
      indices.remove(staging);
      if (previous != null) {
        deleteTree(aside);
      }
      return opened;
    }
  }

  private static void deleteTree(Path p) throws IOException {
    try (var paths = Files.walk(p)) {
      for (Path x : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(x);
      }
    }
  }

  public SearchIndex create(String name, IndexSettings settings) throws IOException {
    validateName(name);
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
