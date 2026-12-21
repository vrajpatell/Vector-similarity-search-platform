package io.vse.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.vse.core.IndexStats;
import io.vse.core.ScoredDoc;
import io.vse.core.SearchParams;
import io.vse.core.TopDocs;
import io.vse.core.VectorIndex;
import io.vse.search.Filter;
import io.vse.search.HybridFusion;
import io.vse.search.KnnQuery;
import io.vse.search.SearchRequest;
import io.vse.search.SearchRequest.Fusion;
import io.vse.search.SearchResponse;
import io.vse.storage.DocumentCodec;
import io.vse.storage.SnapshotStore;
import io.vse.storage.WriteAheadLog;
import io.vse.text.Bm25Index;
import io.vse.util.ConcurrentBitSet;
import io.vse.util.PagedArray;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * One searchable index: documents, a vector index, a BM25 index, keyword postings for filters,
 * tombstones for deletes, and a write-ahead log plus snapshot for durability.
 *
 * <h2>Concurrency model</h2>
 * Index, delete and search operations all run concurrently under the <em>read</em> side of a
 * read/write lock; the data structures underneath are individually thread safe. The
 * <em>write</em> side is taken only by maintenance operations that swap state wholesale (flush,
 * force merge, close), which keeps those simple and makes them atomic w.r.t. reads.
 *
 * <h2>Updates and deletes</h2>
 * Like Lucene, documents are never modified in place: an update indexes a new ordinal and
 * tombstones the old one. Tombstoned ordinals are filtered out at query time and physically
 * removed by {@link #forceMerge()}, which rebuilds the structures from live documents.
 *
 * <h2>Ordering concurrent writes</h2>
 * Every write gets a sequence number when it is appended to the write-ahead log, inside the log's
 * lock, so sequence order is log order. Each id remembers the sequence number of the write that
 * last changed it, and a write only takes effect if its number is larger. Two concurrent writes
 * to one id therefore leave the in-memory state exactly as replaying the log would, whichever
 * thread finishes first (the same idea as Elasticsearch's per-document {@code _seq_no}). Deletes
 * leave a small tombstone entry so that an older write that arrives late cannot resurrect the
 * document; tombstones are dropped when a flush or force merge rebuilds state under the write
 * lock, when no write can be in flight.
 */
public final class SearchIndex implements Closeable {

  private static final System.Logger LOG = System.getLogger(SearchIndex.class.getName());
  private static final ObjectMapper JSON = new ObjectMapper();
  static final String SETTINGS_FILE = "settings.json";
  static final String SNAPSHOT_FILE = "snapshot.bin";
  static final String WAL_FILE = "translog.wal";

  private volatile String name; // changes only when an in-memory staging index is promoted
  private final IndexSettings settings;
  private final Path dir;
  private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
  private volatile State state;
  private final WriteAheadLog wal;
  private volatile boolean closed;
  private long recoveredSeq;

  /** Sequence numbers for in-memory indices; persistent ones take them from the WAL. */
  private final java.util.concurrent.atomic.AtomicLong memorySeq = new java.util.concurrent.atomic.AtomicLong();
  /** Writes recovered from a snapshot are older than anything in the log. */
  private static final long SNAPSHOT_SEQ = -1;

  /**
   * Test hook, run after a write is in the log and before it is applied in memory: the window in
   * which concurrent writes to one id can reorder. Tests use it to make that race deterministic.
   */
  static volatile Runnable afterLogHook;

  private final LongAdder indexOps = new LongAdder();
  private final LongAdder deleteOps = new LongAdder();
  private final LongAdder searchOps = new LongAdder();
  private final LongAdder searchMicros = new LongAdder();
  private final LongAdder snapshots = new LongAdder();
  private final LongAdder snapshotFailures = new LongAdder();
  private volatile long lastSnapshotMillis = -1;
  private volatile long lastSnapshotAt;

  /**
   * What an id currently maps to: a live ordinal, or ({@code ord == DELETED}) a tombstone. In both
   * cases {@code seq} is the sequence number of the write that produced it.
   */
  private record Slot(int ord, long seq) {
    static final int DELETED = -1;

    boolean live() {
      return ord != DELETED;
    }
  }

  /** Everything that is rebuilt by a force merge. */
  private static final class State {
    final VectorIndex vectors;
    final Bm25Index text = new Bm25Index();
    final PagedArray<Document> docs = new PagedArray<>();
    final ConcurrentHashMap<String, Slot> ids = new ConcurrentHashMap<>();
    final AtomicInteger liveCount = new AtomicInteger();
    final ConcurrentBitSet deleted = new ConcurrentBitSet();
    final AtomicInteger deletedCount = new AtomicInteger();
    final AtomicInteger nextOrd = new AtomicInteger();
    final MetadataIndex metadata = new MetadataIndex();

    State(IndexSettings settings) {
      this.vectors = settings.newVectorIndex();
    }

    /**
     * Indexes {@code d} as the write with sequence number {@code seq}. If the id has already
     * been changed by a later write, the document is still added (its ordinal is allocated
     * before the comparison) but tombstoned at once, so it never becomes the id's live version.
     */
    void apply(Document d, long seq) {
      Slot current = ids.get(d.id());
      if (current != null && current.seq() > seq) {
        return; // fast path: a newer write already won
      }
      int ord = nextOrd.getAndIncrement();
      docs.set(ord, d);
      metadata.add(ord, d.fields());
      if (d.text() != null) {
        text.add(ord, d.text());
      }
      if (d.vector() != null) {
        vectors.add(ord, d.vector());
      }
      ids.compute(d.id(), (id, previous) -> {
        if (previous != null && previous.seq() > seq) {
          tombstone(ord); // lost the race to a newer write: never visible as this id
          return previous;
        }
        if (previous != null && previous.live()) {
          tombstone(previous.ord());
        } else {
          liveCount.incrementAndGet();
        }
        return new Slot(ord, seq);
      });
    }

    /** Deletes {@code id} as the write with sequence number {@code seq}. */
    boolean delete(String id, long seq) {
      boolean[] removedLive = new boolean[1];
      ids.compute(id, (k, previous) -> {
        if (previous != null && previous.seq() > seq) {
          return previous; // a newer write already decided this id's fate
        }
        if (previous != null && previous.live()) {
          tombstone(previous.ord());
          liveCount.decrementAndGet();
          removedLive[0] = true;
        }
        return new Slot(Slot.DELETED, seq);
      });
      return removedLive[0];
    }

    Integer liveOrd(String id) {
      Slot slot = ids.get(id);
      return slot == null || !slot.live() ? null : slot.ord();
    }

    void tombstone(int ord) {
      if (deleted.set(ord)) {
        deletedCount.incrementAndGet();
        Document d = docs.get(ord);
        if (d != null) {
          text.remove(ord, d.text()); // keep BM25 statistics over live documents only
        }
      }
    }

    List<Document> liveDocs() {
      int max = nextOrd.get();
      List<Document> live = new ArrayList<>(liveCount.get());
      for (int ord = 0; ord < max; ord++) {
        Document d = docs.get(ord);
        if (d != null && !deleted.get(ord)) {
          live.add(d);
        }
      }
      return live;
    }
  }

  private SearchIndex(String name, IndexSettings settings, Path dir) throws IOException {
    this.name = name;
    this.settings = settings;
    this.dir = dir;
    this.state = new State(settings);
    if (dir != null) {
      Files.createDirectories(dir);
      Path settingsFile = dir.resolve(SETTINGS_FILE);
      if (!Files.exists(settingsFile)) {
        JSON.writerWithDefaultPrettyPrinter().writeValue(settingsFile.toFile(),
            settings.toJson(JSON));
      }
      recover();
      this.wal = new WriteAheadLog(dir.resolve(WAL_FILE), settings.durability(), 1_000,
          recoveredSeq);
    } else {
      this.wal = null;
    }
  }

  /** Creates or opens a persistent index rooted at {@code dir}, replaying snapshot + WAL. */
  public static SearchIndex open(String name, IndexSettings settings, Path dir) throws IOException {
    return new SearchIndex(name, settings, dir);
  }

  /** A non-persistent index (tests, benchmarks). */
  public static SearchIndex inMemory(String name, IndexSettings settings) {
    try {
      return new SearchIndex(name, settings, null);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static IndexSettings readSettings(Path dir) throws IOException {
    return IndexSettings.fromJson(JSON.readTree(dir.resolve(SETTINGS_FILE).toFile()));
  }

  private void recover() throws IOException {
    long t0 = System.nanoTime();
    if (SnapshotStore.removeInterrupted(dir.resolve(SNAPSHOT_FILE))) {
      LOG.log(System.Logger.Level.WARNING, "index [{0}]: removed a snapshot that was interrupted "
          + "before it replaced the previous one; recovering from that snapshot and the log", name);
    }
    List<Document> snapshot = SnapshotStore.read(dir.resolve(SNAPSHOT_FILE));
    State s = state;
    snapshot.parallelStream().forEach(d -> s.apply(d, SNAPSHOT_SEQ)); // ids are unique here
    long[] seq = {0};
    long replayed = WriteAheadLog.replay(dir.resolve(WAL_FILE), e -> {
      switch (e.op()) {
        case WriteAheadLog.OP_INDEX -> s.apply(DocumentCodec.decode(e.payload()), seq[0]++);
        case WriteAheadLog.OP_DELETE ->
            s.delete(new String(e.payload(), StandardCharsets.UTF_8), seq[0]++);
        default -> throw new IllegalStateException("unknown wal op " + e.op());
      }
    });
    recoveredSeq = seq[0];
    LOG.log(System.Logger.Level.INFO, "recovered index [{0}]: {1} docs from snapshot, {2} wal ops "
        + "replayed in {3} ms", name, snapshot.size(), replayed, (System.nanoTime() - t0) / 1_000_000);
  }

  public String name() {
    return name;
  }

  public IndexSettings settings() {
    return settings;
  }

  // ---------------------------------------------------------------------------------------------
  // Writes
  // ---------------------------------------------------------------------------------------------

  /**
   * Set by the engine: returns why new documents cannot be accepted (e.g. the disk is nearly
   * full), or null. Deletes are still accepted, as they free space after the next flush.
   */
  private volatile java.util.function.Supplier<String> writeBlock = () -> null;

  void setWriteBlock(java.util.function.Supplier<String> block) {
    this.writeBlock = block;
  }

  private void checkWritable() {
    String reason = writeBlock.get();
    if (reason != null) {
      throw new WritesBlockedException("index [" + name + "] is not accepting documents: " + reason);
    }
  }

  /** New documents are refused for an operational reason; the client may retry later. */
  public static final class WritesBlockedException extends RuntimeException {
    public WritesBlockedException(String message) {
      super(message);
    }
  }

  public void index(Document doc) {
    validate(doc);
    checkWritable();
    lock.readLock().lock();
    try {
      ensureOpen();
      long seq = wal != null ? wal.append(WriteAheadLog.OP_INDEX, DocumentCodec.encode(doc))
          : memorySeq.getAndIncrement();
      runAfterLogHook();
      state.apply(doc, seq);
      indexOps.increment();
    } finally {
      lock.readLock().unlock();
    }
  }

  public boolean delete(String id) {
    lock.readLock().lock();
    try {
      ensureOpen();
      long seq = wal != null ? wal.append(WriteAheadLog.OP_DELETE, id.getBytes(StandardCharsets.UTF_8))
          : memorySeq.getAndIncrement();
      runAfterLogHook();
      deleteOps.increment();
      return state.delete(id, seq);
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * Applies a batch: one WAL write + one fsync for the whole batch, then documents are applied
   * in parallel (the vector index supports concurrent inserts). Each operation carries its own
   * sequence number, so a batch that touches one id several times still ends with the last
   * operation's result, as replay would.
   *
   * @return per-op error message, or null for success, in request order
   */
  public List<String> bulk(List<BulkOp> ops) {
    if (ops.stream().anyMatch(op -> op instanceof BulkOp.Index)) {
      checkWritable();
    }
    String[] errors = new String[ops.size()];
    List<Integer> valid = new ArrayList<>(ops.size());
    for (int i = 0; i < ops.size(); i++) {
      try {
        if (ops.get(i) instanceof BulkOp.Index ix) {
          validate(ix.doc());
        }
        valid.add(i);
      } catch (IllegalArgumentException e) {
        errors[i] = e.getMessage();
      }
    }
    lock.readLock().lock();
    try {
      ensureOpen();
      long firstSeq;
      if (wal != null) {
        List<WriteAheadLog.Entry> entries = new ArrayList<>(valid.size());
        for (int i : valid) {
          entries.add(switch (ops.get(i)) {
            case BulkOp.Index ix -> new WriteAheadLog.Entry(WriteAheadLog.OP_INDEX,
                DocumentCodec.encode(ix.doc()));
            case BulkOp.Delete del -> new WriteAheadLog.Entry(WriteAheadLog.OP_DELETE,
                del.id().getBytes(StandardCharsets.UTF_8));
          });
        }
        firstSeq = wal.appendAll(entries);
      } else {
        firstSeq = memorySeq.getAndAdd(valid.size());
      }
      State s = state;
      java.util.stream.IntStream.range(0, valid.size()).parallel().forEach(j -> {
        int i = valid.get(j);
        long seq = firstSeq + j;
        try {
          switch (ops.get(i)) {
            case BulkOp.Index ix -> {
              s.apply(ix.doc(), seq);
              indexOps.increment();
            }
            case BulkOp.Delete del -> {
              s.delete(del.id(), seq);
              deleteOps.increment();
            }
          }
        } catch (RuntimeException e) {
          errors[i] = e.getMessage();
        }
      });
    } finally {
      lock.readLock().unlock();
    }
    return java.util.Arrays.asList(errors);
  }

  private static void runAfterLogHook() {
    Runnable hook = afterLogHook;
    if (hook != null) {
      hook.run();
    }
  }

  private void validate(Document doc) {
    if (doc.vector() != null && doc.vector().length != settings.dims()) {
      throw new IllegalArgumentException("document [" + doc.id() + "] has a vector with "
          + doc.vector().length + " dims, index [" + name + "] expects " + settings.dims());
    }
    if (doc.vector() == null && doc.text() == null) {
      throw new IllegalArgumentException("document [" + doc.id() + "] has neither [vector] nor [text]");
    }
    if (doc.vector() != null) {
      settings.similarity().prepare(doc.vector()); // rejects NaN/Inf and zero vectors for cosine
    }
    for (Map.Entry<String, Object> f : doc.fields().entrySet()) {
      requireFinite(doc.id(), f.getKey(), f.getValue());
    }
  }

  /**
   * NaN and infinite numbers are rejected: JSON has no representation for them, so the WAL and
   * snapshots would store them as strings and a restart would silently change the document.
   */
  private static void requireFinite(String id, String field, Object v) {
    if (v instanceof Double d && !Double.isFinite(d) || v instanceof Float x && !Float.isFinite(x)) {
      throw new IllegalArgumentException("document [" + id + "] field [" + field
          + "] holds a non-finite number (" + v + "), which cannot be stored");
    } else if (v instanceof List<?> l) {
      for (Object x : l) {
        requireFinite(id, field, x);
      }
    } else if (v instanceof Map<?, ?> m) {
      for (Map.Entry<?, ?> e : m.entrySet()) {
        requireFinite(id, field + "." + e.getKey(), e.getValue());
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Reads
  // ---------------------------------------------------------------------------------------------

  public Document get(String id) {
    lock.readLock().lock();
    try {
      State s = state;
      Integer ord = s.liveOrd(id);
      return ord == null ? null : s.docs.get(ord);
    } finally {
      lock.readLock().unlock();
    }
  }

  public SearchResponse search(SearchRequest req) {
    if (req.knn() != null && req.knn().vector().length != settings.dims()) {
      throw new IllegalArgumentException("query vector has " + req.knn().vector().length
          + " dims, index [" + name + "] has " + settings.dims());
    }
    long t0 = System.nanoTime();
    lock.readLock().lock();
    try {
      ensureOpen();
      State s = state;
      int max = s.nextOrd.get();
      BitSet filter = null;
      int filterMatches = -1;
      if (req.filter() != null) {
        filter = liveMatches(s, req.filter(), max);
        filterMatches = filter.cardinality();
      } else if (s.deletedCount.get() > 0) {
        filter = new BitSet(max);
        filter.set(0, max);
        filter.andNot(s.deleted.snapshot(max));
      }

      boolean hybrid = req.knn() != null && req.text() != null;
      int window = switch (req.fusion()) {
        case Fusion.Rrf r -> r.windowSize();
        case Fusion.Linear l -> l.windowSize();
      };
      window = Math.max(window, req.size());

      TopDocs knnTop = null;
      if (req.knn() != null) {
        KnnQuery knn = req.knn();
        SearchParams params = knn.params();
        if (params.numCandidates() < knn.k()) {
          params = params.withNumCandidates(knn.k());
        }
        knnTop = s.vectors.search(knn.vector(), knn.k(), params, filter);
      }
      Bm25Index.Result textResult = req.text() == null ? null
          : s.text.searchWithMatches(req.text(), hybrid ? window : req.size(), filter);
      List<ScoredDoc> textTop = textResult == null ? null : textResult.hits();

      List<ScoredDoc> ranked;
      String fusionName = null;
      if (hybrid) {
        List<List<ScoredDoc>> lists = List.of(knnTop.hits(), textTop);
        ranked = switch (req.fusion()) {
          case Fusion.Rrf r -> {
            fusionName = "rrf(rank_constant=" + r.rankConstant() + ")";
            yield HybridFusion.rrf(lists, r.rankConstant(), req.size());
          }
          case Fusion.Linear l -> {
            fusionName = "linear(" + l.vectorWeight() + "*knn + " + l.textWeight() + "*bm25)";
            yield HybridFusion.linear(lists, new float[] {l.vectorWeight(), l.textWeight()},
                req.size());
          }
        };
      } else {
        ranked = knnTop != null ? knnTop.hits() : textTop;
      }

      List<SearchResponse.Hit> hits = new ArrayList<>(Math.min(ranked.size(), req.size()));
      Set<String> seenIds = new HashSet<>();
      for (ScoredDoc d : ranked) {
        if (hits.size() >= req.size()) {
          break;
        }
        Document doc = s.docs.get(d.ord());
        if (doc == null || !seenIds.add(doc.id())) {
          continue; // in-flight update can briefly expose two ordinals for one id
        }
        hits.add(new SearchResponse.Hit(doc.id(), d.score(),
            req.includeSource() ? source(doc) : null));
      }
      long micros = (System.nanoTime() - t0) / 1_000;
      searchOps.increment();
      searchMicros.add(micros);
      return new SearchResponse(micros, totalHits(knnTop, textResult), hits, new SearchResponse.Profile(
          knnTop == null ? null : knnTop.strategy(),
          knnTop == null ? 0 : knnTop.visited(),
          filterMatches,
          knnTop == null ? 0 : knnTop.hits().size(),
          textTop == null ? 0 : textTop.size(),
          fusionName));
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * The number of documents that matched, which is what {@code hits.total} reports, as opposed
   * to how many were returned. Text matching is exact (every live document containing a query
   * term, after filters). kNN has no notion of matching beyond the {@code k} neighbours it found,
   * so like Elasticsearch it counts those. A hybrid query counts the union of both sets.
   */
  private static long totalHits(TopDocs knnTop, Bm25Index.Result text) {
    if (text == null) {
      return knnTop == null ? 0 : knnTop.hits().size();
    }
    long total = text.matches().cardinality();
    if (knnTop != null) {
      for (ScoredDoc d : knnTop.hits()) {
        if (!text.matches().get(d.ord())) {
          total++;
        }
      }
    }
    return total;
  }

  static Map<String, Object> source(Document doc) {
    Map<String, Object> src = new LinkedHashMap<>();
    if (doc.text() != null) {
      src.put("text", doc.text());
    }
    src.putAll(doc.fields());
    return src;
  }

  // ---------------------------------------------------------------------------------------------
  // Filters
  // ---------------------------------------------------------------------------------------------

  /** Ordinals of live documents matching {@code f}. */
  private BitSet liveMatches(State s, Filter f, int max) {
    BitSet out = evaluate(s, f, max);
    out.andNot(s.deleted.snapshot(max));
    return out;
  }

  /** Ids of the live documents matching {@code f}; the same evaluation searches use. */
  java.util.Set<String> matchingIds(Filter f) {
    lock.readLock().lock();
    try {
      ensureOpen();
      State s = state;
      int max = s.nextOrd.get();
      java.util.Set<String> ids = new java.util.HashSet<>();
      BitSet bits = liveMatches(s, f, max);
      for (int ord = bits.nextSetBit(0); ord >= 0; ord = bits.nextSetBit(ord + 1)) {
        ids.add(s.docs.get(ord).id());
      }
      return ids;
    } finally {
      lock.readLock().unlock();
    }
  }

  private BitSet evaluate(State s, Filter f, int max) {
    return switch (f) {
      case Filter.Term t -> s.metadata.term(t.field(), t.value(), max);
      case Filter.Terms t -> {
        BitSet out = new BitSet(max);
        for (Object v : t.values()) {
          s.metadata.orTerm(out, t.field(), v, max);
        }
        yield out;
      }
      case Filter.Range r -> s.metadata.range(r.field(), r.gte(), r.gt(), r.lte(), r.lt(), max);
      case Filter.Exists e -> {
        BitSet out = s.metadata.exists(e.field(), max);
        if ("text".equals(e.field()) || "vector".equals(e.field())) {
          boolean text = "text".equals(e.field());
          out.or(scan(s, max, doc -> text ? doc.text() != null : doc.vector() != null));
        }
        yield out;
      }
      case Filter.Bool b -> {
        BitSet out = new BitSet(max);
        out.set(0, max);
        for (Filter m : b.must()) {
          out.and(evaluate(s, m, max));
        }
        if (!b.should().isEmpty()) {
          BitSet any = new BitSet(max);
          for (Filter sh : b.should()) {
            any.or(evaluate(s, sh, max));
          }
          out.and(any);
        }
        for (Filter mn : b.mustNot()) {
          out.andNot(evaluate(s, mn, max));
        }
        yield out;
      }
    };
  }

  private static BitSet scan(State s, int max, java.util.function.Predicate<Document> p) {
    BitSet out = new BitSet(max);
    for (int ord = 0; ord < max; ord++) {
      Document d = s.docs.get(ord);
      if (d != null && p.test(d)) {
        out.set(ord);
      }
    }
    return out;
  }

  // ---------------------------------------------------------------------------------------------
  // Maintenance
  // ---------------------------------------------------------------------------------------------

  /** Writes a snapshot of live documents and truncates the WAL. */
  public void flush() throws IOException {
    if (dir == null) {
      return;
    }
    lock.writeLock().lock();
    try {
      ensureOpen();
      flushLocked();
    } finally {
      lock.writeLock().unlock();
    }
  }

  private void flushLocked() throws IOException {
    long t0 = System.nanoTime();
    List<Document> live = state.liveDocs();
    try {
      SnapshotStore.write(dir.resolve(SNAPSHOT_FILE), live);
      wal.truncate();
    } catch (IOException | RuntimeException e) {
      snapshotFailures.increment();
      throw e;
    }
    snapshots.increment();
    lastSnapshotMillis = (System.nanoTime() - t0) / 1_000_000;
    lastSnapshotAt = System.currentTimeMillis();
    // The write lock is held, so no write is in flight: every future write has a larger sequence
    // number than any tombstone could guard against, and the tombstones can go.
    state.ids.values().removeIf(slot -> !slot.live());
    LOG.log(System.Logger.Level.INFO, "flushed index [{0}]: {1} docs in {2} ms", name,
        live.size(), (System.nanoTime() - t0) / 1_000_000);
  }

  /** Flushes only if the WAL has grown beyond {@code thresholdBytes}. */
  public void maybeFlush(long thresholdBytes) throws IOException {
    if (wal != null && !closed && wal.sizeInBytes() > thresholdBytes) {
      flush();
    }
  }

  /**
   * Rebuilds all structures from live documents, physically dropping tombstoned entries and
   * repairing graph quality degraded by many deletes. Equivalent to Lucene's force merge with
   * {@code expunge_deletes}.
   */
  public void forceMerge() throws IOException {
    lock.writeLock().lock();
    try {
      ensureOpen();
      List<Document> live = state.liveDocs();
      State fresh = new State(settings);
      live.parallelStream().forEach(d -> fresh.apply(d, SNAPSHOT_SEQ)); // no writes in flight
      state = fresh;
      if (dir != null) {
        flushLocked();
      }
    } finally {
      lock.writeLock().unlock();
    }
  }

  /**
   * The live documents at one instant, for backups: collected under the write lock, so no write
   * is half-applied, then released before any I/O. Documents are immutable, so the list stays
   * consistent while the caller writes it out.
   */
  List<Document> pointInTimeDocs() {
    lock.writeLock().lock();
    try {
      ensureOpen();
      return state.liveDocs();
    } finally {
      lock.writeLock().unlock();
    }
  }

  /** Renames an in-memory index (staging promotion); persistent indices are reopened instead. */
  void rename(String newName) {
    if (dir != null) {
      throw new IllegalStateException("persistent indices are renamed by moving their directory");
    }
    this.name = newName;
  }

  Path directory() {
    return dir;
  }

  public Map<String, Object> stats() {
    State s = state;
    IndexStats vs = s.vectors.stats();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("docs", Map.of("count", s.liveCount.get(), "deleted", s.deletedCount.get(),
        "max_ord", s.nextOrd.get()));
    Map<String, Object> vector = new LinkedHashMap<>();
    vector.put("index", vs.description());
    vector.put("count", vs.count());
    vector.put("raw_vector_bytes", vs.rawVectorBytes());
    vector.put("structure_bytes", vs.structureBytes());
    vector.put("hot_bytes", vs.hotBytes());
    m.put("vectors", vector);
    m.put("text", Map.of("docs", s.text.docCount(), "terms", s.text.termCount()));
    m.put("metadata", s.metadata.stats());
    long searches = searchOps.sum();
    m.put("operations", Map.of(
        "index_total", indexOps.sum(),
        "delete_total", deleteOps.sum(),
        "search_total", searches,
        "search_avg_micros", searches == 0 ? 0 : searchMicros.sum() / searches));
    if (wal != null) {
      m.put("translog", Map.of("size_bytes", wal.sizeInBytes(), "fsyncs", wal.fsyncCount(),
          "durability", settings.durability().name().toLowerCase()));
      long size = 0;
      try {
        Path snap = dir.resolve(SNAPSHOT_FILE);
        size = Files.exists(snap) ? Files.size(snap) : 0;
      } catch (IOException e) {
        size = -1;
      }
      Map<String, Object> snap = new LinkedHashMap<>();
      snap.put("count", snapshots.sum());
      snap.put("failures", snapshotFailures.sum());
      snap.put("last_duration_ms", lastSnapshotMillis);
      snap.put("last_success_epoch_ms", lastSnapshotAt);
      snap.put("size_bytes", size);
      m.put("snapshot", snap);
    }
    return m;
  }

  public int docCount() {
    return state.liveCount.get();
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("index [" + name + "] is closed");
    }
  }

  @Override
  public void close() throws IOException {
    lock.writeLock().lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      if (wal != null) {
        wal.close();
      }
    } finally {
      lock.writeLock().unlock();
    }
  }

  /** Closes and deletes all files of this index. */
  void destroy() throws IOException {
    close();
    if (dir != null && Files.exists(dir)) {
      try (var paths = Files.walk(dir)) {
        for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(p);
        }
      }
    }
  }
}
