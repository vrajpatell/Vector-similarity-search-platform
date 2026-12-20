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
 */
public final class SearchIndex implements Closeable {

  private static final System.Logger LOG = System.getLogger(SearchIndex.class.getName());
  private static final ObjectMapper JSON = new ObjectMapper();
  static final String SETTINGS_FILE = "settings.json";
  static final String SNAPSHOT_FILE = "snapshot.bin";
  static final String WAL_FILE = "translog.wal";

  private final String name;
  private final IndexSettings settings;
  private final Path dir;
  private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
  private volatile State state;
  private final WriteAheadLog wal;
  private volatile boolean closed;

  private final LongAdder indexOps = new LongAdder();
  private final LongAdder deleteOps = new LongAdder();
  private final LongAdder searchOps = new LongAdder();
  private final LongAdder searchMicros = new LongAdder();

  /** Everything that is rebuilt by a force merge. */
  private static final class State {
    final VectorIndex vectors;
    final Bm25Index text = new Bm25Index();
    final PagedArray<Document> docs = new PagedArray<>();
    final ConcurrentHashMap<String, Integer> ids = new ConcurrentHashMap<>();
    final ConcurrentBitSet deleted = new ConcurrentBitSet();
    final AtomicInteger deletedCount = new AtomicInteger();
    final AtomicInteger nextOrd = new AtomicInteger();
    final ConcurrentHashMap<String, ConcurrentHashMap<String, ConcurrentBitSet>> keywords =
        new ConcurrentHashMap<>();

    State(IndexSettings settings) {
      this.vectors = settings.newVectorIndex();
    }

    void apply(Document d) {
      int ord = nextOrd.getAndIncrement();
      docs.set(ord, d);
      for (Map.Entry<String, Object> f : d.fields().entrySet()) {
        for (String value : keywordValues(f.getValue())) {
          keywords.computeIfAbsent(f.getKey(), k -> new ConcurrentHashMap<>())
              .computeIfAbsent(value, v -> new ConcurrentBitSet()).set(ord);
        }
      }
      if (d.text() != null) {
        text.add(ord, d.text());
      }
      if (d.vector() != null) {
        vectors.add(ord, d.vector());
      }
      ids.compute(d.id(), (id, previous) -> {
        if (previous != null) {
          tombstone(previous);
        }
        return ord;
      });
    }

    boolean delete(String id) {
      Integer ord = ids.remove(id);
      if (ord == null) {
        return false;
      }
      tombstone(ord);
      return true;
    }

    void tombstone(int ord) {
      if (deleted.set(ord)) {
        deletedCount.incrementAndGet();
      }
    }

