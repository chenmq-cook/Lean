#!/usr/bin/env bash
# Isolated meal-delete gate: compiles the non-Android Java sources against
# org.json and runs MealDeleteGate with a fake cloud. Usage:
#   JAVA_HOME=/path/to/jdk ./run.sh [stage-dir]
# Default stage is the fixed copy; pass the handover stage to reproduce the
# original review loop (expected to FAIL there).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
stage="${1:-$here/../../android}"
javac="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
java="${JAVA_HOME:+$JAVA_HOME/bin/}java"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/classes" "$tmp/work"
# Exclude the seven files that import android.* (UI/vault); the delete lane
# and its sync neighbours compile and run on a plain JVM.
mapfile -d '' src < <(find "$stage/java" -name '*.java' \
  ! -name 'MainActivity.java' ! -name 'AndroidSessionVault.java' \
  ! -name 'FormalConnectivity.java' ! -name 'NativeAccountSecurityDialog.java' \
  ! -name 'NativeFavoriteHeader.java' ! -name 'NativeFixtureForm.java' \
  ! -name 'NativeLeanLoginForm.java' -print0 | sort -z)
"$javac" -encoding UTF-8 -cp "$here/json.jar" -d "$tmp/classes" "${src[@]}" "$here/MealDeleteGate.java"
"$java" -cp "$tmp/classes:$here/json.jar" cn.lean.journal.MealDeleteGate "$tmp/work"
node "$here/renderer-delete-gate.cjs"
