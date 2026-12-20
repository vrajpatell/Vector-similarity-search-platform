# Contributing

Thanks for helping! This project is built by people in different time zones who rarely meet. These
guidelines exist so that collaborating asynchronously over the internet stays pleasant and
productive.

## Ground rules

- **Be respectful, assume good intent, and be specific.** Critique code and ideas, never people.
  "This allocates per candidate in the hot loop; could we reuse the buffer?" beats "this is slow".
- **Write for a reader who can't ask you.** PR descriptions, issues and design docs should make
  sense to someone 9 hours away reading them with their morning coffee.
- **Disagree in the open, decide in writing.** When a thread stalls, summarize the options and
  trade-offs, propose a decision and a deadline, and record the outcome on the issue.

## Workflow

1. **Non-trivial changes start with an issue.** For a new index type, a storage format change, or
   an API change, use the *Design proposal* template. Agreeing on the approach before code saves
   everyone a rewrite.
2. Fork, branch from `main` (`feature/…`, `fix/…`), keep PRs small and focused. Several small PRs
   review faster than one large one.
3. `mvn verify` must pass. CI runs on JDK 21 and 23, plus a benchmark smoke test and an
   Elasticsearch comparison.
4. Fill in the PR template. **Evidence over adjectives**: performance or relevance changes include
   before/after benchmark numbers from the same machine and data.
5. Squash-merge once you have approval and CI is green. The PR title becomes the commit message.

## Reviews

- Reviewers aim for a first response within one business day in their time zone.
- Label comments: **blocking** (must fix), **suggestion** (take it or leave it), **nit**
  (cosmetic), **question** (I'm trying to understand). Unlabeled means suggestion.
- Authors: reply to every blocking comment (either with a fix or a reason) and resolve your own threads.
- Approve when the change is a net improvement. "Perfect" is a follow-up issue.

## Code standards

- Java 21, no new runtime dependencies without discussion (Jackson is the only one today).
- **Hot paths** (`VectorUtil`, graph search, posting scans): no allocation per candidate, no
  boxing, no streams. Prove it with the benchmark.
- **Concurrency**: document the locking/visibility model in the class Javadoc. Never hold two
  monitors at once in index code. Add a concurrent test for any new shared structure.
- **Storage formats** are versioned. Changes need a compatibility note and a corruption test.
- Tests accompany behaviour changes; recall tests assert floors, not exact numbers.

## Benchmarking

```bash
mvn -q -DskipTests package
java -cp target/vse.jar io.vse.bench.Benchmark --n 100000 --dims 128 --suite all
# real data: --base sift_base.fvecs --query sift_query.fvecs --similarity l2_norm
# vs Elasticsearch:
docker compose up -d elasticsearch
java -cp target/vse.jar io.vse.es.EsCompare --es http://localhost:9200
```

Report `recall@k`, `QPS`, `p99` and **scored/query**. The last one is hardware independent and is
the best signal for algorithmic changes.

## Using AI tools

AI assistants are welcome for drafting code, tests, benchmarks and docs, and for exploring
unfamiliar code or bugs. The rules:

- **You own the outcome.** You have read every line you submit, can explain it in review, and
  have run the tests and benchmarks yourself.
- **Verify, don't trust.** Generated concurrency code, numerical kernels and storage code get
  extra scrutiny: write the test that would catch the subtle bug.
- **Disclose** meaningful AI assistance in the PR template, so reviewers can calibrate.
