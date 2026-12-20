package io.vse.bench;

import io.vse.core.FilterStrategy;
import io.vse.core.ScoredDoc;
import io.vse.core.SearchParams;
import io.vse.core.TopDocs;
import io.vse.core.VectorIndex;
import io.vse.core.VectorSimilarity;
import io.vse.index.ExactSearch;
import io.vse.index.FlatIndex;
import io.vse.index.hnsw.HnswConfig;
import io.vse.index.hnsw.HnswIndex;
import io.vse.index.ivf.IvfConfig;
import io.vse.index.ivf.IvfConfig.Quantization;
import io.vse.index.ivf.IvfIndex;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

/**
 * Recall / throughput / memory benchmark across index types, quantization and filter strategies.
 *
 * <pre>
 *   java -cp target/vse.jar io.vse.bench.Benchmark --n 100000 --dims 128 --queries 500 \
 *        --suite all --out docs/BENCHMARKS.md
 *   # real data (SIFT1M etc.)
 *   java -cp target/vse.jar io.vse.bench.Benchmark --base sift_base.fvecs --query sift_query.fvecs \
 *        --n 1000000 --similarity l2_norm
 * </pre>
 */
public final class Benchmark {

  record Row(String suite, String index, String params, double buildSec, double qps,
             double recall, double p50ms, double p99ms, double avgScored, double hotMb) {}

  private final int k;
  private final int threads;
  private final float[][] base;
  private final float[][] queries;
  private final VectorSimilarity sim;
  private final List<Row> rows = new ArrayList<>();

  Benchmark(float[][] base, float[][] queries, VectorSimilarity sim, int k, int threads) {
    this.base = base;
    this.queries = queries;
    this.sim = sim;
    this.k = k;
    this.threads = threads;
  }

  public static void main(String[] args) throws Exception {
    int n = intArg(args, "--n", 100_000);
    int dims = intArg(args, "--dims", 128);
    int nq = intArg(args, "--queries", 500);
    int k = intArg(args, "--k", 10);
    int threads = intArg(args, "--threads", Runtime.getRuntime().availableProcessors());
    String suite = strArg(args, "--suite", "all");
    VectorSimilarity sim = VectorSimilarity.parse(strArg(args, "--similarity", "cosine"));
    String out = strArg(args, "--out", null);

    float[][] base;
    float[][] queries;
    String dataDesc;
    String basePath = strArg(args, "--base", null);
    if (basePath != null) {
      base = Datasets.readFvecs(Path.of(basePath), n);
      queries = Datasets.readFvecs(Path.of(strArg(args, "--query", null)), nq);
      dataDesc = Path.of(basePath).getFileName() + " (" + base.length + " x " + base[0].length + ")";
    } else {
      int clusters = intArg(args, "--clusters", Math.max(10, n / 500));
      float[][] all = Datasets.gaussianMixture(n + nq, dims, clusters, spread(args), 42);
      base = Arrays.copyOfRange(all, 0, n);
      queries = Arrays.copyOfRange(all, n, n + nq);
      dataDesc = "synthetic gaussian mixture (" + n + " x " + dims + ", " + clusters + " clusters, spread "
          + spread(args) + ")";
    }

    System.out.printf("data: %s, queries: %d, k: %d, similarity: %s, threads: %d%n", dataDesc,
        queries.length, k, sim.esName(), threads);
    Benchmark b = new Benchmark(base, queries, sim, k, threads);
    long t0 = System.nanoTime();
    if (suite.equals("all") || suite.equals("ann")) {
      b.annSuite();
    }
    if (suite.equals("all") || suite.equals("quant")) {
      b.quantizationSuite();
    }
    if (suite.equals("all") || suite.equals("filter")) {
      b.filterSuite();
    }
    String report = b.report(dataDesc);
    System.out.println(report);
    System.out.printf("total benchmark time: %.1fs%n", (System.nanoTime() - t0) / 1e9);
    if (out != null) {
      Files.writeString(Path.of(out), report);
      System.out.println("wrote " + out);
    }
  }

  // ---------------------------------------------------------------------------------------------

