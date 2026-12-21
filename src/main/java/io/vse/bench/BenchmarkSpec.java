package io.vse.bench;

import com.fasterxml.jackson.databind.JsonNode;
import io.vse.core.FilterStrategy;
import io.vse.core.VectorSimilarity;
import io.vse.index.ivf.IvfConfig.Quantization;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Everything a benchmark run needs: the data set, the index configurations to sweep and the
 * filter scenarios. Shared by the CLI ({@link Benchmark}) and the web testing ground.
 *
 * @param spread within-cluster standard deviation of the synthetic data (1.5 = moderately
 *     overlapping clusters, 2.5 = near-isotropic worst case)
 * @param efSearch HNSW {@code ef} values to sweep; empty disables HNSW
 * @param nprobes IVF {@code nprobe} values to sweep for each quantization; empty disables IVF
 * @param quantizations IVF storage variants to build
 * @param selectivities filter selectivities for the filtered-search suite; empty disables it
 */
public record BenchmarkSpec(int n, int dims, int clusters, float spread, int queries, int k,
                            VectorSimilarity similarity, int threads,
                            int hnswM, int hnswEfConstruction, List<Integer> efSearch,
                            int nlist, List<Integer> nprobes, List<Quantization> quantizations,
                            int pqM, float oversample,
                            List<Double> selectivities, List<FilterStrategy> strategies,
                            int filterEf, long seed) {

  /** Limits for runs requested over HTTP, so one request cannot take the server down. */
  public static final int MAX_N = 200_000;
  public static final int MAX_DIMS = 1_024;
  public static final long MAX_VALUES = 40_000_000L; // n * dims
  public static final int MAX_QUERIES = 2_000;

  public BenchmarkSpec {
    require(n >= 100, "n must be >= 100");
    require(dims >= 2, "dims must be >= 2");
    require(queries >= 1, "queries must be >= 1");
    require(k >= 1 && k <= 100, "k must be in [1, 100]");
    require(clusters >= 1, "clusters must be >= 1");
    require(spread > 0, "spread must be > 0");
    require(threads >= 1, "threads must be >= 1");
    efSearch = List.copyOf(efSearch);
    nprobes = List.copyOf(nprobes);
    quantizations = List.copyOf(quantizations);
    selectivities = List.copyOf(selectivities);
    strategies = List.copyOf(strategies);
    for (double s : selectivities) {
      require(s > 0 && s <= 1, "selectivities must be in (0, 1]");
    }
    require(pqM >= 1 && pqM <= dims, "pq_m must be in [1, dims]");
    require(nlist >= 1 && nlist <= n, "nlist must be in [1, n]");
  }

  public static BenchmarkSpec defaults(int n, int dims) {
    return new BenchmarkSpec(n, dims, Math.max(10, n / 500), 1.5f, 500, 10,
        VectorSimilarity.COSINE, Runtime.getRuntime().availableProcessors(),
        16, 100, List.of(10, 20, 50, 100, 200),
        defaultNlist(n), List.of(4, 8, 16, 32, 64),
        List.of(Quantization.NONE, Quantization.INT8, Quantization.PQ), Math.max(1, dims / 4), 5f,
        List.of(0.5, 0.2, 0.05, 0.005), List.of(FilterStrategy.values()), 100, 42);
  }

  public static int defaultNlist(int n) {
    return Math.max(16, (int) Math.sqrt(n) * 2);
  }

  /** Rejects specs that are too expensive to run inside the server. */
  public BenchmarkSpec checkServerLimits() {
    return checkLimits(MAX_N, MAX_DIMS, MAX_VALUES, MAX_QUERIES, 80);
  }

  /** Rejects specs above explicit limits (the server's configured profile). */
  public BenchmarkSpec checkLimits(int maxN, int maxDims, long maxValues, int maxQueries,
      int maxConfigs) {
    require(n <= maxN, "n must be <= " + maxN + " for server-side runs");
    require(dims <= maxDims, "dims must be <= " + maxDims);
    require((long) n * dims <= maxValues, "n * dims must be <= " + maxValues);
    require(queries <= maxQueries, "queries must be <= " + maxQueries);
    require(threads <= Math.max(1, Runtime.getRuntime().availableProcessors() * 2),
        "threads must be <= 2x the server's cores");
    require(configurations() <= maxConfigs, "too many configurations (max " + maxConfigs + ")");
    return this;
  }

  /** Number of benchmark rows this spec produces. */
  public int configurations() {
    return efSearch.size() + nprobes.size() * quantizations.size()
        + selectivities.size() * strategies.size();
  }

  /** Parses a snake_case JSON spec; missing fields fall back to {@link #defaults}. */
  public static BenchmarkSpec fromJson(JsonNode j) {
    int n = j.path("n").asInt(20_000);
    int dims = j.path("dims").asInt(64);
    BenchmarkSpec d = defaults(n, dims);
    return new BenchmarkSpec(n, dims,
        j.path("clusters").asInt(d.clusters()),
        (float) j.path("spread").asDouble(d.spread()),
        j.path("queries").asInt(300),
        j.path("k").asInt(d.k()),
        j.has("similarity") ? VectorSimilarity.parse(j.get("similarity").asText()) : d.similarity(),
        Math.min(d.threads(), Math.max(1, j.path("threads").asInt(d.threads()))),
        j.path("hnsw_m").asInt(d.hnswM()),
        j.path("hnsw_ef_construction").asInt(d.hnswEfConstruction()),
        list(j.get("ef_search"), JsonNode::asInt, d.efSearch()),
        j.path("nlist").asInt(d.nlist()),
        list(j.get("nprobes"), JsonNode::asInt, d.nprobes()),
        list(j.get("quantizations"), x -> Quantization.parse(x.asText()), d.quantizations()),
        j.path("pq_m").asInt(d.pqM()),
        (float) j.path("oversample").asDouble(d.oversample()),
        list(j.get("selectivities"), JsonNode::asDouble, d.selectivities()),
        list(j.get("strategies"), x -> FilterStrategy.parse(x.asText()), d.strategies()),
        j.path("filter_ef").asInt(d.filterEf()),
        j.path("seed").asLong(d.seed()));
  }

  public String describeData() {
    return String.format(Locale.ROOT, "synthetic gaussian mixture (%,d x %d, %d clusters, spread %.1f)",
        n, dims, clusters, spread);
  }

  private static <T> List<T> list(JsonNode node, Function<JsonNode, T> f, List<T> def) {
    if (node == null || node.isNull()) {
      return def;
    }
    if (!node.isArray()) {
      throw new IllegalArgumentException("expected an array, got " + node);
    }
    List<T> out = new ArrayList<>();
    node.forEach(x -> out.add(f.apply(x)));
    return out;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}
