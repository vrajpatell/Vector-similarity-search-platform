package io.vse.bench;

import io.vse.bench.BenchmarkRunner.Row;
import io.vse.core.VectorSimilarity;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Command line front end for {@link BenchmarkRunner}; prints progress and a markdown report.
 *
 * <pre>
 *   java -cp target/vse.jar io.vse.bench.Benchmark --n 100000 --dims 128 --queries 1000 \
 *        --suite all --out docs/BENCHMARKS.md
 *   # real data (SIFT1M etc.)
 *   java -cp target/vse.jar io.vse.bench.Benchmark --base sift_base.fvecs --query sift_query.fvecs \
 *        --n 1000000 --similarity l2_norm
 * </pre>
 *
 * The web testing ground ({@code /_ui/}) runs the same code with a JSON {@link BenchmarkSpec}.
 */
public final class Benchmark {

  private Benchmark() {}

  public static void main(String[] args) throws Exception {
    int n = intArg(args, "--n", 100_000);
    int dims = intArg(args, "--dims", 128);
    BenchmarkSpec d = BenchmarkSpec.defaults(n, dims);
    String suite = strArg(args, "--suite", "all");
    boolean ann = suite.equals("all") || suite.equals("ann");
    boolean filter = suite.equals("all") || suite.equals("filter");
    BenchmarkSpec spec = new BenchmarkSpec(n, dims,
        intArg(args, "--clusters", d.clusters()),
        Float.parseFloat(strArg(args, "--spread", "1.5")),
        intArg(args, "--queries", d.queries()),
        intArg(args, "--k", d.k()),
        VectorSimilarity.parse(strArg(args, "--similarity", "cosine")),
        intArg(args, "--threads", d.threads()),
        d.hnswM(), d.hnswEfConstruction(),
        ann ? d.efSearch() : List.of(),
        d.nlist(), ann ? d.nprobes() : List.of(), d.quantizations(),
        d.pqM(), d.oversample(),
        filter ? d.selectivities() : List.of(), d.strategies(), d.filterEf(), d.seed());

    BenchmarkRunner.Listener progress = new BenchmarkRunner.Listener() {
      @Override
      public void phase(String description, double p) {
        System.out.printf(Locale.ROOT, "[%3.0f%%] %s%n", p * 100, description);
      }

      @Override
      public void row(Row r) {
        System.out.printf(Locale.ROOT, "       %-12s %-8s %-20s recall=%.3f qps=%8.0f p99=%.2fms scored=%.0f%n",
            r.series(), r.knob() + "=" + r.knobValue(),
            r.selectivity() == null ? "" : String.format(Locale.ROOT, "filter=%.1f%%", r.selectivity() * 100),
            r.recall(), r.qps(), r.p99Ms(), r.scoredPerQuery());
      }
    };

    String basePath = strArg(args, "--base", null);
    BenchmarkRunner runner;
    String dataDesc;
    if (basePath != null) {
      float[][] base = Datasets.readFvecs(Path.of(basePath), n);
      float[][] queries = Datasets.readFvecs(Path.of(strArg(args, "--query", null)), spec.queries());
      dataDesc = Path.of(basePath).getFileName() + " (" + base.length + " x " + base[0].length + ")";
      runner = new BenchmarkRunner(spec, base, queries, progress, null);
    } else {
      dataDesc = spec.describeData();
      runner = BenchmarkRunner.synthetic(spec, progress, null);
    }
    System.out.printf("data: %s, queries: %d, k: %d, similarity: %s, threads: %d%n", dataDesc,
        spec.queries(), spec.k(), spec.similarity().esName(), spec.threads());
    long t0 = System.nanoTime();
    List<Row> rows = runner.run();
    String report = report(spec, dataDesc, rows);
    System.out.println(report);
    System.out.printf("total benchmark time: %.1fs%n", (System.nanoTime() - t0) / 1e9);
    String out = strArg(args, "--out", null);
    if (out != null) {
      Files.writeString(Path.of(out), report);
      System.out.println("wrote " + out);
    }
  }

  static String report(BenchmarkSpec spec, String dataDesc, List<Row> rows) {
    StringBuilder sb = new StringBuilder();
    sb.append("# Benchmark results\n\n");
    sb.append("- Data: ").append(dataDesc).append('\n');
    sb.append("- Queries: ").append(spec.queries()).append(", k = ").append(spec.k())
        .append(", similarity = ").append(spec.similarity().esName()).append('\n');
    sb.append("- Search threads: ").append(spec.threads()).append(", JVM: ")
        .append(System.getProperty("java.vm.name")).append(' ')
        .append(System.getProperty("java.version")).append(", cores: ")
        .append(Runtime.getRuntime().availableProcessors()).append("\n\n");
    sb.append("`scored` = average vectors scored per query (distance computations), the main cost ")
        .append("driver. `hot MB` = memory that must stay resident for fast search.\n");
    String current = null;
    for (Row r : rows) {
      if (!r.suite().equals(current)) {
        current = r.suite();
        sb.append("\n## ").append(current.equals("ann")
            ? "Unfiltered ANN: recall vs. throughput" : "Filtered search: strategy comparison (HNSW)")
            .append("\n\n");
        sb.append("| index | params | build s | recall@").append(spec.k())
            .append(" | QPS | p50 ms | p99 ms | scored | hot MB |\n");
        sb.append("|---|---|---:|---:|---:|---:|---:|---:|---:|\n");
      }
      String params = r.selectivity() == null ? r.knob() + "=" + r.knobValue()
          : String.format(Locale.ROOT, "selectivity=%.1f%% %s", r.selectivity() * 100, r.knobValue());
      sb.append(String.format(Locale.ROOT, "| %s | %s | %.1f | %.3f | %.0f | %.2f | %.2f | %.0f | %.1f |%n",
          r.series(), params, r.buildSeconds(), r.recall(), r.qps(), r.p50Ms(), r.p99Ms(),
          r.scoredPerQuery(), r.hotMb()));
    }
    return sb.toString();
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
