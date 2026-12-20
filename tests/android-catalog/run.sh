#!/usr/bin/env bash
# Isolated catalog-add / stranded-row gate: compiles the non-Android Java
# sources against org.json and runs CatalogAddGate with a fake cloud.
# Usage: JAVA_HOME=/path/to/jdk ./run.sh [stage-dir]
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
stage="${1:-$here/../../android}"
javac="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/classes" "$tmp/work"
mapfile -d '' src < <(find "$stage/java" -name '*.java' \
  ! -name 'MainActivity.java' ! -name 'AndroidSessionVault.java' \
  ! -name 'FormalConnectivity.java' ! -name 'NativeAccountSecurityDialog.java' \
  ! -name 'NativeFavoriteHeader.java' ! -name 'NativeFixtureForm.java' \
  ! -name 'NativeLeanLoginForm.java' -print0 | sort -z)
"$javac" -encoding UTF-8 -cp "$here/json.jar" -d "$tmp/classes" "${src[@]}" "$here/CatalogAddGate.java" "$here/RealtimeGate.java" "$here/LoginLocalGate.java"
"$java" -cp "$tmp/classes:$here/json.jar" cn.lean.journal.CatalogAddGate "$tmp/work"
"$java" -cp "$tmp/classes:$here/json.jar" cn.lean.journal.RealtimeGate "$tmp/work" "$here/../matrix.cjs"
"$java" -cp "$tmp/classes:$here/json.jar" cn.lean.journal.LoginLocalGate "$tmp/work"
node "$here/renderer-catalog-gate.cjs"
