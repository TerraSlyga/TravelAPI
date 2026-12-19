#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

if [ -f "/app/BOOT-INF/classes/sumdu/edu/ua/travelapi/sharding/cli/ShardSqlMigrationCli.class" ]; then
  exec java org.springframework.boot.loader.launch.JarLauncher --migrate-sql "$@"
fi

find_app_jar() {
  find target -maxdepth 1 -type f -name '*.jar' ! -name '*.original' 2>/dev/null | head -n 1
}

APP_JAR="$(find_app_jar)"
if [ -z "$APP_JAR" ]; then
  echo "Building TravelAPI JAR..." >&2
  ./mvnw -q -DskipTests package
  APP_JAR="$(find_app_jar)"
fi

exec java -jar "$APP_JAR" --migrate-sql "$@"