    List<Document> liveDocs() {
      int max = nextOrd.get();
      List<Document> live = new ArrayList<>(ids.size());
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
      this.wal = new WriteAheadLog(dir.resolve(WAL_FILE), settings.durability(), 1_000);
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
    List<Document> snapshot = SnapshotStore.read(dir.resolve(SNAPSHOT_FILE));
    State s = state;
    snapshot.parallelStream().forEach(s::apply); // ids are unique within a snapshot
    long replayed = WriteAheadLog.replay(dir.resolve(WAL_FILE), e -> {
      switch (e.op()) {
        case WriteAheadLog.OP_INDEX -> s.apply(DocumentCodec.decode(e.payload()));
        case WriteAheadLog.OP_DELETE -> s.delete(new String(e.payload(), StandardCharsets.UTF_8));
        default -> throw new IllegalStateException("unknown wal op " + e.op());
      }
    });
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

  public void index(Document doc) {
    validate(doc);
    lock.readLock().lock();
    try {
      ensureOpen();
      if (wal != null) {
        wal.append(WriteAheadLog.OP_INDEX, DocumentCodec.encode(doc));
      }
      state.apply(doc);
      indexOps.increment();
    } finally {
      lock.readLock().unlock();
    }
  }

  public boolean delete(String id) {
    lock.readLock().lock();
    try {
      ensureOpen();
      if (wal != null) {
        wal.append(WriteAheadLog.OP_DELETE, id.getBytes(StandardCharsets.UTF_8));
      }
      deleteOps.increment();
      return state.delete(id);
    } finally {
      lock.readLock().unlock();
    }
  }

  /**
   * Applies a batch: one WAL write + one fsync for the whole batch, then documents are applied
   * in parallel (the vector index supports concurrent inserts). Batches that touch the same id
   * more than once are applied sequentially to preserve per-id ordering.
   *
   * @return per-op error message, or null for success, in request order
   */
  public List<String> bulk(List<BulkOp> ops) {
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
        wal.appendAll(entries);
      }
      Set<String> seen = new HashSet<>();
      boolean distinct = valid.stream().allMatch(i -> seen.add(ops.get(i).id()));
      State s = state;
      (distinct ? valid.parallelStream() : valid.stream()).forEach(i -> {
        try {
          switch (ops.get(i)) {
            case BulkOp.Index ix -> {
              s.apply(ix.doc());
              indexOps.increment();
            }
            case BulkOp.Delete del -> {
              s.delete(del.id());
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
  }

  // ---------------------------------------------------------------------------------------------
  // Reads
  // ---------------------------------------------------------------------------------------------

  public Document get(String id) {
    lock.readLock().lock();
    try {
      State s = state;
      Integer ord = s.ids.get(id);
      return ord == null ? null : s.docs.get(ord);
    } finally {
      lock.readLock().unlock();
    }
  }

  public SearchResponse search(SearchRequest req) {
    long t0 = System.nanoTime();
    lock.readLock().lock();
    try {
      ensureOpen();
      State s = state;
      int max = s.nextOrd.get();
      BitSet filter = null;
      int filterMatches = -1;
      if (req.filter() != null) {
        filter = evaluate(s, req.filter(), max);
        filter.andNot(s.deleted.snapshot(max));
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
      List<ScoredDoc> textTop = req.text() == null ? null
          : s.text.search(req.text(), hybrid ? window : req.size(), filter);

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
      return new SearchResponse(micros, hits, new SearchResponse.Profile(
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

  private BitSet evaluate(State s, Filter f, int max) {
    return switch (f) {
      case Filter.Term t -> termBits(s, t.field(), t.value(), max);
      case Filter.Terms t -> {
        BitSet out = new BitSet(max);
        for (Object v : t.values()) {
          out.or(termBits(s, t.field(), v, max));
        }
        yield out;
      }
      case Filter.Range r -> scan(s, max, doc -> {
        for (Object v : values(doc.fields().get(r.field()))) {
          if (v instanceof Number num) {
            double x = num.doubleValue();
            if ((r.gte() == null || x >= r.gte()) && (r.gt() == null || x > r.gt())
                && (r.lte() == null || x <= r.lte()) && (r.lt() == null || x < r.lt())) {
              return true;
            }
          }
        }
        return false;
      });
      case Filter.Exists e -> scan(s, max, doc -> doc.fields().get(e.field()) != null
          || ("text".equals(e.field()) && doc.text() != null)
          || ("vector".equals(e.field()) && doc.vector() != null));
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

  private static BitSet termBits(State s, String field, Object value, int max) {
    Map<String, ConcurrentBitSet> postings = s.keywords.get(field);
    if (postings == null) {
      return new BitSet(max);
    }
    BitSet out = new BitSet(max);
    for (String key : keywordValues(value)) {
      ConcurrentBitSet bits = postings.get(key);
      if (bits != null) {
        out.or(bits.snapshot(max));
      }
    }
    return out;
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

  private static List<Object> values(Object v) {
    if (v == null) {
      return List.of();
    }
    if (v instanceof List<?> l) {
      return new ArrayList<>(l);
    }
    return List.of(v);
  }

  /** Normalizes scalar values to keyword terms, so 42, 42.0 and "42" all match each other. */
  static List<String> keywordValues(Object v) {
    List<String> out = new ArrayList<>();
    for (Object x : values(v)) {
      if (x instanceof Number n) {
        double d = n.doubleValue();
        out.add(d == Math.rint(d) && !Double.isInfinite(d) ? Long.toString((long) d)
            : Double.toString(d));
      } else if (x != null && !(x instanceof Map)) {
        out.add(x.toString());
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
    SnapshotStore.write(dir.resolve(SNAPSHOT_FILE), live);
    wal.truncate();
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
      live.parallelStream().forEach(fresh::apply);
      state = fresh;
      if (dir != null) {
        flushLocked();
      }
    } finally {
      lock.writeLock().unlock();
    }
  }

  public Map<String, Object> stats() {
    State s = state;
    IndexStats vs = s.vectors.stats();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("docs", Map.of("count", s.ids.size(), "deleted", s.deletedCount.get(),
        "max_ord", s.nextOrd.get()));
    Map<String, Object> vector = new LinkedHashMap<>();
    vector.put("index", vs.description());
    vector.put("count", vs.count());
    vector.put("raw_vector_bytes", vs.rawVectorBytes());
    vector.put("structure_bytes", vs.structureBytes());
    vector.put("hot_bytes", vs.hotBytes());
    m.put("vectors", vector);
    m.put("text", Map.of("docs", s.text.docCount(), "terms", s.text.termCount()));
    long searches = searchOps.sum();
    m.put("operations", Map.of(
        "index_total", indexOps.sum(),
        "delete_total", deleteOps.sum(),
        "search_total", searches,
        "search_avg_micros", searches == 0 ? 0 : searchMicros.sum() / searches));
    if (wal != null) {
      m.put("translog", Map.of("size_bytes", wal.sizeInBytes(), "fsyncs", wal.fsyncCount(),
          "durability", settings.durability().name().toLowerCase()));
    }
    return m;
  }

  public int docCount() {
    return state.ids.size();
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
