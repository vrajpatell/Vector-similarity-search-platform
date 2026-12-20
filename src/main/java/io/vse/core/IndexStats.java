package io.vse.core;

/**
 * Size accounting for an index.
 *
 * @param count number of vectors
 * @param rawVectorBytes bytes used by full precision vectors
 * @param structureBytes bytes used by the index structure (graph, centroids, codes)
 * @param hotBytes bytes that must be memory resident for fast search; for quantized indices the
 *     full precision vectors are only read during rescoring and can live on disk
 * @param description short human readable description
 */
public record IndexStats(long count, long rawVectorBytes, long structureBytes, long hotBytes,
                         String description) {}
