package io.vse.server.security;

/** What a request needs. Each HTTP route maps to exactly one permission. */
public enum Permission {
  /** Search, get documents, read settings and statistics. */
  READ,
  /** Index, update and delete documents; bulk; flush. */
  WRITE,
  /** Create and delete indices, force merge, load demo data. */
  MANAGE,
  /** Run benchmark jobs and build explorer graphs (CPU-bound, no persistent state). */
  BENCH
}
