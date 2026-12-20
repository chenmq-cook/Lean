#!/usr/bin/env bash
# Targeted add/edit/delete/offline/conflict matrix: ScopedRecordReceive
# (Java) + lean-sync-core plan (JS). Usage: JAVA_HOME=/path/to/jdk ./run.sh
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
stage="${1:-$here/../../android}"
javac="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/classes"
mapfile -d '' src < <(find "$stage/java" -name '*.java' \
  ! -name 'MainActivity.java' ! -name 'AndroidSessionVault.java' \
  ! -name 'FormalConnectivity.java' ! -name 'NativeAccountSecurityDialog.java' \
  ! -name 'NativeFavoriteHeader.java' ! -name 'NativeFixtureForm.java' \
  ! -name 'NativeLeanLoginForm.java' -print0 | sort -z)
"$javac" -encoding UTF-8 -cp "$here/../android-delete/json.jar" -d "$tmp/classes" "${src[@]}" "$here/MatrixGate.java"
"$java" -cp "$tmp/classes:$here/../android-delete/json.jar" cn.lean.journal.MatrixGate
node "$here/sync-core-matrix.cjs"
