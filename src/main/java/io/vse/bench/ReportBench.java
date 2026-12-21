package io.vse.bench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.vse.Version;
import io.vse.core.FilterStrategy;
import io.vse.core.ScoredDoc;
import io.vse.core.SearchParams;
import io.vse.core.TopDocs;
import io.vse.core.VectorIndex;
import io.vse.core.VectorSimilarity;
import io.vse.engine.MetadataIndex;
import io.vse.index.ExactSearch;
import io.vse.index.FlatIndex;
import io.vse.index.hnsw.HnswConfig;
import io.vse.index.hnsw.HnswIndex;
import io.vse.index.ivf.IvfConfig;
import io.vse.index.ivf.IvfIndex;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

/**
 * Produces the machine-readable benchmark report checked by {@link ReportValidator}.
 *
 * <p>For each configuration ({@code n x dims}) it generates a deterministic gaussian mixture,
 * computes exact top-100 ground truth, and measures:
 *
 * <ul>
 *   <li>{@code core}: the exact scan, HNSW over an {@code ef} sweep, IVF int8 over an
 *       {@code nprobe} sweep, and filtered HNSW search with every strategy at each selectivity.
 *       Filters come from a real {@link MetadataIndex} range query over an integer attribute.
 *   <li>{@code planner}: a matrix that validates the {@code exact_cost_ratio x ef x m} planner.
 *       It covers clustered (spread 0.5: 80% of the variance is between clusters) and
 *       near-isotropic data (spread 10: under 1%), 1 and 4 threads, range filters (10k
 *       distinct values) and high-cardinality {@code terms} filters (unique values). Each AUTO
 *       row is compared with every forced strategy and with {@code exact_cost_ratio = 0} (the
 *       pre-v0.2 planner).
 * </ul>
 *
 * <p>Every row reports recall@1/10/100, QPS, p50/p95/p99, vectors scored per query, build time,
 * the index's estimated working set, retained heap, and the fraction of the timed window spent
 * in GC. Throughput depends on the machine; recall does not (up to HNSW's concurrent-build
 * nondeterminism).
 *
 * <pre>
 * java -cp target/vse.jar io.vse.bench.ReportBench --configs 5000x64,20000x64,100000x128 \
 *     --queries 300 --k 10 --threads 4 --suite core --out bench-report.json
 * </pre>
 */
public final class ReportBench {

  public static final String SCHEMA = "vse-bench-report/1";
  static final int[] EF = {10, 20, 50, 100, 200};
  static final int[] NPROBE = {4, 8, 16, 32};
  static final int TRUTH_K = 100;
  /** Cluster centres have unit variance per dimension; noise has {@code spread^2}. */
  static final float CORE_SPREAD = 1.5f;
  static final float[] PLANNER_SPREADS = {0.5f, 10f};
  private static final long MIN_MEASURE_NANOS = 400_000_000L;
  private static final long MIN_WARMUP_NANOS = 150_000_000L;
  private static final int MAX_PASSES = 20;

