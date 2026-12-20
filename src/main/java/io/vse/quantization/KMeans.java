package io.vse.quantization;

import io.vse.core.VectorUtil;
import java.util.SplittableRandom;
import java.util.stream.IntStream;

/**
 * Lloyd's k-means with k-means++ seeding. Assignment steps run in parallel on the common
 * fork/join pool. Empty clusters are re-seeded from the point farthest from its centroid.
 */
public final class KMeans {

  private KMeans() {}

  /**
   * Clusters {@code data} into {@code k} centroids under squared L2 distance.
   *
   * @return {@code k' x dims} centroids where {@code k' = min(k, data.length)}
   */
  public static float[][] fit(float[][] data, int k, int iterations, long seed) {
    if (data.length == 0) {
      throw new IllegalArgumentException("cannot cluster an empty data set");
    }
    k = Math.min(k, data.length);
    int dims = data[0].length;
    SplittableRandom rnd = new SplittableRandom(seed);
    float[][] centroids = seedPlusPlus(data, k, rnd);
    int[] assignment = new int[data.length];
    float[] dist = new float[data.length];

    for (int iter = 0; iter < iterations; iter++) {
      final float[][] c = centroids;
      IntStream.range(0, data.length).parallel().forEach(i -> {
        int best = nearest(data[i], c);
        assignment[i] = best;
        dist[i] = VectorUtil.squareDistance(data[i], c[best]);
      });

      float[][] sums = new float[k][dims];
      int[] counts = new int[k];
      for (int i = 0; i < data.length; i++) {
        int a = assignment[i];
        counts[a]++;
        float[] s = sums[a];
        float[] x = data[i];
        for (int d = 0; d < dims; d++) {
          s[d] += x[d];
        }
      }
      boolean[] taken = new boolean[data.length];
      for (int j = 0; j < k; j++) {
        if (counts[j] == 0) {
          // re-seed an empty cluster with the worst represented point
          int far = -1;
          for (int i = 0; i < data.length; i++) {
            if (!taken[i] && (far < 0 || dist[i] > dist[far])) {
              far = i;
            }
          }
          taken[far] = true;
          sums[j] = data[far].clone();
          dist[far] = 0f;
        } else {
          float inv = 1f / counts[j];
          for (int d = 0; d < dims; d++) {
            sums[j][d] *= inv;
          }
        }
      }
      centroids = sums;
    }
    return centroids;
  }

  public static int nearest(float[] x, float[][] centroids) {
    int best = 0;
    float bestDist = Float.MAX_VALUE;
    for (int j = 0; j < centroids.length; j++) {
      float d = VectorUtil.squareDistance(x, centroids[j]);
      if (d < bestDist) {
        bestDist = d;
        best = j;
      }
    }
    return best;
  }

  private static float[][] seedPlusPlus(float[][] data, int k, SplittableRandom rnd) {
    float[][] centroids = new float[k][];
    centroids[0] = data[rnd.nextInt(data.length)].clone();
    float[] minDist = new float[data.length];
    for (int i = 0; i < data.length; i++) {
      minDist[i] = VectorUtil.squareDistance(data[i], centroids[0]);
    }
    for (int j = 1; j < k; j++) {
      double total = 0;
      for (float d : minDist) {
        total += d;
      }
      int chosen;
      if (total <= 0) {
        chosen = rnd.nextInt(data.length);
      } else {
        double r = rnd.nextDouble() * total;
        chosen = data.length - 1;
        double acc = 0;
        for (int i = 0; i < data.length; i++) {
          acc += minDist[i];
          if (acc >= r) {
            chosen = i;
            break;
          }
        }
      }
      centroids[j] = data[chosen].clone();
      final float[] c = centroids[j];
      IntStream.range(0, data.length).parallel().forEach(i -> {
        float d = VectorUtil.squareDistance(data[i], c);
        if (d < minDist[i]) {
          minDist[i] = d;
        }
      });
    }
    return centroids;
  }
}
