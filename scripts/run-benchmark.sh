#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
JAVA_BIN="${JAVA_HOME:+${JAVA_HOME}/bin/}java"
MVN_BIN="${MVN_BIN:-mvn}"
"$MVN_BIN" -q -pl data-agent-app -am compile dependency:build-classpath -Dmdep.outputFile=target/bench.cp
CP="$(cat data-agent-app/target/bench.cp)"
exec "$JAVA_BIN" -Dfile.encoding=UTF-8 -cp "data-agent-app/target/classes:${CP}" io.dataanaagent.app.BenchmarkCliMain "${1:-DataAnaAgent-100-Baseline}" "${2:-target/benchmark-baseline.json}"
