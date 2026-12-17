#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Retry dependency/plugin resolution failures only, not build or test failures.
set -euo pipefail
log=$(mktemp)
trap 'rm -f "$log"' EXIT
for attempt in 1 2 3; do
    extra=()
    if [[ "$attempt" != 1 ]]; then extra+=(--refresh-dependencies); fi
    set +e
    ./gradlew --no-daemon --max-workers=2 "${extra[@]}" "$@" 2>&1 | tee "$log"
    status=${PIPESTATUS[0]}
    set -e
    if (( status == 0 )); then exit 0; fi
    if (( attempt == 3 )) || ! grep -Eq 'could not resolve plugin artifact|Plugin \[id: .*\] was not found|Could not (GET|HEAD).*https?://|Could not resolve all (files|artifacts)|Read timed out|Connection reset' "$log"; then
        exit "$status"
    fi
    printf 'Gradle resolution failed (attempt %s/3); retrying after backoff.\n' "$attempt" >&2
    sleep "$((attempt * 10))"
done
