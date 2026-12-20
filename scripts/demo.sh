#!/usr/bin/env bash
# End-to-end tour of the REST API. Start the server first:  java -jar target/vse.jar
set -euo pipefail
ES=${VSE_URL:-http://localhost:9400}
j() { curl -sS -H 'Content-Type: application/json' "$@"; echo; }

echo "== create index (HNSW, cosine, 4 dims)"
j -X DELETE "$ES/products" >/dev/null 2>&1 || true
j -X PUT "$ES/products" -d '{"dims": 4, "similarity": "cosine",
  "index": {"type": "hnsw", "m": 16, "ef_construction": 100}}'

echo "== bulk index"
curl -sS -H 'Content-Type: application/x-ndjson' -X POST "$ES/products/_bulk" --data-binary @- <<'NDJSON' | head -c 300; echo
{"index": {"_id": "1"}}
{"vector": [0.9, 0.1, 0.0, 0.1], "text": "lightweight trail running shoes", "category": "shoes", "price": 120}
{"index": {"_id": "2"}}
{"vector": [0.8, 0.2, 0.1, 0.0], "text": "waterproof hiking boots", "category": "shoes", "price": 180}
{"index": {"_id": "3"}}
{"vector": [0.1, 0.9, 0.1, 0.0], "text": "merino wool running shirt", "category": "shirts", "price": 70}
{"index": {"_id": "4"}}
{"vector": [0.0, 0.2, 0.9, 0.1], "text": "insulated winter hat", "category": "hats", "price": 35}
{"index": {"_id": "5"}}
{"vector": [0.7, 0.0, 0.0, 0.7], "text": "running socks, 3 pack", "category": "socks", "price": 15}
NDJSON

echo "== kNN"
j -X POST "$ES/products/_search" -d '{"knn": {"query_vector": [1, 0, 0, 0], "k": 3, "num_candidates": 50}, "_source": false}'

echo "== filtered kNN (price < 150), with execution profile"
j -X POST "$ES/products/_search" -d '{"knn": {"query_vector": [1, 0, 0, 0], "k": 3,
  "filter": {"range": {"price": {"lt": 150}}}}, "profile": true, "_source": false}'

echo "== hybrid: kNN + BM25 fused with RRF"
j -X POST "$ES/products/_search" -d '{"knn": {"query_vector": [0.2, 0.8, 0, 0], "k": 5},
  "query": {"match": {"text": "running"}}, "rank": {"rrf": {"rank_constant": 60}}, "size": 3}'

echo "== stats"
j "$ES/products/_stats"
