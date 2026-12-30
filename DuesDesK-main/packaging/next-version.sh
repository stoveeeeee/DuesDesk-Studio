#!/usr/bin/env bash
# Prints the version for the next update: next-version.sh <version in pom.xml> [latest released version]
# Normally the last number goes up by one. A higher version in pom.xml wins, for a release you want to call 1.3.0 or 2.0.0.
set -euo pipefail
pom=$1; latest=${2:-}
if [ -z "$latest" ] || { [ "$pom" != "$latest" ] && [ "$(printf '%s\n%s\n' "$pom" "$latest" | sort -V | tail -1)" = "$pom" ]; }; then
  echo "$pom"
else
  echo "${latest%.*}.$(( ${latest##*.} + 1 ))"
fi