  private ReportBench() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> o = new LinkedHashMap<>();
    for (int i = 0; i + 1 < args.length; i += 2) {
      o.put(args[i].replaceFirst("^--", ""), args[i + 1]);
    }
    String json = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
        .writeValueAsString(run(o));
    if (o.containsKey("out")) {
      Files.writeString(Path.of(o.get("out")), json);
      System.err.println("wrote " + o.get("out"));
    } else {
      System.out.println(json);
    }
  }

  /** Runs the suites named by {@code o} (the command-line options without dashes). */
  public static Map<String, Object> run(Map<String, String> o) throws Exception {
    List<int[]> configs = new ArrayList<>();
    for (String c : o.getOrDefault("configs", "5000x64,20000x64,100000x128").split(",")) {
      String[] p = c.trim().split("x");
      configs.add(new int[] {Integer.parseInt(p[0]), Integer.parseInt(p[1])});
    }
    int queries = Integer.parseInt(o.getOrDefault("queries", "300"));
    int k = Integer.parseInt(o.getOrDefault("k", "10"));
    int threads = Integer.parseInt(o.getOrDefault("threads", "4"));
    long seed = Long.parseLong(o.getOrDefault("seed", "42"));
    String suite = o.getOrDefault("suite", "core");
    if (!List.of("core", "planner", "all").contains(suite)) {
      throw new IllegalArgumentException("--suite must be core, planner or all");
    }
    List<Double> selectivities = new ArrayList<>();
    for (String s : o.getOrDefault("selectivities", "0.5,0.2,0.05,0.005").split(",")) {
      selectivities.add(Double.parseDouble(s));
    }

    Map<String, Object> report = new LinkedHashMap<>();
    report.put("schema", SCHEMA);
    report.put("suite", suite);
    report.put("vse_version", Version.CURRENT);
    report.put("started_at", Instant.now().toString());
    report.put("environment", environment());
    report.put("parameters", Map.of("queries", queries, "k", k, "threads", threads, "seed", seed,
        "selectivities", selectivities, "ground_truth", "exact top-" + TRUTH_K));
    List<Map<String, Object>> out = new ArrayList<>();
    report.put("configs", out);
    for (int[] c : configs) {
      if (!suite.equals("planner")) {
        out.add(core(c[0], c[1], queries, k, threads, seed, selectivities));
      }
      if (!suite.equals("core")) {
        for (float spread : PLANNER_SPREADS) {
          out.add(planner(c[0], c[1], queries, k, seed, selectivities, spread));
        }
      }
    }
    report.put("finished_at", Instant.now().toString());
    return report;
  }

  static Map<String, Object> environment() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("java", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
    m.put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
    m.put("cores", Runtime.getRuntime().availableProcessors());
    m.put("max_heap_mb", Runtime.getRuntime().maxMemory() >> 20);
    m.put("gc", ManagementFactory.getGarbageCollectorMXBeans().stream()
        .map(GarbageCollectorMXBean::getName).toList());
    return m;
  }

  // -------------------------------------------------------------------------------------------
  // Data shared by both suites
  // -------------------------------------------------------------------------------------------

  /** One data set with its ground truth and a metadata attribute to filter on. */
  static final class Data {
    final String name;
    final int n;
    final int dims;
    final float spread;
    final int clusters;
    final float[][] base;
    final float[][] queries;
    final List<List<ScoredDoc>> truth; // top-100, unfiltered
    final int[] attr;                  // 10,000 distinct values, uniform
    final MetadataIndex metadata;
    final double metadataBuildMs;

    Data(int n, int dims, int queries, long seed, float spread) {
      this.n = n;
      this.dims = dims;
      this.spread = spread;
      this.clusters = Math.max(10, n / 500);
      this.name = n + "x" + dims;
      float[][] all = Datasets.gaussianMixture(n + queries, dims, clusters, spread, seed);
      this.base = Arrays.copyOfRange(all, 0, n);
      this.queries = Arrays.copyOfRange(all, n, n + queries);
      this.truth = Datasets.groundTruth(base, this.queries, TRUTH_K, VectorSimilarity.COSINE);
      SplittableRandom rnd = new SplittableRandom(seed + 7);
      attr = new int[n];
      metadata = new MetadataIndex();
      long t0 = System.nanoTime();
      for (int i = 0; i < n; i++) {
        attr[i] = rnd.nextInt(10_000);
        metadata.add(i, Map.of("attr", attr[i], "uid", "u" + i));
      }
      metadataBuildMs = (System.nanoTime() - t0) / 1e6;
    }

    /** Documents with {@code attr < selectivity * 10000}, from the metadata index's range query. */
    BitSet rangeFilter(double selectivity) {
      BitSet viaIndex = metadata.range("attr", null, null, null, selectivity * 10_000, n);
      BitSet brute = new BitSet(n);
      for (int i = 0; i < n; i++) {
        if (attr[i] < selectivity * 10_000) {
          brute.set(i);
        }
      }
      if (!viaIndex.equals(brute)) {
        throw new IllegalStateException("metadata range filter disagrees with brute force");
      }
      return viaIndex;
    }

    /** The same selectivity expressed as a {@code terms} filter over unique values. */
    BitSet uniqueTermsFilter(double selectivity, long seed) {
      SplittableRandom rnd = new SplittableRandom(seed + 11);
      int count = Math.max(1, (int) Math.round(n * selectivity));
      BitSet out = new BitSet(n);
      Set<Integer> picked = new HashSet<>();
      while (picked.size() < count) {
        picked.add(rnd.nextInt(n));
      }
      for (int i : picked) {
        metadata.orTerm(out, "uid", "u" + i, n);
      }
      if (out.cardinality() != count) {
        throw new IllegalStateException("terms filter returned " + out.cardinality());
      }
      return out;
    }

    List<List<ScoredDoc>> filteredTruth(BitSet filter) {
      float[][] prepared = new float[n][];
      IntStream.range(0, n).parallel().forEach(i -> prepared[i] = VectorSimilarity.COSINE.prepare(base[i]));
      return IntStream.range(0, queries.length).parallel()
          .mapToObj(q -> ExactSearch.search(VectorSimilarity.COSINE.prepare(queries[q]), TRUTH_K,
              n, i -> prepared[i], VectorSimilarity.COSINE, filter, "exact").hits())
          .toList();
    }

    Map<String, Object> describe() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("kind", "gaussian_mixture");
      m.put("clusters", clusters);
      m.put("spread", spread);
      double clusterShare = 1.0 / (1.0 + spread * (double) spread);
      m.put("cluster_variance_share", round(clusterShare, 3));
      m.put("shape", clusterShare >= 0.5 ? "clustered" : clusterShare >= 0.05 ? "mixed"
          : "near_isotropic");
      m.put("similarity", "cosine");
      return m;
    }
  }

  // -------------------------------------------------------------------------------------------
  // Core suite
  // -------------------------------------------------------------------------------------------

  static Map<String, Object> core(int n, int dims, int queries, int k, int threads, long seed,
      List<Double> selectivities) throws Exception {
    long t0 = System.nanoTime();
    System.err.printf("[core] %dx%d: generating data and exact ground truth%n", n, dims);
    Data d = new Data(n, dims, queries, seed, CORE_SPREAD);
    Map<String, Object> cfg = header(d, "core", queries, k, threads);
    List<Map<String, Object>> rows = new ArrayList<>();
    cfg.put("rows", rows);

    Measurer m = new Measurer(d, k, threads);
    long before = retainedHeap();
    FlatIndex flat = new FlatIndex(dims, VectorSimilarity.COSINE);
    double flatBuild = build(flat, d.base, threads);
    long flatHeap = retainedHeap() - before;
    rows.add(m.measure("ann", "Exact", "scan", "all", null, flat, flatBuild, flatHeap,
        SearchParams.defaults(k), null, d.truth));
    flat = null;

    before = retainedHeap();
    HnswIndex hnsw = new HnswIndex(dims, VectorSimilarity.COSINE, HnswConfig.of(16, 100));
    double hnswBuild = build(hnsw, d.base, threads);
    long hnswHeap = retainedHeap() - before;
    for (int ef : EF) {
      System.err.printf("[core] %s HNSW ef=%d%n", d.name, ef);
      rows.add(m.measure("ann", "HNSW", "ef", Integer.toString(ef), null, hnsw, hnswBuild,
          hnswHeap, SearchParams.defaults(k).withNumCandidates(Math.max(k, ef)), null, d.truth));
    }

    before = retainedHeap();
    int nlist = BenchmarkSpec.defaultNlist(n);
    IvfIndex ivf = new IvfIndex(dims, VectorSimilarity.COSINE, new IvfConfig(nlist, 8,
        IvfConfig.Quantization.INT8, Math.max(1, dims / 4), Math.min(n, nlist * 32), 5f, 10));
    double ivfBuild = build(ivf, d.base, threads);
    long ivfHeap = retainedHeap() - before;
    for (int nprobe : NPROBE) {
      System.err.printf("[core] %s IVF int8 nprobe=%d%n", d.name, nprobe);
      rows.add(m.measure("ann", "IVF int8", "nprobe", Integer.toString(nprobe), null, ivf,
          ivfBuild, ivfHeap, SearchParams.defaults(k).withNprobe(nprobe), null, d.truth));
    }
    ivf = null;

    for (double sel : selectivities) {
      BitSet filter = d.rangeFilter(sel);
      List<List<ScoredDoc>> ft = d.filteredTruth(filter);
      for (FilterStrategy s : FilterStrategy.values()) {
        System.err.printf(Locale.ROOT, "[core] %s filter %.1f%% %s%n", d.name, sel * 100, s);
        rows.add(m.measure("filter", "HNSW", "strategy", s.name().toLowerCase(Locale.ROOT), sel,
            hnsw, hnswBuild, hnswHeap, SearchParams.defaults(k).withNumCandidates(100)
                .withFilterStrategy(s), filter, ft));
      }
    }
    cfg.put("metadata", Map.of("fields", List.of("attr (10,000 distinct ints)", "uid (unique)"),
        "build_ms", round(d.metadataBuildMs, 1),
        "estimated_mb", round(d.metadata.estimatedBytes() / 1048576.0, 3)));
    cfg.put("elapsed_s", round((System.nanoTime() - t0) / 1e9, 1));
    return cfg;
  }

  // -------------------------------------------------------------------------------------------
  // Planner validation suite
  // -------------------------------------------------------------------------------------------

  static Map<String, Object> planner(int n, int dims, int queries, int k, long seed,
      List<Double> selectivities, float spread) throws Exception {
    long t0 = System.nanoTime();
    System.err.printf("[planner] %dx%d spread %.1f%n", n, dims, spread);
    Data d = new Data(n, dims, queries, seed, spread);
    Map<String, Object> cfg = header(d, "planner", queries, k, 0);
    List<Map<String, Object>> rows = new ArrayList<>();
    cfg.put("rows", rows);
    HnswIndex hnsw = new HnswIndex(dims, VectorSimilarity.COSINE, HnswConfig.of(16, 100));
    double build = build(hnsw, d.base, 4);
    HnswConfig legacy = new HnswConfig(16, 100, HnswConfig.DEFAULT.exactSelectivity(),
        HnswConfig.DEFAULT.twoHopSelectivity(), 0.0);
    HnswIndex hnswLegacy = new HnswIndex(dims, VectorSimilarity.COSINE, legacy);
    double legacyBuild = build(hnswLegacy, d.base, 4);
    for (int threads : new int[] {1, 4}) {
      Measurer m = new Measurer(d, k, threads);
      for (String filterKind : new String[] {"range", "unique_terms"}) {
        for (double sel : selectivities) {
          BitSet filter = filterKind.equals("range") ? d.rangeFilter(sel)
              : d.uniqueTermsFilter(sel, seed);
          List<List<ScoredDoc>> ft = d.filteredTruth(filter);
          SearchParams base = SearchParams.defaults(k).withNumCandidates(100);
          for (FilterStrategy s : FilterStrategy.values()) {
            Map<String, Object> r = m.measure("planner", "HNSW", "strategy",
                s.name().toLowerCase(Locale.ROOT), sel, hnsw, build, 0,
                base.withFilterStrategy(s), filter, ft);
            r.put("threads", threads);
            r.put("filter", filterKind);
            rows.add(r);
          }
          Map<String, Object> r = m.measure("planner", "HNSW exact_cost_ratio=0", "strategy",
              "auto", sel, hnswLegacy, legacyBuild, 0, base.withFilterStrategy(FilterStrategy.AUTO),
              filter, ft);
          r.put("threads", threads);
          r.put("filter", filterKind);
          rows.add(r);
          System.err.printf(Locale.ROOT, "[planner] %s spread %.1f t=%d %s %.1f%% done%n", d.name,
              spread, threads, filterKind, sel * 100);
        }
      }
    }
    cfg.put("elapsed_s", round((System.nanoTime() - t0) / 1e9, 1));
    return cfg;
  }

  private static Map<String, Object> header(Data d, String suite, int queries, int k,
      int threads) {
    Map<String, Object> cfg = new LinkedHashMap<>();
    cfg.put("name", d.name);
    cfg.put("suite", suite);
    cfg.put("n", d.n);
    cfg.put("dims", d.dims);
    cfg.put("queries", queries);
    cfg.put("k", k);
    if (threads > 0) {
      cfg.put("threads", threads);
    }
    cfg.put("data", d.describe());
    return cfg;
  }

  // -------------------------------------------------------------------------------------------
  // Measurement
  // -------------------------------------------------------------------------------------------

  static final class Measurer {
    final Data d;
    final int k;
    final int threads;

    Measurer(Data d, int k, int threads) {
      this.d = d;
      this.k = k;
      this.threads = threads;
    }

    Map<String, Object> measure(String suite, String series, String knob, String value,
        Double selectivity, VectorIndex index, double buildSeconds, long heapBytes,
        SearchParams params, BitSet filter, List<List<ScoredDoc>> truth) throws Exception {
      int nq = d.queries.length;
      // Quality pass (untimed): recall@1 and @10 from the k-query, recall@100 from a k=100 query.
      double r1 = 0;
      double r10 = 0;
      double r100 = 0;
      long scored = 0;
      Map<String, Integer> used = new LinkedHashMap<>();
      SearchParams p100 = params.withNumCandidates(Math.max(TRUTH_K, params.numCandidates()));
      for (int q = 0; q < nq; q++) {
        TopDocs td = index.search(d.queries[q], k, params, filter);
        List<ScoredDoc> t = truth.get(q);
        r1 += overlap(td.hits(), t, 1);
        r10 += overlap(td.hits(), t, Math.min(k, 10));
        scored += td.visited();
        used.merge(td.strategy(), 1, Integer::sum);
        r100 += overlap(index.search(d.queries[q], TRUTH_K, p100, filter).hits(), t, TRUTH_K);
      }

      System.gc();
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      long[] lat = new long[nq * MAX_PASSES];
      int passes = 0;
      long gc0;
      long t0;
      try {
        long w0 = System.nanoTime();
        for (int pass = 0; pass < 2 || System.nanoTime() - w0 < MIN_WARMUP_NANOS; pass++) {
          pass(pool, index, params, filter, null, 0);
        }
        gc0 = gcMillis();
        t0 = System.nanoTime();
        do {
          pass(pool, index, params, filter, lat, passes * nq);
          passes++;
        } while (passes < MAX_PASSES && System.nanoTime() - t0 < MIN_MEASURE_NANOS);
      } finally {
        pool.shutdown();
      }
      double wall = (System.nanoTime() - t0) / 1e9;
      double gcShare = (gcMillis() - gc0) / 1e3 / wall;
      long[] sorted = Arrays.copyOf(lat, passes * nq);
      Arrays.sort(sorted);

      Map<String, Object> r = new LinkedHashMap<>();
      r.put("suite", suite);
      r.put("series", series);
      r.put("knob", knob);
      r.put("value", value);
      if (selectivity != null) {
        r.put("selectivity", selectivity);
        r.put("filter_matches", filter.cardinality());
      }
      r.put("strategy_used", used.entrySet().stream().max(Map.Entry.comparingByValue())
          .map(Map.Entry::getKey).orElse(""));
      r.put("recall_at_1", round(r1 / nq, 4));
      r.put("recall_at_10", round(r10 / nq, 4));
      r.put("recall_at_100", round(r100 / nq, 4));
      r.put("qps", round(sorted.length / wall, 1));
      r.put("p50_ms", round(pct(sorted, 0.50) / 1e6, 4));
      r.put("p95_ms", round(pct(sorted, 0.95) / 1e6, 4));
      r.put("p99_ms", round(pct(sorted, 0.99) / 1e6, 4));
      r.put("vectors_scored", round(scored / (double) nq, 1));
      r.put("build_s", round(buildSeconds, 3));
      r.put("working_set_mb", round(index.stats().hotBytes() / 1048576.0, 3));
      r.put("heap_mb", round(heapBytes / 1048576.0, 3));
      r.put("gc_overhead", round(gcShare, 4));
      r.put("timed_queries", sorted.length);
      return r;
    }

    private void pass(ExecutorService pool, VectorIndex index, SearchParams params, BitSet filter,
        long[] lat, int base) throws Exception {
      List<Future<?>> fs = new ArrayList<>(d.queries.length);
      for (int q = 0; q < d.queries.length; q++) {
        int qi = q;
        fs.add(pool.submit(() -> {
          long s = System.nanoTime();
          index.search(d.queries[qi], k, params, filter);
          if (lat != null) {
            lat[base + qi] = System.nanoTime() - s;
          }
        }));
      }
      for (Future<?> f : fs) {
        f.get();
      }
    }
  }

  /** |found[:at] ∩ truth[:at]| / min(at, |truth|). */
  static double overlap(List<ScoredDoc> found, List<ScoredDoc> truth, int at) {
    int t = Math.min(at, truth.size());
    if (t == 0) {
      return 1.0;
    }
    Set<Integer> want = new HashSet<>();
    for (int i = 0; i < t; i++) {
      want.add(truth.get(i).ord());
    }
    int hit = 0;
    for (int i = 0; i < Math.min(at, found.size()); i++) {
      if (want.contains(found.get(i).ord())) {
        hit++;
      }
    }
    return hit / (double) t;
  }

  static double build(VectorIndex index, float[][] base, int threads) throws Exception {
    long t0 = System.nanoTime();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> fs = new ArrayList<>();
      for (int from = 0; from < base.length; from += 1_000) {
        int f = from;
        fs.add(pool.submit(() -> {
          for (int i = f; i < Math.min(base.length, f + 1_000); i++) {
            index.add(i, base[i]);
          }
        }));
      }
      for (Future<?> f : fs) {
        f.get();
      }
    } finally {
      pool.shutdown();
    }
    if (index instanceof IvfIndex ivf) {
      ivf.train();
    }
    return (System.nanoTime() - t0) / 1e9;
  }

  private static long pct(long[] sorted, double p) {
    return sorted[(int) Math.min(sorted.length - 1, Math.max(0, Math.ceil(sorted.length * p) - 1))];
  }

  private static long gcMillis() {
    long t = 0;
    for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
      t += Math.max(0, gc.getCollectionTime());
    }
    return t;
  }

  static long retainedHeap() {
    for (int i = 0; i < 2; i++) {
      System.gc();
    }
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  static double round(double v, int places) {
    double f = Math.pow(10, places);
    return Math.round(v * f) / f;
  }
}
