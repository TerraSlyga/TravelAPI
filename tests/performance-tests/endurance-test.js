/**
 * ============================================================================
 * ENDURANCE / SOAK TEST (SUSTAINED LOAD, LATENCY DRIFT & MEMORY LEAK DETECTION)
 * ============================================================================
 *
 * МЕТА:
 * Перевірити довготривалу стабільність Travel Planner API під безперервним
 * навантаженням 200 VUs протягом 30 хвилин (загальна тривалість тесту — 40 хв),
 * щоб виявити поступову деградацію продуктивності, дрейф затримок (latency drift),
 * ознаки витоків пам'яті / пулу з'єднань БД (memory & connection pool leaks)
 * та нестабільність частоти помилок (error-rate stability).
 *
 * ПРОФІЛЬ НАВАНТАЖЕННЯ (options.stages):
 * 1. Ramp-up        (5m):  0   → 200 VUs (плавний вихід на робочий режим)
 * 2. Sustained Hold (30m): 200 → 200 VUs (тривале утримання навантаження — soak)
 * 3. Ramp-down      (5m):  200 → 0   VUs (контрольоване завершення активних сесій)
 *
 * КЛЮЧОВІ МЕХАНІЗМИ:
 * 1. Time-Window Tagging (exec.vu.tags.time_window & exec.vu.tags.phase):
 *    увесь 40-хвилинний прогін розбивається на часові вікна:
 *    - w0_rampup   (00m..05m)
 *    - w1_soak..w6_soak (шість 5-хвилинних вікон тривалого навантаження 05m..35m)
 *    - w7_rampdown (35m..40m)
 *    Усі HTTP-запити з utils/api-client.js, checks та кастомні метрики автоматично
 *    отримують тег time_window для порівняння ранніх та пізніх вікон soak-фази.
 * 2. Детекція Latency Drift, Memory Leak Symptoms & Error-Rate Stability:
 *    - порівняння першої третини soak-фази (w1..w2) з останньою третиною (w5..w6),
 *    - аналіз монотонного зростання p(95)/p(99)/avg latency та GC/heap pressure
 *      (хвостові сплески p(99)/p(95) + поступовий ріст часу відповіді /health та БД),
 *    - контроль збалансованого життєвого циклу даних (створені плани видаляються в кінці
 *      ітерації), щоб відокремити справжній витік пам'яті/ресурсів JVM/HikariCP від
 *      штучного розростання таблиць у БД.
 * 3. Optimistic Locking:
 *    усі оновлення планів (PUT /api/travel-plans/{id}) та локацій (PUT /api/locations/{id})
 *    передають обов'язковий version і коректно обробляють 409 Conflict із retry.
 *
 * ============================================================================
 */

import { check, group, sleep } from 'k6';
import exec from 'k6/execution';
import { Counter, Rate, Trend } from 'k6/metrics';
import {
  BASE_URL,
  DEFAULT_THRESHOLDS,
  LOAD_THRESHOLDS,
  MONITORING_OPTIONS,
} from '../config/endpoints.js';
import {
  checkHealth,
  listTravelPlans,
  createTravelPlan,
  getTravelPlan,
  updateTravelPlan,
  deleteTravelPlan,
  verifyPlanDeleted,
  addLocation,
  updateLocation,
  deleteLocation,
  thinkTime,
} from '../utils/api-client.js';
import {
  generateTravelPlan,
  generateTravelPlanUpdate,
  generateLocation,
  generateLocationWithDates,
} from '../utils/data-generator.js';

// ============================================================================
// ПАРАМЕТРИ КОНФІГУРАЦІЇ (з підтримкою ENV-перевизначення)
// ============================================================================

const ENDURANCE_VUS = parseInt(__ENV.ENDURANCE_VUS || '200', 10);

const RAMPUP_DURATION = __ENV.RAMPUP_DURATION || '5m';
const SOAK_HOLD_DURATION = __ENV.SOAK_HOLD_DURATION || '30m';
const RAMPDOWN_DURATION = __ENV.RAMPDOWN_DURATION || '5m';

const SOAK_WINDOW_COUNT = parseInt(__ENV.SOAK_WINDOW_COUNT || '6', 10);

// Пороги стабільності для кожного часового вікна soak-фази
const SOAK_MAX_P95_MS = parseInt(__ENV.SOAK_MAX_P95_MS || '800', 10);
const SOAK_MAX_P99_MS = parseInt(__ENV.SOAK_MAX_P99_MS || '1600', 10);
const SOAK_MAX_ERROR_RATE = parseFloat(__ENV.SOAK_MAX_ERROR_RATE || '0.01');

// Критерії діагностики дрейфу затримок (drift) та підозри на memory/resource leak
const DRIFT_WARNING_RATIO = parseFloat(__ENV.DRIFT_WARNING_RATIO || '1.25'); // +25% p(95) drift
const LEAK_SUSPECT_RATIO = parseFloat(__ENV.LEAK_SUSPECT_RATIO || '1.50');   // +50% monotonic p(95) growth
const ERROR_DRIFT_PP_LIMIT = parseFloat(__ENV.ERROR_DRIFT_PP_LIMIT || '0.005'); // +0.5% росту помилок

const SEED_PLANS_COUNT = parseInt(__ENV.SEED_PLANS_COUNT || '16', 10);

