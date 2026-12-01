#!/bin/bash

set -euo pipefail

log_file="$(mktemp)"
trap 'rm -f "$log_file"' EXIT HUP INT TERM

attempt=1
while [ "$attempt" -le 3 ]; do
  if mvn -B -ntp "$@" 2>&1 | tee "$log_file"; then
    exit 0
  else
    status=$?
    cat "$log_file"
  fi

  if ! grep -Eqi 'status code:[[:space:]]*429|HTTP[[:space:]]+429|Too Many Requests \(429\)' "$log_file"; then
    exit "$status"
  fi

  if [ "$attempt" -eq 3 ]; then
    echo "A Maven repository returned HTTP 429 after $attempt attempts" >&2
    exit "$status"
  fi

  delay=$((10 * (2 ** (attempt - 1))))
  echo "A Maven repository returned HTTP 429. Retrying in ${delay}s (attempt $((attempt + 1)) of 3)." >&2
  sleep "$delay"
  attempt=$((attempt + 1))
done
