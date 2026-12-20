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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

/**
 * Executes a {@link BenchmarkSpec}: builds each index once, sweeps its search-time knob, and
 * measures recall against exact ground truth, throughput, latency percentiles, vectors scored
 * per query and resident memory. Rows are streamed to a {@link Listener} as they complete so
 * a UI can chart them live.
 */
public final class BenchmarkRunner {

  /**
   * One measurement.
   *
   * @param suite {@code ann} or {@code filter}
   * @param series the curve this point belongs to, e.g. {@code HNSW}, {@code IVF int8}
   * @param knob name of the swept parameter ({@code ef}, {@code nprobe}, {@code strategy})
   * @param knobValue its value for this row
   * @param selectivity fraction of documents passing the filter (filter suite only)
   */
  public record Row(String suite, String series, String knob, String knobValue,
                    Double selectivity, String strategyUsed, double buildSeconds, double qps,
                    double recall, double p50Ms, double p99Ms, double scoredPerQuery,
                    double hotMb, String indexDescription) {}

  public interface Listener {
    default void phase(String description, double progress) {}

    default void row(Row row) {}
  }

  private final BenchmarkSpec spec;
  private final float[][] base;
  private final float[][] queries;
  private final Listener listener;
  /** Each configuration is timed for at least this long (repeating the query set), at most MAX_PASSES times. */
  private static final long MIN_MEASURE_NANOS = 400_000_000L;
  private static final int MAX_PASSES = 20;
  private static final long MIN_WARMUP_NANOS = 200_000_000L;

  private final BooleanSupplier cancelled;
  private final List<Row> rows = new ArrayList<>();
  private final int totalSteps;
  private int step;

  public BenchmarkRunner(BenchmarkSpec spec, float[][] base, float[][] queries, Listener listener,
                         BooleanSupplier cancelled) {
    this.spec = spec;
    this.base = base;
    this.queries = queries;
    this.listener = listener == null ? new Listener() {} : listener;
    this.cancelled = cancelled == null ? () -> false : cancelled;
    int steps = 2; // ground truth + exact baseline
    if (!spec.efSearch().isEmpty()) {
      steps += 1 + spec.efSearch().size();
    }
    if (!spec.nprobes().isEmpty()) {
      steps += spec.quantizations().size() * (1 + spec.nprobes().size());
    }
    if (!spec.selectivities().isEmpty()) {
      steps += (spec.efSearch().isEmpty() ? 1 : 0)
          + spec.selectivities().size() * (1 + spec.strategies().size());
    }
    this.totalSteps = steps;
  }

  /** Generates the synthetic data set described by the spec. */
  public static BenchmarkRunner synthetic(BenchmarkSpec spec, Listener listener,
                                          BooleanSupplier cancelled) {
    float[][] all = Datasets.gaussianMixture(spec.n() + spec.queries(), spec.dims(),
        spec.clusters(), spec.spread(), spec.seed());
    return new BenchmarkRunner(spec, Arrays.copyOfRange(all, 0, spec.n()),
        Arrays.copyOfRange(all, spec.n(), spec.n() + spec.queries()), listener, cancelled);
  }

  public List<Row> rows() {
    return List.copyOf(rows);
  }