// ============================================================================
// ПОБУДОВА ЧАСОВИХ ВІКОН (TIME WINDOWS) ДЛЯ ВІДСТЕЖЕННЯ ДЕГРАДАЦІЇ ТА ДРЕЙФУ
// ============================================================================

/**
 * Конвертує k6-рядок тривалості ('5m', '30m', '30s') у мілісекунди
 * @param {string} durationStr - Рядок тривалості
 * @returns {number} Тривалість у мс
 */
function parseDurationToMs(durationStr) {
  const regex = /(\d+(?:\.\d+)?)(ms|s|m|h)/g;
  let totalMs = 0;
  let match;
  while ((match = regex.exec(durationStr)) !== null) {
    const val = parseFloat(match[1]);
    const unit = match[2];
    if (unit === 'ms') totalMs += val;
    else if (unit === 's') totalMs += val * 1000;
    else if (unit === 'm') totalMs += val * 60 * 1000;
    else if (unit === 'h') totalMs += val * 3600 * 1000;
  }
  return totalMs > 0 ? totalMs : 300000;
}

const RAMPUP_MS = parseDurationToMs(RAMPUP_DURATION);
const SOAK_TOTAL_MS = parseDurationToMs(SOAK_HOLD_DURATION);
const RAMPDOWN_MS = parseDurationToMs(RAMPDOWN_DURATION);

/**
 * Будує послідовні часові вікна для тегування всіх метрик упродовж тесту:
 * - w0_rampup (фаза виходу на 200 VUs)
 * - w1_soak .. w6_soak (рівні інтервали утримання 200 VUs, за замовчуванням по 5 хв)
 * - w7_rampdown (фаза зниження 200 -> 0 VUs)
 */
function buildEnduranceTimeWindows() {
  const windows = [];

  windows.push({
    id: 'w0_rampup',
    phase: 'rampup',
    index: 0,
    startMs: 0,
    endMs: RAMPUP_MS,
    rangeLabel: formatMinuteSpan(0, RAMPUP_MS),
  });

  const bucketMs = Math.max(1000, Math.floor(SOAK_TOTAL_MS / SOAK_WINDOW_COUNT));
  for (let i = 0; i < SOAK_WINDOW_COUNT; i++) {
    const startMs = RAMPUP_MS + i * bucketMs;
    const endMs =
      i === SOAK_WINDOW_COUNT - 1 ? RAMPUP_MS + SOAK_TOTAL_MS : RAMPUP_MS + (i + 1) * bucketMs;

    windows.push({
      id: `w${i + 1}_soak`,
      phase: 'soak',
      index: i + 1,
      startMs,
      endMs,
      rangeLabel: formatMinuteSpan(startMs, endMs),
    });
  }

  const rampDownStart = RAMPUP_MS + SOAK_TOTAL_MS;
  const rampDownEnd = rampDownStart + RAMPDOWN_MS;
  windows.push({
    id: `w${SOAK_WINDOW_COUNT + 1}_rampdown`,
    phase: 'rampdown',
    index: SOAK_WINDOW_COUNT + 1,
    startMs: rampDownStart,
    endMs: rampDownEnd + 60000,
    rangeLabel: formatMinuteSpan(rampDownStart, rampDownEnd),
  });

  return windows;
}

function formatMinuteSpan(startMs, endMs) {
  const fmt = (ms) => {
    const totalSec = Math.round(ms / 1000);
    const mins = Math.floor(totalSec / 60);
    const secs = totalSec % 60;
    return secs === 0
      ? `${String(mins).padStart(2, '0')}m`
      : `${String(mins).padStart(2, '0')}m${String(secs).padStart(2, '0')}s`;
  };
  return `${fmt(startMs)}..${fmt(endMs)}`;
}

const TIME_WINDOWS = buildEnduranceTimeWindows();
const SOAK_WINDOWS = TIME_WINDOWS.filter((w) => w.phase === 'soak');

/**
 * Визначає поточне часове вікно та фазу й записує їх у exec.vu.tags,
 * завдяки чому всі HTTP-запити з utils/api-client.js отримують тег time_window.
 * @returns {object} Поточне часове вікно
 */
function applyCurrentTimeWindowTags() {
  const elapsedMs = Date.now() - exec.scenario.startTime;

  let current = TIME_WINDOWS[TIME_WINDOWS.length - 1];
  for (const win of TIME_WINDOWS) {
    if (elapsedMs >= win.startMs && elapsedMs < win.endMs) {
      current = win;
      break;
    }
  }

  exec.vu.tags.time_window = current.id;
  exec.vu.tags.phase = current.phase;
  return current;
}

/**
 * Будує пороги продуктивності глобально та окремо по кожному часовому вікну,
 * щоб k6 фіксував тренди latency, tail latency (p99), error rate та health probe
 * у кожному 5-хвилинному сегменті 30-хвилинної витримки.
 */
