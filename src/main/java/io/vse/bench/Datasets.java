package io.vse.bench;

import io.vse.core.ScoredDoc;
import io.vse.core.VectorSimilarity;
import io.vse.index.ExactSearch;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.stream.IntStream;

/** Benchmark data: synthetic Gaussian mixtures and the standard {@code .fvecs} format (SIFT, GIST). */
public final class Datasets {

  private Datasets() {}

  /**
   * Gaussian mixture with {@code clusters} centres. Real embeddings are strongly clustered, and
   * uniform random data is a famously misleading ANN benchmark, so clustered data is the default.
   */
  public static float[][] gaussianMixture(int n, int dims, int clusters, float spread, long seed) {
    SplittableRandom rnd = new SplittableRandom(seed);
    float[][] centres = new float[clusters][dims];
    for (float[] c : centres) {
      for (int d = 0; d < dims; d++) {
        c[d] = (float) rnd.nextGaussian();
      }
    }
    float[][] out = new float[n][dims];
    for (int i = 0; i < n; i++) {
      float[] c = centres[rnd.nextInt(clusters)];
      for (int d = 0; d < dims; d++) {
        out[i][d] = c[d] + spread * (float) rnd.nextGaussian();
      }
    }
    return out;
  }

  /** Reads up to {@code limit} vectors from an {@code .fvecs} file (little endian int dim + floats). */
  public static float[][] readFvecs(Path path, int limit) throws IOException {
    List<float[]> out = new ArrayList<>();
    try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path), 1 << 20))) {
      byte[] dimBytes = new byte[4];
      while (out.size() < limit) {
        try {
          in.readFully(dimBytes);
        } catch (EOFException e) {
          break;
        }
        int dims = ByteBuffer.wrap(dimBytes).order(ByteOrder.LITTLE_ENDIAN).getInt();
        byte[] data = new byte[dims * 4];
        in.readFully(data);
        float[] v = new float[dims];
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(v);
        out.add(v);
      }
    }
    return out.toArray(new float[0][]);
  }

  /** Exact top-k for every query (parallel over queries). */
  public static List<List<ScoredDoc>> groundTruth(float[][] base, float[][] queries, int k,
                                                  VectorSimilarity sim) {
    float[][] prepared = new float[base.length][];
    IntStream.range(0, base.length).parallel().forEach(i -> prepared[i] = sim.prepare(base[i]));
    return IntStream.range(0, queries.length).parallel()
        .mapToObj(q -> ExactSearch.search(sim.prepare(queries[q]), k, prepared.length,
            i -> prepared[i], sim, null, "exact").hits())
        .toList();
  }
}
