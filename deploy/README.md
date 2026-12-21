# Vercel demo

[Open the console](https://vector-similarity-search-platform.vercel.app/) · [Health](https://vector-similarity-search-platform.vercel.app/_health) · [Indexes](https://vector-similarity-search-platform.vercel.app/_cat/indices)

The deployment uses the same Java search implementation as the standalone server. Vercel serves the console as static files and routes API calls through a Node function. The function launches a bundled Java 21 process on a random loopback port. Each warm instance reuses one JVM. Cold starts rebuild the synthetic data in memory. An instance needs no external database, API key or persistent filesystem.

## Try it

1. Run a search with product p42. Switch between demo-products (HNSW), demo-flat (exact) and demo-ivf (int8). All three index the same 1,500 synthetic products with 64 dimensions.
2. Add the word waterproof and run again. The profile shows how reciprocal rank fusion combines BM25 and vector results. Try a category filter.
3. Use the graph explorer to watch a traversal. The browser submits graph parameters with every search. Seeded point generation and graph levels reproduce the same graph if the function switches workers.
4. Use the Quick preset to compare the algorithms on synthetic data. The function waits for the job and returns all rows in one response. Save the JSON before leaving the page. There is no shared job history.

## Deployment and verification

See [docs/DEPLOYMENT.md](../docs/DEPLOYMENT.md) for the build script, the manual CI workflow
(`.github/workflows/deploy-demo.yml`: build, deploy without the domain, verify with
`deploy/verify.mjs`, then promote), rollback, and the limits that apply. A local check:

```bash
bash deploy/build.sh                    # tests, runtime, console copy, adapter smoke test
node deploy/verify.mjs https://<deployment> 0.2.0-SNAPSHOT
```

The hosted API permits reads of the synthetic indexes, bounded searches, small benchmarks, graph
exploration, the health probes and `/_metrics`. Index administration, document writes, arbitrary
data loading, maintenance and deletion are unavailable. They are refused both by the adapter's
allowlist and by the engine, which runs in read-only mode with the `demo` limits. Rate limits
apply per visitor within an instance; there is no global quota across instances. For private
collections, run the standalone server (`deploy/standalone/`) with API keys, persistent storage
and backups.
