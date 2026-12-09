#!/usr/bin/env bash
# Retry Maven when parallel CI jobs trip Maven Central HTTP 429 / transfer errors.
# Usage: scripts/ci-mvn-with-central-retry.sh [mvn args...]
set -euo pipefail

attempts="${ATT_MAVEN_CENTRAL_RETRY_ATTEMPTS:-8}"
case "$attempts" in
  [1-9]|[1-9][0-9]) ;;
  *)
    echo "Invalid ATT_MAVEN_CENTRAL_RETRY_ATTEMPTS='$attempts'" >&2
    exit 2
    ;;
esac

# Desynchronize parallel CI jobs that all hit Central at checkout+setup completion.
jitter_max="${ATT_MAVEN_CENTRAL_JITTER_SECONDS:-20}"
if [ "$jitter_max" -gt 0 ] 2>/dev/null; then
  jitter=$(( (RANDOM % jitter_max) + 1 ))
  echo "Maven Central retry helper: initial jitter ${jitter}s" >&2
  sleep "$jitter"
fi

# Prefer both Resolver and Wagon knobs; Maven versions differ on which transport is active.
# "attempt 1 of 4" in CI logs means the default count=3 is still in force unless these stick.
http_retries=(
  -Daether.connector.http.retryHandler.count="${ATT_MAVEN_HTTP_RETRY_COUNT:-10}"
  -Daether.connector.http.retryHandler.requestSentEnabled=true
  -Dmaven.wagon.http.retryHandler.count="${ATT_MAVEN_HTTP_RETRY_COUNT:-10}"
  -Dmaven.wagon.http.retryHandler.requestSentEnabled=true
)

for attempt in $(seq 1 "$attempts"); do
  log="$(mktemp)"
  if mvn "${http_retries[@]}" "$@" 2>&1 | tee "$log"; then
    exit 0
  fi
  if ! grep -Eq '429 Too Many Requests|Could not transfer artifact|Could not transfer|Plugin .+ could not be resolved|Connection reset|Remote host terminated the handshake|HTTP Status: 429|Transfer failed' "$log"; then
    echo "Maven failed without a Maven Central transfer error; not retrying" >&2
    exit 1
  fi
  # Exponential-ish backoff with jitter: 20s, 40s, 60s, ... capped at 120s.
  # Keeps multi-attempt recovery inside typical 25m job budgets when Central rate-limits.
  backoff=$((attempt * 20))
  if [ "$backoff" -gt 120 ]; then backoff=120; fi
  jitter=$(( (RANDOM % 15) + 1 ))
  wait=$((backoff + jitter))
  echo "Maven Central attempt ${attempt}/${attempts} failed; backing off ${wait}s before retry" >&2
  sleep "$wait"
done
exit 1