function buildEnduranceThresholds() {
  const thresholds = {
    ...DEFAULT_THRESHOLDS,
    ...LOAD_THRESHOLDS,

    // Глобальні пороги для тривалого 40-хвилинного навантаження 200 VUs
    'http_req_duration': [`p(95)<${SOAK_MAX_P95_MS}`, `p(99)<${SOAK_MAX_P99_MS}`],
    'http_req_duration{type:read}': [`p(95)<${Math.round(SOAK_MAX_P95_MS * 0.65)}`, `p(99)<${Math.round(SOAK_MAX_P99_MS * 0.65)}`],
    'http_req_duration{type:write}': [`p(95)<${Math.round(SOAK_MAX_P95_MS * 1.25)}`, `p(99)<${Math.round(SOAK_MAX_P99_MS * 1.25)}`],
    'http_req_failed': [`rate<${SOAK_MAX_ERROR_RATE}`],
    'http_req_failed{type:read}': [`rate<${SOAK_MAX_ERROR_RATE}`],
    'http_req_failed{type:write}': [`rate<${SOAK_MAX_ERROR_RATE}`],
    'api_errors': [`rate<${SOAK_MAX_ERROR_RATE}`],

    // Стабільність ітерацій, очищення даних та часу відповіді health-ендпоінта
    'endurance_iteration_success': ['rate>0.95'],
    'endurance_health_probe_ms': [`p(95)<${Math.round(SOAK_MAX_P95_MS * 0.5)}`],
    'endurance_uncleaned_plans': ['count==0'],
    'checks': ['rate>0.95'],
  };

  // Реєструємо під-метрики для кожного часового вікна (w0_rampup, w1_soak..w6_soak, w7_rampdown)
  for (const win of TIME_WINDOWS) {
    thresholds[`http_req_duration{time_window:${win.id}}`] = [
      `p(95)<${SOAK_MAX_P95_MS}`,
      `p(99)<${SOAK_MAX_P99_MS}`,
    ];
    thresholds[`http_req_failed{time_window:${win.id}}`] = [`rate<${SOAK_MAX_ERROR_RATE}`];
    thresholds[`endurance_iteration_success{time_window:${win.id}}`] = ['rate>0.95'];
    thresholds[`endurance_health_probe_ms{time_window:${win.id}}`] = [
      `p(95)<${Math.round(SOAK_MAX_P95_MS * 0.75)}`,
    ];
  }

  return thresholds;
}

// ============================================================================
// КАСТОМНІ МЕТРИКИ ДЛЯ SOAK-МОНІТОРИНГУ (DRIFT, LEAKS & ERROR STABILITY)
// ============================================================================

const enduranceIterationSuccess = new Rate('endurance_iteration_success');
const enduranceIterationDurationMs = new Trend('endurance_iteration_duration_ms', true);
const enduranceHealthProbeMs = new Trend('endurance_health_probe_ms', true);
const enduranceVersionConflictRetries = new Counter('endurance_version_conflict_retries');
const enduranceUncleanedPlans = new Counter('endurance_uncleaned_plans');
const endurancePlanOps = new Counter('endurance_plan_operations');
const enduranceLocationOps = new Counter('endurance_location_operations');

// ============================================================================
// НАЛАШТУВАННЯ K6 (options.stages: 5m -> 200 VUs, 30m @ 200 VUs, 5m -> 0 VUs)
// ============================================================================

export const options = {
  stages: [
    { duration: RAMPUP_DURATION, target: ENDURANCE_VUS },    // 5m: плавний вихід на 200 VUs
    { duration: SOAK_HOLD_DURATION, target: ENDURANCE_VUS }, // 30m: тривале утримання 200 VUs
    { duration: RAMPDOWN_DURATION, target: 0 },              // 5m: плавне зниження до 0 VUs
  ],

  ...MONITORING_OPTIONS,
  thresholds: buildEnduranceThresholds(),
  noConnectionReuse: false,
  userAgent: 'K6-EnduranceTest/1.0',
};

// ============================================================================
// OPTIMISTIC LOCKING HELPERS ДЛЯ PLANS & LOCATIONS
// ============================================================================

/**
 * Оновлює travel plan з обов'язковим полем version (optimistic locking) та retry при 409 Conflict
 * @param {string} planId - UUID плану
 * @param {number} knownVersion - Поточна відома версія плану
 * @param {function} buildPayloadFn - Функція (version, snapshot) => updatePayload
 * @param {number} maxRetries - Максимальна кількість повторних спроб при 409 Conflict
 * @returns {{ updated: object|null, conflictExhausted: boolean }}
 */
function updatePlanWithVersionRetry(planId, knownVersion, buildPayloadFn, maxRetries = 2) {
  let versionToUse = knownVersion;
  let latestSnapshot = null;

  for (let attempt = 0; attempt <= maxRetries; attempt++) {
    if (!Number.isInteger(versionToUse) || attempt > 0) {
      latestSnapshot = getTravelPlan(planId);
      endurancePlanOps.add(1);
      if (!latestSnapshot) {
        return { updated: null, conflictExhausted: false };
      }
      versionToUse = latestSnapshot.version;
    }

    const payload = buildPayloadFn(versionToUse, latestSnapshot);
    const result = updateTravelPlan(planId, payload);
    endurancePlanOps.add(1);

    if (result && !result.conflict) {
      return { updated: result, conflictExhausted: false };
    }

    if (result && result.conflict) {
      enduranceVersionConflictRetries.add(1);
      const serverVersion = result.body?.current_version;
      versionToUse = Number.isInteger(serverVersion) ? serverVersion : null;
      sleep(0.05 * (attempt + 1));
      continue;
    }

    return { updated: null, conflictExhausted: false };
  }

  return { updated: null, conflictExhausted: true };
}

