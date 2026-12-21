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
  /** Indices whose files could not be opened, with the reason. Their files are left untouched. */
  private final ConcurrentHashMap<String, String> failed = new ConcurrentHashMap<>();
  private final ScheduledExecutorService maintenance;
  private final java.nio.channels.FileChannel lockChannel;
  private final java.nio.channels.FileLock dataLock;
  private volatile long minFreeDiskBytes = 512L << 20;
  private volatile java.util.function.LongSupplier freeSpace;
  private volatile long lastFreeBytes = -1;
  private volatile String diskBlock;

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
      // One process per data directory: a second writer would interleave WAL records.
      lockChannel = java.nio.channels.FileChannel.open(dataDir.resolve("node.lock"),
          java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
      java.nio.channels.FileLock acquired;
      try {
        acquired = lockChannel.tryLock();
      } catch (java.nio.channels.OverlappingFileLockException e) {
        acquired = null;
      }
      if (acquired == null) {
        lockChannel.close();
        throw new IOException("data directory " + dataDir.toAbsolutePath() + " is in use by "
            + "another vse process (node.lock is held)");
      }
      dataLock = acquired;
      Path store = dataDir;
      freeSpace = () -> {
        try {
          return Files.getFileStore(store).getUsableSpace();
        } catch (IOException e) {
          return -1;
        }
      };
      try (var dirs = Files.list(root)) {
        for (Path d : dirs.filter(Files::isDirectory).toList()) {
          String name = d.getFileName().toString();
          SearchIndex opened;
          try {
            opened = SearchIndex.open(name, SearchIndex.readSettings(d), d);
          } catch (IOException | RuntimeException e) {
            // Keep serving the other indices; leave this one's files exactly as they are.
            failed.put(name, String.valueOf(e.getMessage()));
            LOG.log(System.Logger.Level.ERROR, "index [" + name + "] failed to open and is "
                + "unavailable; its files were not modified. Restore it from a backup or repair "
                + "it, then restart.", e);
            continue;
          }
          opened.setWriteBlock(() -> diskBlock);
          indices.put(name, opened);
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
    else {
      lockChannel = null;
      dataLock = null;
      freeSpace = () -> -1;
    }
    checkDisk();
    maintenance = Executors.newSingleThreadScheduledExecutor(r -> {
      Thread t = new Thread(r, "engine-maintenance");
      t.setDaemon(true);
      return t;
    });
    maintenance.scheduleWithFixedDelay(this::backgroundFlush, 5, 5, TimeUnit.SECONDS);
    maintenance.scheduleWithFixedDelay(this::checkDisk, 1, 1, TimeUnit.SECONDS);
  }

  /**
   * Refuse new documents while the data directory's file system has less than {@code bytes}
   * free (0 disables the check). Reads, searches and deletes continue.
   */
  public void setMinFreeDiskBytes(long bytes) {
    this.minFreeDiskBytes = bytes;
    checkDisk();
  }

  /** Test hook: replaces the free-space probe. */
  void setFreeSpaceProbe(java.util.function.LongSupplier probe) {
    this.freeSpace = probe;
    checkDisk();
  }

  void checkDisk() {
    long free = freeSpace.getAsLong();
    lastFreeBytes = free;
    long min = minFreeDiskBytes;
    String block = free >= 0 && min > 0 && free < min
        ? "the data directory has " + (free >> 20) + " MiB free, below the " + (min >> 20)
            + " MiB minimum (--disk-min-free-mb)" : null;
    if (block != null && diskBlock == null) {
      LOG.log(System.Logger.Level.ERROR, "refusing new documents: " + block);
    } else if (block == null && diskBlock != null) {
      LOG.log(System.Logger.Level.INFO, "disk space recovered; accepting documents again");
    }
    diskBlock = block;
  }

  /** Disk state for health and stats: free bytes (-1 if unknown), minimum, and block reason. */
  public Map<String, Object> diskStats() {
    Map<String, Object> m = new java.util.LinkedHashMap<>();
    m.put("free_bytes", lastFreeBytes);
    m.put("min_free_bytes", minFreeDiskBytes);
    m.put("writes_blocked", diskBlock != null);
    if (diskBlock != null) {
      m.put("reason", diskBlock);
    }
    return m;
  }

  /** Indices that exist on disk but could not be opened, with the reason. */
  public Map<String, String> failedIndices() {
    return new TreeMap<>(failed);
  }

  public Path dataDir() {
    return dataDir;
  }

  private volatile Path backupDir;

  /** Where {@code /_backup} writes and reads backups; null disables the backup API. */
  public void setBackupDir(Path dir) {
    this.backupDir = dir;
  }

  public Path backupDir() {
    return backupDir;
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
    return createUnchecked(target + STAGING_MARK + suffix, settings);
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
      opened.setWriteBlock(() -> diskBlock);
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
    if (isStaging(name)) {
      // Startup treats such names as leftovers of an interrupted load and listings hide them.
      throw new IllegalArgumentException("invalid index name [" + name + "]: names containing ["
          + STAGING_MARK + "] are reserved for staging indices");
    }
    return createUnchecked(name, settings);
  }

  private SearchIndex createUnchecked(String name, IndexSettings settings) throws IOException {
    validateName(name);
    synchronized (indices) {
      if (indices.containsKey(name) || failed.containsKey(name)) {
        throw new IndexAlreadyExistsException(name);
      }
      SearchIndex index = dataDir == null ? SearchIndex.inMemory(name, settings)
          : SearchIndex.open(name, settings, dataDir.resolve("indices").resolve(name));
      index.setWriteBlock(() -> diskBlock);
      indices.put(name, index);
      return index;
    }
  }

  public SearchIndex get(String name) {
    SearchIndex index = indices.get(name);
    if (index == null && failed.containsKey(name)) {
      throw new IndexUnavailableException(name, failed.get(name));
    }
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
      if (failed.containsKey(name)) {
        throw new IndexUnavailableException(name, failed.get(name)
            + "; failed indices are never deleted through the API, remove their files by hand");
      }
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
    if (dataLock != null) {
      dataLock.release();
      lockChannel.close();
    }
  }

  /** The index exists on disk but failed to open (e.g. a corrupted snapshot or log). */
  public static final class IndexUnavailableException extends RuntimeException {
    public IndexUnavailableException(String name, String reason) {
      super("index [" + name + "] is unavailable: " + reason);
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
