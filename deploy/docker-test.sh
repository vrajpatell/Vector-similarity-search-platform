#!/usr/bin/env bash
set -euo pipefail
docker build --tag vse:ci .
id=$(docker run -d -e VSE_SECURITY=read-only -p 127.0.0.1::9400 vse:ci)
cleanup() {
  if [[ $? != 0 ]]; then
    docker logs "$id"
    docker inspect --format '{{json .State.Health}}' "$id"
  fi
  docker rm -fv "$id" >/dev/null
}
trap cleanup EXIT
for attempt in 1 2; do
  if [[ $attempt == 2 ]]; then docker restart "$id" >/dev/null; fi
  for i in {1..60}; do
    [[ $(docker inspect --format '{{.State.Running}}' "$id") == true ]] || exit 1
    [[ $(docker inspect --format '{{.State.Health.Status}}' "$id") == healthy ]] && break
    sleep 2
  done
  [[ $(docker inspect --format '{{.State.Health.Status}}' "$id") == healthy ]]
  [[ $(docker exec "$id" id -u) == 10001 ]]
  url="http://$(docker port "$id" 9400/tcp)"
  curl --max-time 5 -fsS "$url/_health/live"
  curl --max-time 5 -fsS "$url/_health/ready" | jq -e '.status == "ready"'
  echo "Image healthy, ready and running as uid 10001 (start $attempt)"
done