/**
 * Оновлює локацію з обов'язковим полем version (optimistic locking) та перечитуванням
 * актуальної версії з батьківського плану у випадку конкурентного конфлікту 409.
 * @param {string} planId - UUID батьківського плану
 * @param {object} locationSnapshot - Поточний стан локації (id та version)
 * @param {function} buildPayloadFn - Функція (freshLocation) => updatePayload
 * @param {number} maxRetries - Кількість повторних спроб при конфлікті версій
 * @returns {{ updated: object|null, conflictExhausted: boolean }}
 */
function updateLocationWithVersionRetry(planId, locationSnapshot, buildPayloadFn, maxRetries = 2) {
  let currentLoc = locationSnapshot;

  for (let attempt = 0; attempt <= maxRetries; attempt++) {
    if (!currentLoc || !Number.isInteger(currentLoc.version) || attempt > 0) {
      const refreshedPlan = getTravelPlan(planId);
      endurancePlanOps.add(1);
      if (!refreshedPlan || !Array.isArray(refreshedPlan.locations)) {
        return { updated: null, conflictExhausted: false };
      }
      const found = refreshedPlan.locations.find((loc) => loc.id === locationSnapshot.id);
      if (!found) {
        return { updated: null, conflictExhausted: false };
      }
      currentLoc = found;
    }

    const payload = {
      ...buildPayloadFn(currentLoc),
      version: currentLoc.version,
    };

    const updatedLoc = updateLocation(currentLoc.id, payload);
    enduranceLocationOps.add(1);

    if (updatedLoc) {
      check(updatedLoc, {
        'location version incremented cleanly': (loc) => loc.version === currentLoc.version + 1,
      });
      return { updated: updatedLoc, conflictExhausted: false };
    }

    enduranceVersionConflictRetries.add(1);
    sleep(0.05 * (attempt + 1));
  }

  return { updated: null, conflictExhausted: true };
}

// ============================================================================
// SETUP: Перевірка готовності API та створення фіксованого базового набору даних
// ============================================================================

export function setup() {
  exec.vu.tags.time_window = 'setup';
  exec.vu.tags.phase = 'setup';

  console.log('='.repeat(88));
  console.log('Starting TravelAPI Endurance (Soak) Test');
  console.log(`Target Base URL : ${BASE_URL}`);
  console.log(
    `Load Profile    : Ramp-up 0 -> ${ENDURANCE_VUS} VUs (${RAMPUP_DURATION}) | ` +
      `Hold ${ENDURANCE_VUS} VUs (${SOAK_HOLD_DURATION}) | Ramp-down -> 0 VUs (${RAMPDOWN_DURATION})`
  );
  console.log(
    `Time Windows    : ${TIME_WINDOWS.map((w) => `${w.id}[${w.rangeLabel}]`).join(', ')}`
  );
  console.log('='.repeat(88));

  if (!checkHealth()) {
    throw new Error('API health check failed in setup(). Aborting endurance test.');
  }

  const seededPlans = [];

  for (let i = 0; i < SEED_PLANS_COUNT; i++) {
    const plan = createTravelPlan({
      ...generateTravelPlan(),
      title: `Endurance Seeded Plan #${i + 1}`,
      is_public: true,
    });

    if (plan) {
      const loc1 = addLocation(plan.id, generateLocation());
      const loc2 = addLocation(plan.id, generateLocationWithDates(20 + (i % 15)));

      seededPlans.push({
        id: plan.id,
        version: plan.version,
        locationIds: [loc1?.id, loc2?.id].filter(Boolean),
      });
    }
  }

  console.log(`Seeded ${seededPlans.length} steady-state travel plans with locations.`);
  return { seededPlans };
}

// ============================================================================
// ОСНОВНИЙ СЦЕНАРІЙ ВІРТУАЛЬНОГО КОРИСТУВАЧА
// ============================================================================

export default function (data) {
  const currentWindow = applyCurrentTimeWindowTags();
  const iterationStart = Date.now();
  const seededPlans = data?.seededPlans || [];

  let ok = true;

  // Періодичний легкий health-зонд (SELECT 1 + JVM uptime) для виявлення виснаження пулу з'єднань або GC-пауз
  if (Math.random() < 0.15) {
    const probeStart = Date.now();
    const healthy = checkHealth();
    enduranceHealthProbeMs.add(Date.now() - probeStart, {
      time_window: currentWindow.id,
      phase: currentWindow.phase,
    });
    if (!healthy) {
      ok = false;
    }
  }

  // Збалансований профіль роботи, що не роздуває БД нескінченно (щоб ізолювати саме витоки пам'яті/ресурсів):
  // - 45%: Повний життєвий цикл плану та локацій з optimistic locking і гарантованим cleanup наприкінці
  // - 40%: Читання списку планів з пагінацією/деталями маршрутів та локаціями
  // - 15%: Конкурентне редагування спільних планів та локацій (перевірка тривалої роботи optimistic locking)
  const roll = Math.random();
  let flowOk = true;

  if (roll < 0.45) {
    flowOk = executeBalancedLifecycleWithCleanupFlow();
  } else if (roll < 0.85) {
    flowOk = executeSteadyReadFlow(seededPlans);
  } else {
    flowOk = executeSharedPlanAndLocationSoakFlow(seededPlans);
  }

  ok = ok && flowOk;

  enduranceIterationDurationMs.add(Date.now() - iterationStart, {
    time_window: currentWindow.id,
    phase: currentWindow.phase,
  });
  enduranceIterationSuccess.add(ok ? 1 : 0, {
    time_window: currentWindow.id,
    phase: currentWindow.phase,
  });

  thinkTime(0.4, 1.2);
}

