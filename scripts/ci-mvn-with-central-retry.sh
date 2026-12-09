#!/usr/bin/env bash
# Retry Maven when parallel CI jobs trip Maven Central HTTP 429 / transfer errors.
# Usage: scripts/ci-mvn-with-central-retry.sh [mvn args...]
set -euo pipefail

attempts="${ATT_MAVEN_CENTRAL_RETRY_ATTEMPTS:-4}"
case "$attempts" in
  [1-9]|[1-9][0-9]) ;;
  *)
    echo "Invalid ATT_MAVEN_CENTRAL_RETRY_ATTEMPTS='$attempts'" >&2
    exit 2
    ;;
esac

# Ensure aether retries are high enough for a single attempt before the outer loop.
aether_retry=(-Daether.connector.http.retryHandler.count="${ATT_MAVEN_HTTP_RETRY_COUNT:-8}")
case " $* " in
  *" -Daether.connector.http.retryHandler.count="*) aether_retry=() ;;
esac

for attempt in $(seq 1 "$attempts"); do
  log="$(mktemp)"
  if mvn ${aether_retry[@]+"${aether_retry[@]}"} "$@" 2>&1 | tee "$log"; then
    exit 0
  fi
  if ! grep -Eq '429 Too Many Requests|Could not transfer artifact|Connection reset|Remote host terminated the handshake|HTTP Status: 429' "$log"; then
    echo "Maven failed without a Maven Central transfer error; not retrying" >&2
    exit 1
  fi
  echo "Maven Central attempt ${attempt}/${attempts} failed; backing off before retry" >&2
  sleep $((attempt * 15))
done
exit 1