  void annSuite() throws Exception {
    List<List<ScoredDoc>> truth = Datasets.groundTruth(base, queries, k, sim);

    FlatIndex flat = new FlatIndex(base[0].length, sim);
    double flatBuild = build(flat);
    measure("ann", "flat", "exact", flatBuild, flat, SearchParams.defaults(k), truth, null);

    for (int m : new int[] {16}) {
      HnswIndex hnsw = new HnswIndex(base[0].length, sim, HnswConfig.of(m, 100));
      double t = build(hnsw);
      System.out.printf("  hnsw graph: connectivity=%.4f avg_degree0=%.1f%n", hnsw.connectivity(),
          hnsw.avgDegree0());
      for (int ef : new int[] {10, 20, 50, 100, 200}) {
        measure("ann", "hnsw", "m=" + m + " ef=" + ef, t, hnsw,
            SearchParams.defaults(k).withNumCandidates(Math.max(k, ef)), truth, null);
      }
    }

    int nlist = Math.max(16, (int) Math.sqrt(base.length) * 2);
    IvfIndex ivf = new IvfIndex(base[0].length, sim,
        new IvfConfig(nlist, 8, Quantization.NONE, 0, nlist * 32, 3f, 10));
    double t = build(ivf);
    for (int nprobe : new int[] {4, 8, 16, 32, 64}) {
      measure("ann", "ivf", "nlist=" + nlist + " nprobe=" + nprobe, t, ivf,
          SearchParams.defaults(k).withNprobe(nprobe), truth, null);
    }
  }

  void quantizationSuite() throws Exception {
    List<List<ScoredDoc>> truth = Datasets.groundTruth(base, queries, k, sim);
    int dims = base[0].length;
    int nlist = Math.max(16, (int) Math.sqrt(base.length) * 2);
    record Q(Quantization q, int pqM, float oversample) {}
    List<Q> configs = List.of(new Q(Quantization.NONE, 0, 1f), new Q(Quantization.INT8, 0, 3f),
        new Q(Quantization.PQ, Math.max(1, dims / 4), 5f), new Q(Quantization.PQ, Math.max(1, dims / 8), 10f));
    for (Q c : configs) {
      IvfIndex ivf = new IvfIndex(dims, sim,
          new IvfConfig(nlist, 16, c.q(), c.pqM(), nlist * 32, c.oversample(), 10));
      double t = build(ivf);
      String p = c.q().name().toLowerCase(Locale.ROOT) + (c.q() == Quantization.PQ ? " m=" + c.pqM() : "")
          + (c.q() == Quantization.NONE ? "" : " oversample=" + c.oversample()) + " nprobe=16";
      measure("quant", "ivf", p, t, ivf, SearchParams.defaults(k), truth, null);
    }
  }

  void filterSuite() throws Exception {
    int dims = base[0].length;
    HnswIndex hnsw = new HnswIndex(dims, sim, HnswConfig.of(16, 100));
    double t = build(hnsw);
    // each doc gets a random attribute in [0, 1000); a filter keeps attribute < selectivity*1000
    SplittableRandom rnd = new SplittableRandom(7);
    int[] attr = new int[base.length];
    for (int i = 0; i < attr.length; i++) {
      attr[i] = rnd.nextInt(1000);
    }
    for (double selectivity : new double[] {0.5, 0.2, 0.05, 0.005}) {
      BitSet filter = new BitSet(base.length);
      for (int i = 0; i < attr.length; i++) {
        if (attr[i] < selectivity * 1000) {
          filter.set(i);
        }
      }
      List<List<ScoredDoc>> truth = filteredTruth(filter);
      for (FilterStrategy s : FilterStrategy.values()) {
        SearchParams p = SearchParams.defaults(k).withNumCandidates(100).withFilterStrategy(s);
        measure("filter", "hnsw", String.format(Locale.ROOT, "selectivity=%.1f%% %s",
            selectivity * 100, s.name().toLowerCase(Locale.ROOT)), t, hnsw, p, truth, filter);
      }
    }
  }

  private List<List<ScoredDoc>> filteredTruth(BitSet filter) {
    float[][] prepared = new float[base.length][];
    IntStream.range(0, base.length).parallel().forEach(i -> prepared[i] = sim.prepare(base[i]));
    return IntStream.range(0, queries.length).parallel()
        .mapToObj(q -> ExactSearch.search(sim.prepare(queries[q]), k, prepared.length,
            i -> prepared[i], sim, filter, "exact").hits())
        .toList();
  }

  // ---------------------------------------------------------------------------------------------