// ============================================================================
// ПОТІК 1: ПОВНИЙ ЖИТТЄВИЙ ЦИКЛ З OPTIMISTIC LOCKING ТА ГАРАНТОВАНИМ CLEANUP (45%)
// ============================================================================

function executeBalancedLifecycleWithCleanupFlow() {
  let ok = true;

  group('Endurance Flow 1: Balanced Plan & Location CRUD Lifecycle', function () {
    // 1. Створення нового плану (version = 1)
    const createdPlan = createTravelPlan(generateTravelPlan());
    endurancePlanOps.add(1);

    if (!createdPlan) {
      ok = false;
      return;
    }

    const planId = createdPlan.id;
    let planVersion = createdPlan.version;
    let planCleaned = false;

    try {
      thinkTime(0.2, 0.5);

      // 2. Додавання двох локацій (перевірка auto-ordering: visit_order 1, 2 та початкової version = 1)
      const loc1 = addLocation(planId, generateLocation());
      enduranceLocationOps.add(1);
      const loc2 = addLocation(planId, generateLocationWithDates(30));
      enduranceLocationOps.add(1);

      if (!loc1 || !loc2) {
        ok = false;
        return;
      }

      check({ loc1, loc2 }, {
        'endurance locations sequential visit_order 1 and 2': ({ loc1: a, loc2: b }) =>
          a.visit_order === 1 && b.visit_order === 2,
        'endurance locations start at version 1': ({ loc1: a, loc2: b }) =>
          a.version === 1 && b.version === 1,
      });

      thinkTime(0.2, 0.5);

      // 3. Оновлення першої локації з обов'язковою передачею version (optimistic locking)
      const locUpdate = updateLocationWithVersionRetry(planId, loc1, (curr) => ({
        name: `${curr.name} [Soak-Updated]`,
        address: curr.address,
        latitude: curr.latitude,
        longitude: curr.longitude,
        budget: parseFloat(((curr.budget || 60) + 20).toFixed(2)),
        notes: `Updated in ${exec.vu.tags.time_window}`,
      }));

      if (!locUpdate.updated) {
        ok = false;
      }

      // 4. Читання плану з локаціями та актуалізація версії плану
      const fetchedPlan = getTravelPlan(planId);
      endurancePlanOps.add(1);
      if (!fetchedPlan) {
        ok = false;
        return;
      }
      planVersion = fetchedPlan.version;

      thinkTime(0.2, 0.5);

      // 5. Оновлення travel plan з актуальною версією (optimistic locking)
      const planUpdate = updatePlanWithVersionRetry(planId, planVersion, (ver) =>
        generateTravelPlanUpdate(ver)
      );

      if (!planUpdate.updated) {
        ok = false;
      }

      // 6. Видалення другої локації перед каскадним видаленням плану
      if (!deleteLocation(loc2.id)) {
        ok = false;
      }
      enduranceLocationOps.add(1);
    } finally {
      // 7. Гарантоване видалення створеного плану, щоб підтримувати сталий обсяг записів у БД
      if (deleteTravelPlan(planId)) {
        endurancePlanOps.add(1);
        planCleaned = true;
        if (!verifyPlanDeleted(planId)) {
          ok = false;
        }
        endurancePlanOps.add(1);
      } else {
        enduranceUncleanedPlans.add(1);
        ok = false;
      }
    }

    if (!planCleaned) {
      ok = false;
    }
  });

  return ok;
}

// ============================================================================
// ПОТІК 2: СТАБІЛЬНЕ ЧИТАННЯ СПИСКУ ПЛАНІВ ТА ДЕТАЛЕЙ МАРШРУТІВ (40%)
// ============================================================================

function executeSteadyReadFlow(seededPlans) {
  let ok = true;

  group('Endurance Flow 2: Sustained Read Workload', function () {
    const plans = listTravelPlans();
    endurancePlanOps.add(1);

    if (!plans) {
      ok = false;
      return;
    }

    const candidateIds = seededPlans.length > 0
      ? seededPlans.map((p) => p.id)
      : plans.map((p) => p.id);

    if (candidateIds.length === 0) {
      return;
    }

    const reads = Math.min(2, candidateIds.length);
    for (let i = 0; i < reads; i++) {
      const targetId = candidateIds[Math.floor(Math.random() * candidateIds.length)];
      const details = getTravelPlan(targetId);
      endurancePlanOps.add(1);

      if (!details) {
        ok = false;
      } else {
        check(details, {
          'plan details contain locations list': (p) => Array.isArray(p.locations),
        });
      }
      thinkTime(0.2, 0.5);
    }
  });

  return ok;
}

