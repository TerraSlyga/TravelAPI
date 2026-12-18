# TravelAPI k6 Performance Suite & Real-Time Monitoring

## 1. Start Local Database & Monitoring Stack (PostgreSQL 16 + Prometheus + Grafana)

From the project root:

```powershell
docker compose up -d postgres prometheus grafana
```

Services started:
- **PostgreSQL 16**: `127.0.0.1:5432` (`travel_api`)
- **Prometheus (Remote Write + Native Histograms enabled)**: `http://127.0.0.1:9090` (`POST /api/v1/write`)
- **Grafana (Auto-provisioned datasource & dashboard)**: `http://127.0.0.1:3000` (default login `admin` / `admin`, anonymous Viewer enabled)
  - Provisioned Dashboard: **TravelAPI k6 Real-Time Performance & Stage Transitions** (`docker/grafana/dashboards/travelapi-k6-dashboard.json`, UID: `travelapi-k6-perf`)

---

## 2. Stream k6 Metrics to Prometheus & Grafana

### Option A: Runner Scripts (Recommended)

**Windows PowerShell:**
```powershell
.\tests\performance-tests\run-with-monitoring.ps1 -Test smoke
.\tests\performance-tests\run-with-monitoring.ps1 -Test load
.\tests\performance-tests\run-with-monitoring.ps1 -Test stress
.\tests\performance-tests\run-with-monitoring.ps1 -Test spike
.\tests\performance-tests\run-with-monitoring.ps1 -Test endurance
```

**Linux / macOS / Git Bash:**
```bash
./tests/performance-tests/run-with-monitoring.sh smoke
./tests/performance-tests/run-with-monitoring.sh load
./tests/performance-tests/run-with-monitoring.sh stress
./tests/performance-tests/run-with-monitoring.sh spike
./tests/performance-tests/run-with-monitoring.sh endurance
```

### Option B: Direct `k6 run` Commands with Prometheus Remote Write

**PowerShell:**
```powershell
$env:K6_PROMETHEUS_RW_SERVER_URL = "http://127.0.0.1:9090/api/v1/write"
$env:K6_PROMETHEUS_RW_TREND_STATS = "avg,min,med,max,p(90),p(95),p(99)"
$env:K6_PROMETHEUS_RW_TREND_AS_NATIVE_HISTOGRAM = "true"

# Smoke Test
k6 run -o experimental-prometheus-rw --tag testid=smoke-local tests/performance-tests/smoke-test.js

# Standard Load Test
k6 run -o experimental-prometheus-rw --tag testid=load-local tests/performance-tests/load-test.js

# Stepping Stress Test (with stage tags & abortOnFail breaking-point detection)
k6 run -o experimental-prometheus-rw --tag testid=stress-local tests/performance-tests/stress-test.js

# Spike Test (100 -> 2000 -> 0 VUs with phase & recovery_window tags)
k6 run -o experimental-prometheus-rw --tag testid=spike-local tests/performance-tests/spike-test.js

# Endurance / Soak Test (200 VUs for 30m with time_window drift & leak tracking)
k6 run -o experimental-prometheus-rw --tag testid=endurance-local tests/performance-tests/endurance-test.js
```

---

## 3. Dashboard Panels (`travelapi-k6-dashboard.json`)

The provisioned Grafana dashboard visualizes:
1. **KPI Stat Row**: Active VUs, Throughput (`http_reqs`/s), `http_req_duration` `p(95)`, `http_req_failed` rate, and `optimistic_lock_conflicts` / HTTP `409` rate.
2. **Stage, Phase & Soak Window Transitions**: Stacked request throughput grouped by `stage` (`step_100vus`..`step_1200vus`, `recovery_0vus`), `phase` (`baseline`, `spike_surge`, `spike_hold`, `recovery`), and `time_window` (`w0_rampup`..`w7_rampdown`) overlaid with active VUs.
3. **HTTP Request Duration (`http_req_duration`)**: Live `avg`, `p(95)`, and `p(99)` curves supporting both k6 trend summary stats and Prometheus Native Histograms.
4. **HTTP Throughput (`http_reqs`)**: Total RPS, read vs. write split (`type`), and HTTP method/status breakdown.
5. **Failure Rate (`http_req_failed` & `api_errors`)**: Unexpected error ratio and failed requests/sec against `1%` warning and `5%` breaking-point threshold lines.
6. **Optimistic Locking Contention (`optimistic_lock_conflicts`)**: Live HTTP `409 Conflict` rate, `optimistic_lock_conflicts` metric, and version-retry throughput across plans and locations.
