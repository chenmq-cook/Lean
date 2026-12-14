#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/.."
out=$(mktemp -d)
jar=${TEST_JSON_JAR:?Set TEST_JSON_JAR to the Android JSON test dependency}
java -m jdk.compiler/com.sun.tools.javac.Main -encoding UTF-8 -classpath "$jar" -d "$out" java/cn/lean/journal/Journal.java tests/StorageTest.java tests/GoalHistoryTest.java
java -cp "$out:$jar" cn.lean.journal.StorageTest
java -cp "$out:$jar" cn.lean.journal.GoalHistoryTest