  public List<Row> run() throws Exception {
    VectorSimilarity sim = spec.similarity();
    int dims = base[0].length;
    int k = spec.k();

    advance("computing exact ground truth");
    List<List<ScoredDoc>> truth = Datasets.groundTruth(base, queries, k, sim);

    advance("measuring exact (brute force) baseline");
    FlatIndex flat = new FlatIndex(dims, sim);
    double flatBuild = build(flat);
    measure("ann", "Exact", "scan", "all", null, flatBuild, flat, SearchParams.defaults(k), truth,
        null);

    HnswIndex hnsw = null;
    double hnswBuild = 0;
    if (!spec.efSearch().isEmpty()) {
      advance("building HNSW (m=" + spec.hnswM() + ", ef_construction=" + spec.hnswEfConstruction() + ")");
      hnsw = new HnswIndex(dims, sim, HnswConfig.of(spec.hnswM(), spec.hnswEfConstruction()));
      hnswBuild = build(hnsw);
      for (int ef : spec.efSearch()) {
        advance("HNSW ef=" + ef);
        measure("ann", "HNSW", "ef", Integer.toString(ef), null, hnswBuild, hnsw,
            SearchParams.defaults(k).withNumCandidates(Math.max(k, ef)), truth, null);
      }
    }

    if (!spec.nprobes().isEmpty()) {
      for (Quantization q : spec.quantizations()) {
        String series = switch (q) {
          case NONE -> "IVF";
          case INT8 -> "IVF int8";
          case PQ -> "IVF-PQ m=" + spec.pqM();
        };
        advance("building " + series + " (nlist=" + spec.nlist() + ")");
        float oversample = q == Quantization.NONE ? 1f : spec.oversample();
        IvfIndex ivf = new IvfIndex(dims, sim, new IvfConfig(spec.nlist(), 8, q, spec.pqM(),
            Math.max(spec.nlist(), Math.min(base.length, spec.nlist() * 32)), oversample, 10));
        double t = build(ivf);
        for (int nprobe : spec.nprobes()) {
          advance(series + " nprobe=" + nprobe);
          measure("ann", series, "nprobe", Integer.toString(nprobe), null, t, ivf,
              SearchParams.defaults(k).withNprobe(nprobe), truth, null);
        }
      }
    }

    if (!spec.selectivities().isEmpty()) {
      if (hnsw == null) {
        advance("building HNSW for the filter suite");
        hnsw = new HnswIndex(dims, sim, HnswConfig.of(spec.hnswM(), spec.hnswEfConstruction()));
        hnswBuild = build(hnsw);
      }
      double t = hnswBuild;
      SplittableRandom rnd = new SplittableRandom(spec.seed() + 7);
      int[] attr = new int[base.length];
      for (int i = 0; i < attr.length; i++) {
        attr[i] = rnd.nextInt(10_000);
      }
      for (double selectivity : spec.selectivities()) {
        advance(String.format(Locale.ROOT, "filtered ground truth (%.1f%%)", selectivity * 100));
        BitSet filter = new BitSet(base.length);
        for (int i = 0; i < attr.length; i++) {
          if (attr[i] < selectivity * 10_000) {
            filter.set(i);
          }
        }
        List<List<ScoredDoc>> ft = filteredTruth(filter);
        for (FilterStrategy s : spec.strategies()) {
          advance(String.format(Locale.ROOT, "filter %.1f%% %s", selectivity * 100,
              s.name().toLowerCase(Locale.ROOT)));
          SearchParams p = SearchParams.defaults(k).withNumCandidates(Math.max(k, spec.filterEf()))
              .withFilterStrategy(s);
          measure("filter", "HNSW", "strategy", s.name().toLowerCase(Locale.ROOT), selectivity, t,
              hnsw, p, ft, filter);
        }
      }
    }
    listener.phase("done", 1.0);
    return rows();
  }

  private void advance(String description) {
    if (cancelled.getAsBoolean()) {
      throw new CancellationException("benchmark cancelled");
    }
    listener.phase(description, Math.min(0.99, step++ / (double) totalSteps));
  }

  private List<List<ScoredDoc>> filteredTruth(BitSet filter) {
    VectorSimilarity sim = spec.similarity();
    float[][] prepared = new float[base.length][];
    IntStream.range(0, base.length).parallel().forEach(i -> prepared[i] = sim.prepare(base[i]));
    return IntStream.range(0, queries.length).parallel()
        .mapToObj(q -> ExactSearch.search(sim.prepare(queries[q]), spec.k(), prepared.length,
            i -> prepared[i], sim, filter, "exact").hits())
        .toList();
  }