// ============================================================================
// ПОТІК 3: ТРИВАЛА КОНКУРЕНТНА РОБОТА ЗІ СПІЛЬНИМИ ПЛАНАМИ ТА ЛОКАЦІЯМИ (15%)
// ============================================================================

function executeSharedPlanAndLocationSoakFlow(seededPlans) {
  if (seededPlans.length === 0) {
    return executeSteadyReadFlow(seededPlans);
  }

  let ok = true;

  group('Endurance Flow 3: Shared Plan & Location Optimistic Locking', function () {
    const shared = seededPlans[Math.floor(Math.random() * seededPlans.length)];
    const currentPlan = getTravelPlan(shared.id);
    endurancePlanOps.add(1);

    if (!currentPlan) {
      ok = false;
      return;
    }

    // 1. Конкурентне оновлення локації спільного плану з version handling
    if (Array.isArray(currentPlan.locations) && currentPlan.locations.length > 0) {
      const targetLoc = currentPlan.locations[0];
      const locRes = updateLocationWithVersionRetry(
        currentPlan.id,
        targetLoc,
        (fresh) => ({
          name: fresh.name.replace(/\s+\[v\d+\]$/, '') + ` [v${fresh.version + 1}]`,
          address: fresh.address,
          latitude: fresh.latitude,
          longitude: fresh.longitude,
          budget: parseFloat((((fresh.budget || 100) % 500) + 10).toFixed(2)),
          notes: `Soak shared update in ${exec.vu.tags.time_window}`,
        }),
        2
      );

      if (!locRes.updated && !locRes.conflictExhausted) {
        const alive = getTravelPlan(currentPlan.id);
        endurancePlanOps.add(1);
        if (!alive) {
          ok = false;
        }
      }
    }

    // 2. Конкурентне оновлення самого спільного плану з version handling
    const planRes = updatePlanWithVersionRetry(
      currentPlan.id,
      currentPlan.version,
      (ver, snapshot) => {
        const src = snapshot || currentPlan;
        return {
          title: src.title,
          description: `Sustained soak update (${exec.vu.tags.time_window}) at ${Date.now()}`,
          start_date: src.start_date,
          end_date: src.end_date,
          budget: src.budget || 2200.0,
          currency: src.currency || 'USD',
          is_public: true,
          version: ver,
        };
      },
      2
    );

    if (!planRes.updated && !planRes.conflictExhausted) {
      ok = false;
    }

    // 3. Додавання та негайне прибирання тимчасової локації (без накопичення сміття в спільному плані)
    const tempLoc = addLocation(currentPlan.id, generateLocation());
    enduranceLocationOps.add(1);

    if (!tempLoc) {
      ok = false;
      return;
    }

    if (!deleteLocation(tempLoc.id)) {
      ok = false;
    }
    enduranceLocationOps.add(1);
  });

  return ok;
}

// ============================================================================
// TEARDOWN: Перевірка стану API після 40-хвилинного тесту та очищення даних
// ============================================================================

export function teardown(data) {
  exec.vu.tags.time_window = 'teardown';
  exec.vu.tags.phase = 'teardown';

  console.log('='.repeat(88));
  console.log('Teardown: checking post-soak API health and removing seeded plans...');

  const healthy = checkHealth();
  console.log(`Post-endurance health check: ${healthy ? 'HEALTHY' : 'UNHEALTHY'}`);

  const seededPlans = data?.seededPlans || [];
  let cleaned = 0;

  for (const plan of seededPlans) {
    if (deleteTravelPlan(plan.id)) {
      cleaned++;
    }
    sleep(0.05);
  }

  console.log(`Cleanup complete: ${cleaned}/${seededPlans.length} seeded plans removed.`);
  console.log('='.repeat(88));
}

// ============================================================================
// АНАЛІЗ ЧАСОВИХ ВІКОН: DEGRADATION, LATENCY DRIFT, MEMORY LEAKS & ERROR STABILITY
// ============================================================================

export function handleSummary(data) {
  const analysis = analyzeEnduranceWindows(data);
  return {
    stdout: formatEnduranceSummaryReport(data, analysis),
  };
}

/**
 * Аналізує метрики по всіх часових вікнах (особливо w1_soak..w6_soak), щоб оцінити:
 * 1. Latency Drift: зміна p(95) та avg між першою та останньою третиною 30-хвилинного soak
 * 2. Memory / Resource Leak Indicators: монотонний ріст p(95)/p(99)/healthProbeMs від вікна до вікна
 * 3. Error-Rate Stability: максимальне коливання та тренд http_req_failed між вікнами
 */
