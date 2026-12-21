#!/usr/bin/env bash
set -euo pipefail

# Offline-safe runner for DataAgentQuickStartMain (uses local compiled module classes + cached M2 jars).
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
M2_REPO="${M2_REPO:-$HOME/.m2/repository}"

if [ ! -d "${ROOT_DIR}/data-agent-examples/target/classes" ]; then
  echo "Compiled classes not found. Please run 'mvn -o test-compile' (or 'mvn test-compile') first." >&2
  exit 1
fi

CP=""
for mod in data-agent-spi data-agent-core data-agent-runtime data-agent-semantic data-agent-learning data-agent-plugins data-agent-examples; do
  CP="${CP:+${CP}:}${ROOT_DIR}/${mod}/target/classes"
done

for jar in \
  "com/fasterxml/jackson/core/jackson-databind/2.19.2/jackson-databind-2.19.2.jar" \
  "com/fasterxml/jackson/core/jackson-core/2.19.2/jackson-core-2.19.2.jar" \
  "com/fasterxml/jackson/core/jackson-annotations/2.19.2/jackson-annotations-2.19.2.jar" \
  "com/fasterxml/jackson/dataformat/jackson-dataformat-yaml/2.19.2/jackson-dataformat-yaml-2.19.2.jar" \
  "com/fasterxml/jackson/datatype/jackson-datatype-jsr310/2.19.2/jackson-datatype-jsr310-2.19.2.jar" \
  "org/yaml/snakeyaml/2.4/snakeyaml-2.4.jar" \
  "org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17.jar" \
  "com/h2database/h2/2.3.232/h2-2.3.232.jar" \
  "com/zaxxer/HikariCP/6.3.3/HikariCP-6.3.3.jar"; do
  CP="${CP}:${M2_REPO}/${jar}"
done

JAVA_BIN="${JAVA_HOME:+${JAVA_HOME}/bin/}java"
cd "${ROOT_DIR}"
exec "${JAVA_BIN}" -Dfile.encoding=UTF-8 -cp "${CP}" io.dataanaagent.examples.DataAgentQuickStartMain "$@"
