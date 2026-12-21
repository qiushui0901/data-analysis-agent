#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
jar=data-agent-app/target/data-agent-app-0.1.0-SNAPSHOT.jar
if [[ ! -f "$jar" ]]; then
  mvn package
fi
if [[ -z "${DEMO_PASSWORD:-}" ]]; then
  DEMO_PASSWORD="$(openssl rand -hex 20)"
  export DEMO_PASSWORD
  printf 'Local demo only. Username demo, temporary password %s\n' "$DEMO_PASSWORD" >&2
fi
exec "${JAVA_HOME:+${JAVA_HOME}/bin/}java" -jar "$jar" "$@"
