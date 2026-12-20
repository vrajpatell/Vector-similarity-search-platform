package io.vse.index.ivf;

import java.util.Locale;

/**
 * IVF parameters.
 *
 * @param nlist number of k-means partitions (rule of thumb: ~sqrt(n) to 4*sqrt(n))
 * @param nprobe default number of partitions scanned per query
 * @param quantization how vectors are stored inside the posting lists
 * @param pqM number of PQ sub-quantizers (bytes per vector) when {@code quantization == PQ}
 * @param trainingThreshold vectors buffered (and served exactly) before k-means is trained
 * @param oversample quantized candidates retrieved per requested hit before exact rescoring
 * @param kmeansIterations Lloyd iterations for the coarse quantizer
 */
public record IvfConfig(int nlist, int nprobe, Quantization quantization, int pqM,
                        int trainingThreshold, float oversample, int kmeansIterations) {

  public enum Quantization {
    NONE, INT8, PQ;

    public static Quantization parse(String s) {
      return valueOf(s.trim().toUpperCase(Locale.ROOT));
    }
  }

  public IvfConfig {
    if (nlist < 1) {
      throw new IllegalArgumentException("nlist must be > 0");
    }
    if (nprobe < 1) {
      throw new IllegalArgumentException("nprobe must be > 0");
    }
    if (quantization == null) {
      quantization = Quantization.NONE;
    }
    if (trainingThreshold < nlist) {
      throw new IllegalArgumentException("training_threshold must be >= nlist");
    }
    if (oversample < 1f) {
      throw new IllegalArgumentException("oversample must be >= 1");
    }
  }

  public static IvfConfig of(int nlist, int nprobe, Quantization quantization, int pqM) {
    return new IvfConfig(nlist, nprobe, quantization, pqM, Math.max(1_000, nlist * 32), 3f, 10);
  }
}
