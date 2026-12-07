#!/usr/bin/env bash
set -euo pipefail

PROJECT_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_ROOT"

OUT_DIR="$PROJECT_ROOT/out"
rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR"

find src/main/java -name '*.java' -exec javac -encoding UTF-8 -d "$OUT_DIR" {} +

TARGET_REPO="${1:-$PROJECT_ROOT}"
exec java -cp "$OUT_DIR" com.gitdb.vcs.Main "$TARGET_REPO"