function analyzeEnduranceWindows(data) {
  const metrics = data?.metrics || {};
  const rows = [];

  for (const win of TIME_WINDOWS) {
    const dur = metrics[`http_req_duration{time_window:${win.id}}`]?.values || null;
    const fail = metrics[`http_req_failed{time_window:${win.id}}`]?.values || null;
    const iter = metrics[`endurance_iteration_success{time_window:${win.id}}`]?.values || null;
    const probe = metrics[`endurance_health_probe_ms{time_window:${win.id}}`]?.values || null;

    const failedReqs = fail?.passes || 0;
    const passedReqs = fail?.fails || 0;
    const totalReqs = failedReqs + passedReqs;

    rows.push({
      id: win.id,
      phase: win.phase,
      rangeLabel: win.rangeLabel,
      requests: totalReqs,
      avg: dur && Number.isFinite(dur.avg) ? dur.avg : null,
      p95: dur && Number.isFinite(dur['p(95)']) ? dur['p(95)'] : null,
      p99: dur && Number.isFinite(dur['p(99)']) ? dur['p(99)'] : null,
      failRate: fail && Number.isFinite(fail.rate) ? fail.rate : null,
      iterSuccessRate: iter && Number.isFinite(iter.rate) ? iter.rate : null,
      healthP95: probe && Number.isFinite(probe['p(95)']) ? probe['p(95)'] : null,
    });
  }

  const activeSoakRows = rows.filter((r) => r.phase === 'soak' && r.requests > 0 && r.p95 !== null);

  let driftRatioP95 = null;
  let driftDeltaMs = null;
  let tailGrowthRatioP99 = null;
  let healthDriftRatio = null;
  let monotonicIncreases = 0;
  let monotonicPairs = 0;
  let maxSoakFailRate = null;
  let minSoakFailRate = null;
  let errorRateDrift = null;

  if (activeSoakRows.length >= 2) {
    const segmentSize = Math.max(1, Math.floor(activeSoakRows.length / 3));
    const earlySlice = activeSoakRows.slice(0, segmentSize);
    const lateSlice = activeSoakRows.slice(-segmentSize);

    const earlyP95 = averageOf(earlySlice.map((r) => r.p95));
    const lateP95 = averageOf(lateSlice.map((r) => r.p95));
    const earlyP99 = averageOf(earlySlice.map((r) => r.p99));
    const lateP99 = averageOf(lateSlice.map((r) => r.p99));
    const earlyHealth = averageOf(earlySlice.map((r) => r.healthP95).filter((v) => v !== null));
    const lateHealth = averageOf(lateSlice.map((r) => r.healthP95).filter((v) => v !== null));

    if (earlyP95 && earlyP95 > 0 && lateP95 !== null) {
      driftRatioP95 = lateP95 / earlyP95;
      driftDeltaMs = lateP95 - earlyP95;
    }
    if (earlyP99 && earlyP99 > 0 && lateP99 !== null) {
      tailGrowthRatioP99 = lateP99 / earlyP99;
    }
    if (earlyHealth && earlyHealth > 0 && lateHealth !== null) {
      healthDriftRatio = lateHealth / earlyHealth;
    }

    for (let i = 1; i < activeSoakRows.length; i++) {
      monotonicPairs++;
      if (activeSoakRows[i].p95 > activeSoakRows[i - 1].p95 * 1.03) {
        monotonicIncreases++;
      }
    }

    const failRates = activeSoakRows
      .map((r) => r.failRate)
      .filter((v) => v !== null);

    if (failRates.length > 0) {
      maxSoakFailRate = Math.max(...failRates);
      minSoakFailRate = Math.min(...failRates);
      const earlyErr = averageOf(earlySlice.map((r) => r.failRate || 0));
      const lateErr = averageOf(lateSlice.map((r) => r.failRate || 0));
      errorRateDrift = lateErr - earlyErr;
    }
  }

  // Класифікація стану деградації, дрейфу затримок, витоків пам'яті та стабільності помилок
  let latencyDriftVerdict = 'INSUFFICIENT_SOAK_WINDOWS (run full duration to evaluate)';
  let memoryLeakVerdict = 'INSUFFICIENT_SOAK_WINDOWS (run full duration to evaluate)';
  let errorStabilityVerdict = 'INSUFFICIENT_SOAK_WINDOWS (run full duration to evaluate)';

  if (driftRatioP95 !== null) {
    const pctChange = ((driftRatioP95 - 1) * 100).toFixed(1);
    const sign = driftDeltaMs >= 0 ? '+' : '';

    if (driftRatioP95 >= LEAK_SUSPECT_RATIO) {
      latencyDriftVerdict = `SEVERE_DRIFT (${sign}${pctChange}% / ${sign}${driftDeltaMs.toFixed(1)}ms late vs early soak)`;
    } else if (driftRatioP95 >= DRIFT_WARNING_RATIO) {
      latencyDriftVerdict = `MODERATE_DRIFT (${sign}${pctChange}% / ${sign}${driftDeltaMs.toFixed(1)}ms late vs early soak)`;
    } else {
      latencyDriftVerdict = `STABLE (${sign}${pctChange}% / ${sign}${driftDeltaMs.toFixed(1)}ms late vs early soak)`;
    }

    const mostlyMonotonic =
      monotonicPairs >= 2 && monotonicIncreases / monotonicPairs >= 0.75;
    const heavyTailExpansion =
      tailGrowthRatioP99 !== null && tailGrowthRatioP99 >= LEAK_SUSPECT_RATIO;
    const healthProbeDegraded =
      healthDriftRatio !== null && healthDriftRatio >= LEAK_SUSPECT_RATIO;

    if (mostlyMonotonic && (driftRatioP95 >= LEAK_SUSPECT_RATIO || heavyTailExpansion)) {
      memoryLeakVerdict =
        `POTENTIAL_LEAK_DETECTED (monotonic p(95) climb in ${monotonicIncreases}/${monotonicPairs} transitions, ` +
        `p(95) ratio=${driftRatioP95.toFixed(2)}x, p(99) ratio=${tailGrowthRatioP99 ? tailGrowthRatioP99.toFixed(2) + 'x' : 'n/a'})`;
    } else if (heavyTailExpansion || healthProbeDegraded) {
      memoryLeakVerdict =
        `GC_OR_POOL_PRESSURE_WARNING (tail p(99) ratio=${tailGrowthRatioP99 ? tailGrowthRatioP99.toFixed(2) + 'x' : 'n/a'}, ` +
        `health probe ratio=${healthDriftRatio ? healthDriftRatio.toFixed(2) + 'x' : 'n/a'})`;
    } else {
      memoryLeakVerdict =
        `NO_LEAK_SYMPTOMS (non-monotonic latency [${monotonicIncreases}/${monotonicPairs} climbs], bounded tail latency & DB health probes)`;
    }
  }

  if (maxSoakFailRate !== null) {
    if (maxSoakFailRate >= SOAK_MAX_ERROR_RATE) {
      errorStabilityVerdict =
        `UNSTABLE_ERROR_SPIKE (max window err_rate=${formatPct(maxSoakFailRate)} >= ${formatPct(SOAK_MAX_ERROR_RATE)})`;
    } else if (errorRateDrift !== null && errorRateDrift > ERROR_DRIFT_PP_LIMIT) {
      errorStabilityVerdict =
        `CREEPING_ERRORS (late soak error rate grew by +${(errorRateDrift * 100).toFixed(2)} pp)`;
    } else {
      errorStabilityVerdict =
        `STABLE (window err_rate range ${formatPct(minSoakFailRate)}..${formatPct(maxSoakFailRate)})`;
    }
  }

  return {
    rows,
    latencyDriftVerdict,
    memoryLeakVerdict,
    errorStabilityVerdict,
  };
}

