package io.vse.core;

import java.util.Locale;

/**
 * Similarity functions. Every function returns a score where <em>higher is better</em> and which is
 * non-negative, mirroring the score transforms Elasticsearch applies to {@code dense_vector} fields
 * so that kNN scores can be combined with lexical scores.
 */
public enum VectorSimilarity {

  /** {@code 1 / (1 + l2^2)}. Named {@code l2_norm} in Elasticsearch. */
  EUCLIDEAN("l2_norm") {
    @Override
    public float compare(float[] a, float[] b) {
      return 1f / (1f + VectorUtil.squareDistance(a, b));
    }

    @Override
    public float fromDot(float dot, float queryNormSq, float docNormSq) {
      float d2 = Math.max(0f, queryNormSq + docNormSq - 2f * dot);
      return 1f / (1f + d2);
    }
  },

  /** {@code (1 + dot) / 2}; vectors are expected to be unit length. */
  DOT_PRODUCT("dot_product") {
    @Override
    public float compare(float[] a, float[] b) {
      return Math.max((1f + VectorUtil.dot(a, b)) / 2f, 0f);
    }

    @Override
    public float fromDot(float dot, float queryNormSq, float docNormSq) {
      return Math.max((1f + dot) / 2f, 0f);
    }
  },

  /** Cosine. Vectors are normalized on the way in so scoring reduces to a dot product. */
  COSINE("cosine") {
    @Override
    public float compare(float[] a, float[] b) {
      return Math.max((1f + VectorUtil.dot(a, b)) / 2f, 0f);
    }

    @Override
    public float fromDot(float dot, float queryNormSq, float docNormSq) {
      return Math.max((1f + dot) / 2f, 0f);
    }

    @Override
    public float[] prepare(float[] v) {
      VectorUtil.checkFinite(v);
      return VectorUtil.normalize(v);
    }
  },

  /** Un-normalized inner product, mapped onto a positive monotone score. */
  MAX_INNER_PRODUCT("max_inner_product") {
    @Override
    public float compare(float[] a, float[] b) {
      return scaleMaxInnerProduct(VectorUtil.dot(a, b));
    }

    @Override
    public float fromDot(float dot, float queryNormSq, float docNormSq) {
      return scaleMaxInnerProduct(dot);
    }
  };

  private final String esName;

  VectorSimilarity(String esName) {
    this.esName = esName;
  }

  /** Similarity score between two prepared vectors. Higher means more similar. */
  public abstract float compare(float[] a, float[] b);

  /**
   * Converts an (approximate) dot product plus squared norms into this similarity's score. Used by
   * quantized scorers that estimate {@code q·x} without materializing {@code x}.
   */
  public abstract float fromDot(float dot, float queryNormSq, float docNormSq);

  /**
   * Validates a vector and converts it to the representation stored in indices. Returns a copy so
   * callers may reuse their arrays.
   */
  public float[] prepare(float[] v) {
    VectorUtil.checkFinite(v);
    return v.clone();
  }

  /** The name Elasticsearch uses for this similarity in {@code dense_vector} mappings. */
  public String esName() {
    return esName;
  }

  static float scaleMaxInnerProduct(float dot) {
    return dot < 0f ? 1f / (1f - dot) : dot + 1f;
  }

  public static VectorSimilarity parse(String s) {
    String n = s.trim().toLowerCase(Locale.ROOT);
    return switch (n) {
      case "l2", "l2_norm", "euclidean" -> EUCLIDEAN;
      case "dot", "dot_product" -> DOT_PRODUCT;
      case "cosine" -> COSINE;
      case "mip", "max_inner_product" -> MAX_INNER_PRODUCT;
      default -> throw new IllegalArgumentException("unknown similarity [" + s + "]");
    };
  }
}