  private double build(VectorIndex index) throws Exception {
    long t0 = System.nanoTime();
    ExecutorService pool = Executors.newFixedThreadPool(spec.threads());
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
      ivf.train(); // no-op if training already happened during the build
    }
    return (System.nanoTime() - t0) / 1e9;
  }

  private void measure(String suite, String series, String knob, String knobValue,
                       Double selectivity, double buildSec, VectorIndex index, SearchParams sp,
                       List<List<ScoredDoc>> truth, BitSet filter) throws Exception {
    System.gc(); // don't bill the previous index's garbage to this measurement
    // Timed passes repeat until MIN_MEASURE_NANOS of wall time has elapsed, so small or fast
    // configurations are not measured over a few milliseconds of scheduler and JIT noise.
    long[] latencies = new long[queries.length * MAX_PASSES];
    double[] recalls = new double[queries.length];
    String[] strategies = new String[queries.length];
    AtomicLong scored = new AtomicLong();
    ExecutorService pool = Executors.newFixedThreadPool(spec.threads());
    int passes = 0;
    long t0;
    try {
      // Warm up on the same pool the measurement uses: the first concurrent passes over a freshly
      // built index run measurably slower (JIT, heap regrowth after the GC above), and a
      // single-threaded warm-up does not absorb that.
      long w0 = System.nanoTime();
      for (int pass = 0; pass < 2 || System.nanoTime() - w0 < MIN_WARMUP_NANOS; pass++) {
        runPass(pool, index, sp, filter, null, 0, null, null, null, null);
        checkCancelled();
      }
      t0 = System.nanoTime();
      do {
        boolean first = passes == 0;
        runPass(pool, index, sp, filter, latencies, passes * queries.length,
            first ? recalls : null, first ? strategies : null, first ? scored : null, truth);
        passes++;
        checkCancelled();
      } while (passes < MAX_PASSES && System.nanoTime() - t0 < MIN_MEASURE_NANOS);
    } finally {
      pool.shutdown();
    }
    double wall = (System.nanoTime() - t0) / 1e9;
    long[] measured = Arrays.copyOf(latencies, passes * queries.length);
    Arrays.sort(measured);
    Row r = new Row(suite, series, knob, knobValue, selectivity, mostCommon(strategies), buildSec,
        (double) measured.length / wall,
        Arrays.stream(recalls).average().orElse(0),
        measured[measured.length / 2] / 1e6,
        measured[(int) Math.min(measured.length - 1, Math.ceil(measured.length * 0.99) - 1)] / 1e6,
        scored.get() / (double) queries.length,
        index.stats().hotBytes() / (1024.0 * 1024.0),
        index.stats().description());
    rows.add(r);
    listener.row(r);
  }

  private void runPass(ExecutorService pool, VectorIndex index, SearchParams sp, BitSet filter,
                       long[] latencies, int base, double[] recalls, String[] strategies,
                       AtomicLong scored, List<List<ScoredDoc>> truth) throws Exception {
    int k = spec.k();
    List<Future<?>> fs = new ArrayList<>(queries.length);
    for (int q = 0; q < queries.length; q++) {
      int qi = q;
      fs.add(pool.submit(() -> {
        long s = System.nanoTime();
        TopDocs td = index.search(queries[qi], k, sp, filter);
        long took = System.nanoTime() - s;
        if (latencies != null) {
          latencies[base + qi] = took;
        }
        if (recalls != null) {
          recalls[qi] = ExactSearch.recall(td.hits(), truth.get(qi));
          strategies[qi] = td.strategy();
          scored.addAndGet(td.visited());
        }
      }));
    }
    for (Future<?> f : fs) {
      f.get();
    }
  }

  private void checkCancelled() {
    if (cancelled.getAsBoolean()) {
      throw new CancellationException("benchmark cancelled");
    }
  }

  private static String mostCommon(String[] values) {
    return Arrays.stream(values)
        .collect(java.util.stream.Collectors.groupingBy(v -> v, java.util.stream.Collectors.counting()))
        .entrySet().stream().max(java.util.Map.Entry.comparingByValue())
        .map(java.util.Map.Entry::getKey).orElse("");
  }
}