function averageOf(values) {
  const valid = values.filter((v) => Number.isFinite(v));
  if (valid.length === 0) return null;
  return valid.reduce((acc, v) => acc + v, 0) / valid.length;
}

function formatMs(val) {
  return val === null || val === undefined ? 'n/a' : `${val.toFixed(1)}ms`;
}

function formatPct(rate) {
  return rate === null || rate === undefined ? 'n/a' : `${(rate * 100).toFixed(2)}%`;
}

function padRight(str, width) {
  const s = String(str);
  return s.length >= width ? s : s + ' '.repeat(width - s.length);
}

function formatEnduranceSummaryReport(data, analysis) {
  const m = data?.metrics || {};
  const totalReqs = m.http_reqs?.values?.count || 0;
  const rps = m.http_reqs?.values?.rate || 0;
  const globalP95 = m.http_req_duration?.values?.['p(95)'] ?? null;
  const globalP99 = m.http_req_duration?.values?.['p(99)'] ?? null;
  const globalFailRate = m.http_req_failed?.values?.rate ?? null;
  const lockConflicts = m.optimistic_lock_conflicts?.values?.passes || 0;
  const lockRetries = m.endurance_version_conflict_retries?.values?.count || 0;
  const uncleanedPlans = m.endurance_uncleaned_plans?.values?.count || 0;

  const lines = [];
  lines.push('');
  lines.push('='.repeat(106));
  lines.push(
    'TRAVELAPI ENDURANCE (SOAK) TEST SUMMARY — TIME-WINDOW DRIFT, MEMORY LEAK & STABILITY REPORT'
  );
  lines.push('='.repeat(106));
  lines.push(
    `Total HTTP Requests : ${totalReqs} (${rps.toFixed(1)} req/s) | ` +
      `Global p(95): ${formatMs(globalP95)} | Global p(99): ${formatMs(globalP99)} | ` +
      `Global Failure Rate: ${formatPct(globalFailRate)}`
  );
  lines.push(
    `Optimistic Locking  : ${lockConflicts} HTTP 409 conflicts | ${lockRetries} version retry attempts | ` +
      `Uncleaned Ephemeral Plans: ${uncleanedPlans}`
  );
  lines.push('-'.repeat(106));
  lines.push(
    padRight('WINDOW', 15) +
      padRight('SPAN', 14) +
      padRight('PHASE', 10) +
      padRight('REQS', 10) +
      padRight('AVG', 11) +
      padRight('P(95)', 11) +
      padRight('P(99)', 11) +
      padRight('HEALTH P95', 13) +
      'ERR RATE'
  );
  lines.push('-'.repeat(106));

  for (const r of analysis.rows) {
    lines.push(
      padRight(r.id, 15) +
        padRight(r.rangeLabel, 14) +
        padRight(r.phase, 10) +
        padRight(r.requests, 10) +
        padRight(formatMs(r.avg), 11) +
        padRight(formatMs(r.p95), 11) +
        padRight(formatMs(r.p99), 11) +
        padRight(formatMs(r.healthP95), 13) +
        formatPct(r.failRate)
    );
  }

  lines.push('-'.repeat(106));
  lines.push(`Latency Drift Assessment   : ${analysis.latencyDriftVerdict}`);
  lines.push(`Memory / Pool Leak Check   : ${analysis.memoryLeakVerdict}`);
  lines.push(`Error-Rate Stability       : ${analysis.errorStabilityVerdict}`);
  lines.push('='.repeat(106));
  lines.push('');

  return lines.join('\n');
}