  private double build(VectorIndex index) throws Exception {
    long t0 = System.nanoTime();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      int chunk = 1_000;
      List<Future<?>> fs = new ArrayList<>();
      for (int from = 0; from < base.length; from += chunk) {
        int f = from;
        fs.add(pool.submit(() -> {
          for (int i = f; i < Math.min(base.length, f + chunk); i++) {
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
      ivf.train(); // no-op if already trained
    }
    double sec = (System.nanoTime() - t0) / 1e9;
    System.out.printf("  built %s in %.1fs%n", index.stats().description(), sec);
    return sec;
  }

  private void measure(String suite, String name, String params, double buildSec,
                       VectorIndex index, SearchParams sp, List<List<ScoredDoc>> truth,
                       BitSet filter) throws Exception {
    System.gc(); // don't bill the previous index's garbage to this measurement
    for (int pass = 0; pass < 2; pass++) { // warm up the JIT on this exact code path
      for (float[] q : queries) {
        index.search(q, k, sp, filter);
      }
    }
    long[] latencies = new long[queries.length];
    double[] recalls = new double[queries.length];
    AtomicLong scored = new AtomicLong();
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    long t0 = System.nanoTime();
    try {
      List<Future<?>> fs = new ArrayList<>();
      for (int q = 0; q < queries.length; q++) {
        int qi = q;
        fs.add(pool.submit(() -> {
          long s = System.nanoTime();
          TopDocs td = index.search(queries[qi], k, sp, filter);
          latencies[qi] = System.nanoTime() - s;
          recalls[qi] = ExactSearch.recall(td.hits(), truth.get(qi));
          scored.addAndGet(td.visited());
        }));
      }
      for (Future<?> f : fs) {
        f.get();
      }
    } finally {
      pool.shutdown();
    }
    double wall = (System.nanoTime() - t0) / 1e9;
    Arrays.sort(latencies);
    Row r = new Row(suite, name, params, buildSec, queries.length / wall,
        Arrays.stream(recalls).average().orElse(0),
        latencies[latencies.length / 2] / 1e6,
        latencies[(int) Math.min(latencies.length - 1, Math.ceil(latencies.length * 0.99) - 1)] / 1e6,
        scored.get() / (double) queries.length,
        index.stats().hotBytes() / (1024.0 * 1024.0));
    rows.add(r);
    System.out.printf(Locale.ROOT, "  %-6s %-5s %-38s recall=%.3f qps=%8.0f p50=%.2fms p99=%.2fms scored=%.0f%n",
        suite, name, params, r.recall(), r.qps(), r.p50ms(), r.p99ms(), r.avgScored());
  }

  String report(String dataDesc) {
    StringBuilder sb = new StringBuilder();
    sb.append("# Benchmark results\n\n");
    sb.append("- Data: ").append(dataDesc).append('\n');
    sb.append("- Queries: ").append(queries.length).append(", k = ").append(k)
        .append(", similarity = ").append(sim.esName()).append('\n');
    sb.append("- Search threads: ").append(threads).append(", JVM: ")
        .append(System.getProperty("java.vm.name")).append(' ')
        .append(System.getProperty("java.version")).append(", cores: ")
        .append(Runtime.getRuntime().availableProcessors()).append("\n\n");
    sb.append("`scored` = average vectors scored per query (distance computations), the main cost ")
        .append("driver. `hot MB` = memory that must stay resident for fast search.\n");
    String current = null;
    for (Row r : rows) {
      if (!r.suite().equals(current)) {
        current = r.suite();
        sb.append("\n## ").append(switch (current) {
          case "ann" -> "Unfiltered ANN: recall vs. throughput";
          case "quant" -> "Quantization: memory vs. recall (IVF + exact rescoring)";
          case "filter" -> "Filtered search: strategy comparison";
          default -> current;
        }).append("\n\n");
        sb.append("| index | params | build s | recall@").append(k)
            .append(" | QPS | p50 ms | p99 ms | scored | hot MB |\n");
        sb.append("|---|---|---:|---:|---:|---:|---:|---:|---:|\n");
      }
      sb.append(String.format(Locale.ROOT, "| %s | %s | %.1f | %.3f | %.0f | %.2f | %.2f | %.0f | %.1f |%n",
          r.index(), r.params(), r.buildSec(), r.recall(), r.qps(), r.p50ms(), r.p99ms(),
          r.avgScored(), r.hotMb()));
    }
    return sb.toString();
  }

  /** Within-cluster standard deviation; 1.5 (default) gives moderately overlapping clusters; 2.5 approaches an isotropic worst case. */
  static float spread(String[] args) {
    return Float.parseFloat(strArg(args, "--spread", "1.5"));
  }

  static int intArg(String[] args, String name, int def) {
    String v = strArg(args, name, null);
    return v == null ? def : Integer.parseInt(v);
  }

  static String strArg(String[] args, String name, String def) {
    for (int i = 0; i < args.length - 1; i++) {
      if (args[i].equals(name)) {
        return args[i + 1];
      }
    }
    return def;
  }
}
