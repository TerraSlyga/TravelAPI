#!/usr/bin/env bash
# ==============================================================================
# Runs TravelAPI k6 performance tests while streaming real-time metrics
# (avg, p95, p99, native histograms, counters, rates, and stage/phase tags)
# to the local Prometheus + Grafana stack via Prometheus Remote Write.
#
# Usage:
#   ./tests/performance-tests/run-with-monitoring.sh smoke
#   ./tests/performance-tests/run-with-monitoring.sh load
#   ./tests/performance-tests/run-with-monitoring.sh stress
#   ./tests/performance-tests/run-with-monitoring.sh spike
#   ./tests/performance-tests/run-with-monitoring.sh endurance
# ==============================================================================

set -euo pipefail

SUITE="${1:-load}"
shift || true

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RESULTS_DIR="${SCRIPT_DIR}/../../k6-results"
mkdir -p "${RESULTS_DIR}"

case "${SUITE}" in
  smoke)                  SCRIPT_NAME="smoke-test.js" ;;
  load)                   SCRIPT_NAME="load-test.js" ;;
  stress)                 SCRIPT_NAME="stress-test.js" ;;
  spike)                  SCRIPT_NAME="spike-test.js" ;;
  endurance)              SCRIPT_NAME="endurance-test.js" ;;
  crud)                   SCRIPT_NAME="crud-load-test.js" ;;
  location-management)    SCRIPT_NAME="location-management-load-test.js" ;;
  read-heavy)             SCRIPT_NAME="read-heavy-load-test.js" ;;
  write-heavy)            SCRIPT_NAME="write-heavy-load-test.js" ;;
  realistic-user-journey) SCRIPT_NAME="realistic-user-journey-test.js" ;;
  validation)             SCRIPT_NAME="validation-load-test.js" ;;
  *)
    echo "Unknown test suite '${SUITE}'. Supported: smoke, load, stress, spike, endurance, crud, location-management, read-heavy, write-heavy, realistic-user-journey, validation" >&2
    exit 1
    ;;
esac

BASE_URL="${BASE_URL:-http://127.0.0.1:4567}"
export K6_PROMETHEUS_RW_SERVER_URL="${K6_PROMETHEUS_RW_SERVER_URL:-http://127.0.0.1:9090/api/v1/write}"
export K6_PROMETHEUS_RW_TREND_STATS="${K6_PROMETHEUS_RW_TREND_STATS:-avg,min,med,max,p(90),p(95),p(99)}"
export K6_PROMETHEUS_RW_TREND_AS_NATIVE_HISTOGRAM="${K6_PROMETHEUS_RW_TREND_AS_NATIVE_HISTOGRAM:-true}"
export K6_PROMETHEUS_RW_PUSH_INTERVAL="${K6_PROMETHEUS_RW_PUSH_INTERVAL:-5s}"

TEST_ID="${TEST_ID:-travelapi-${SUITE}-$(date +%Y%m%d-%H%M%S)}"
SUMMARY_FILE="${RESULTS_DIR}/${TEST_ID}-summary.json"

echo "================================================================================"
echo "Running TravelAPI k6 test : ${SUITE} (${SCRIPT_NAME})"
echo "Target API BASE_URL       : ${BASE_URL}"
echo "Prometheus Remote Write   : ${K6_PROMETHEUS_RW_SERVER_URL}"
echo "Grafana Live Dashboard    : http://127.0.0.1:3000/d/travelapi-k6-perf?var-testid=${TEST_ID}"
echo "Test Run Tag (testid)     : ${TEST_ID}"
echo "================================================================================"

exec k6 run \
  -o experimental-prometheus-rw \
  --tag "testid=${TEST_ID}" \
  --tag "suite=${SUITE}" \
  -e "BASE_URL=${BASE_URL}" \
  --summary-export="${SUMMARY_FILE}" \
  "$@" \
  "${SCRIPT_DIR}/${SCRIPT_NAME}"
