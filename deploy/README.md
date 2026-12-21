# Vercel demo

[Open the console](https://vector-similarity-search-platform.vercel.app/) · [Health](https://vector-similarity-search-platform.vercel.app/_health) · [Indexes](https://vector-similarity-search-platform.vercel.app/_cat/indices)

The deployment uses the same Java search implementation as the standalone server. Vercel serves the console as static files and routes API calls through a Node function. The function launches a bundled Java 21 process on a random loopback port. Each warm instance reuses one JVM. Cold starts rebuild the synthetic data in memory. An instance needs no external database, API key or persistent filesystem.

## Try it

1. Run a search with product p42. Switch between demo-products (HNSW), demo-flat (exact) and demo-ivf (int8). All three index the same 1,500 synthetic products with 64 dimensions.
2. Add the word waterproof and run again. The profile shows how reciprocal rank fusion combines BM25 and vector results. Try a category filter.
3. Use the graph explorer to watch a traversal. The browser submits graph parameters with every search. Seeded point generation and graph levels reproduce the same graph if the function switches workers.
4. Use the Quick preset to compare the algorithms on synthetic data. The function waits for the job and returns all rows in one response. Save the JSON before leaving the page. There is no shared job history.

## Deployment and verification

Use a Vercel project with the Other framework preset and the repository root as the project root. From a clean checkout of this branch run `vercel deploy --prod` with the appropriate project selected. The vercel.json settings drive the build. A file-based deployment is a snapshot. Rebuild it for subsequent revisions.

On Linux x86-64, run `bash deploy/build.sh` to build and test the same package. Use a clean working copy with Node 22+, curl and tar. The script downloads Corretto 21 and Maven 3.9.9 when needed, verifies vendor checksums, runs Maven verification, packages a reduced Java runtime and tests the adapter. The JDK follows the current Corretto 21 release. The generated public and runtime folders are disposable. The standalone server still uses the original jar console and supports writes.

The hosted API permits reads of the synthetic indexes, bounded searches, small benchmarks and graph exploration. Index administration, document writes, arbitrary data loading, maintenance and deletion are unavailable. Benchmark limits include 5,000 vectors, 64 dimensions, 120 queries, 18 sweep configurations and one active run per instance. There is no global quota across instances. Monitor usage before promoting the site to a large audience. For private collections, run the standalone server behind authentication with dedicated persistent storage and backups.
