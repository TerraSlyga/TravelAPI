/**
 * ============================================================================
 * SPIKE TEST (SUDDEN TRAFFIC SURGE & POST-SPIKE RECOVERY — PLANS & LOCATIONS)
 * ============================================================================
 *
 * МЕТА:
 * Перевірити стійкість Travel Planner API до раптового екстремального стрибка
 * трафіку (flash-crowd / viral spike) від базового рівня 100 VUs до 2000 VUs
 * та оцінити швидкість повернення системи до нормальної продуктивності після
 * спаду навантаження до 0 VUs.
 *
 * ПРОФІЛЬ НАВАНТАЖЕННЯ (options.stages):
 * 1. Baseline Warm-up & Hold (2m): швидкий вихід на 100 VUs та утримання 100 VUs
 * 2. Sudden Spike to 2000 VUs (2m): різкий стрибок 100 → 2000 VUs та утримання 2000 VUs
 * 3. Post-Spike Drop / Recovery (1m): спад 2000 → 0 VUs з розбиттям на підвікна
 *    відновлення для вимірювання часу повернення latency/error rate до норми.
 *
 * КЛЮЧОВІ МЕХАНІЗМИ:
 * 1. Phase Tagging (exec.vu.tags.phase & exec.vu.tags.recovery_window):
 *    усі HTTP-запити (через utils/api-client.js), checks та кастомні метрики
 *    автоматично тегуються фазами:
 *    - baseline      (утримання 100 VUs протягом 2m)
 *    - spike_surge   (миттєвий стрибок 100 → 2000 VUs)
 *    - spike_hold    (утримання 2000 VUs)
 *    - recovery      (спад 2000 → 0 VUs протягом 1m + 10-секундні вікна rec_w1..rec_w6)
 * 2. Відстеження Spike Response, Dropped Requests & Post-Spike Recovery Time:
 *    - spike response: p(95), p(99), avg latency та throughput під час spike_surge / spike_hold
 *    - dropped / failed requests: підрахунок відхилених з'єднань, тайм-аутів (status === 0),
 *      HTTP 5xx/429 помилок та http_req_failed по кожній фазі
 *    - post-spike recovery time: точний час стабілізації latency та error rate
 *      після завершення піку за 10-секундними вікнами фази recovery
 * 3. Optimistic Locking:
 *    оновлення планів (PUT /api/travel-plans/{id}) та локацій (PUT /api/locations/{id})
 *    обов'язково передають актуальний version і обробляють 409 Conflict із retry.
 *
 * ============================================================================
 */

import { check, group, sleep } from 'k6';
import exec from 'k6/execution';
import { Counter, Rate, Trend } from 'k6/metrics';
import {
  BASE_URL,
  MONITORING_OPTIONS,
  STRESS_THRESHOLDS,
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

const BASELINE_VUS = parseInt(__ENV.BASELINE_VUS || '100', 10);
const SPIKE_VUS = parseInt(__ENV.SPIKE_VUS || '2000', 10);

// Загалом: 2m на 100 VUs -> 2m пікового сплеску на 2000 VUs -> 1m спаду до 0 VUs
const BASELINE_RAMP_DURATION = __ENV.BASELINE_RAMP_DURATION || '10s';
const BASELINE_HOLD_DURATION = __ENV.BASELINE_HOLD_DURATION || '1m50s';
const SPIKE_SURGE_DURATION = __ENV.SPIKE_SURGE_DURATION || '10s';
const SPIKE_HOLD_DURATION = __ENV.SPIKE_HOLD_DURATION || '1m50s';
const RECOVERY_DROP_DURATION = __ENV.RECOVERY_DROP_DURATION || '1m';

// Критерії нормалізації сервісу після спаду пікового навантаження
const RECOVERY_TARGET_P95_MS = parseInt(__ENV.RECOVERY_TARGET_P95_MS || '600', 10);
const RECOVERY_TARGET_ERROR_RATE = parseFloat(__ENV.RECOVERY_TARGET_ERROR_RATE || '0.01');
const SPIKE_MAX_P95_MS = parseInt(__ENV.SPIKE_MAX_P95_MS || '3500', 10);
const SPIKE_MAX_ERROR_RATE = parseFloat(__ENV.SPIKE_MAX_ERROR_RATE || '0.15');

const SEED_PLANS_COUNT = parseInt(__ENV.SEED_PLANS_COUNT || '15', 10);
const RECOVERY_BUCKET_COUNT = 6;

// ============================================================================
// ПОБУДОВА ФАЗ ТА ВІКОН ВІДНОВЛЕННЯ ДЛЯ ТОЧНОГО ТЕГУВАННЯ МЕТРИК
// ============================================================================

/**
 * Конвертує k6-рядок тривалості ('10s', '1m50s', '2m') у мілісекунди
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
  return totalMs > 0 ? totalMs : 60000;
}

const BASELINE_TOTAL_MS =
  parseDurationToMs(BASELINE_RAMP_DURATION) + parseDurationToMs(BASELINE_HOLD_DURATION);
const SPIKE_SURGE_MS = parseDurationToMs(SPIKE_SURGE_DURATION);
const SPIKE_HOLD_MS = parseDurationToMs(SPIKE_HOLD_DURATION);
const RECOVERY_TOTAL_MS = parseDurationToMs(RECOVERY_DROP_DURATION);

const SPIKE_START_MS = BASELINE_TOTAL_MS;
const SPIKE_HOLD_START_MS = SPIKE_START_MS + SPIKE_SURGE_MS;
const RECOVERY_START_MS = SPIKE_HOLD_START_MS + SPIKE_HOLD_MS;
const TEST_END_MS = RECOVERY_START_MS + RECOVERY_TOTAL_MS;

const PHASE_WINDOWS = [
  {
    name: 'baseline',
    label: `Baseline (${BASELINE_VUS} VUs, 2m)`,
    targetVUs: BASELINE_VUS,
    startMs: 0,
    endMs: SPIKE_START_MS,
  },
  {
    name: 'spike_surge',
    label: `Spike Surge (${BASELINE_VUS} -> ${SPIKE_VUS} VUs)`,
    targetVUs: SPIKE_VUS,
    startMs: SPIKE_START_MS,
    endMs: SPIKE_HOLD_START_MS,
  },
  {
    name: 'spike_hold',
    label: `Spike Hold (${SPIKE_VUS} VUs)`,
    targetVUs: SPIKE_VUS,
    startMs: SPIKE_HOLD_START_MS,
    endMs: RECOVERY_START_MS,
  },
  {
    name: 'recovery',
    label: `Post-Spike Drop (${SPIKE_VUS} -> 0 VUs, 1m)`,
    targetVUs: 0,
    startMs: RECOVERY_START_MS,
    endMs: TEST_END_MS,
  },
];

// Підвікна фази recovery (по 10 секунд для 1m спаду) для обчислення часу відновлення
const RECOVERY_BUCKET_MS = Math.max(1000, Math.floor(RECOVERY_TOTAL_MS / RECOVERY_BUCKET_COUNT));
const RECOVERY_BUCKETS = Array.from({ length: RECOVERY_BUCKET_COUNT }, (_, idx) => {
  const offsetStartSec = Math.round((idx * RECOVERY_BUCKET_MS) / 1000);
  const offsetEndSec = Math.round(
    Math.min(RECOVERY_TOTAL_MS, (idx + 1) * RECOVERY_BUCKET_MS) / 1000
  );
  return {
    id: `rec_w${idx + 1}`,
    offsetStartSec,
    offsetEndSec,
    startMs: RECOVERY_START_MS + idx * RECOVERY_BUCKET_MS,
    endMs:
      idx === RECOVERY_BUCKET_COUNT - 1
        ? TEST_END_MS + 60000
        : RECOVERY_START_MS + (idx + 1) * RECOVERY_BUCKET_MS,
  };
});

/**
 * Визначає поточну фазу та вікно відновлення й записує їх у exec.vu.tags,
 * завдяки чому всі HTTP-запити з utils/api-client.js отримують тег phase.
 * @returns {{ phase: string, recoveryWindow: string, elapsedMs: number }}
 */
function applyCurrentPhaseTags() {
  const elapsedMs = Date.now() - exec.scenario.startTime;

  let currentPhase = 'recovery';
  for (const win of PHASE_WINDOWS) {
    if (elapsedMs >= win.startMs && elapsedMs < win.endMs) {
      currentPhase = win.name;
      break;
    }
  }

  let recoveryWindow = 'none';
  if (currentPhase === 'recovery') {
    recoveryWindow = RECOVERY_BUCKETS[RECOVERY_BUCKETS.length - 1].id;
    for (const bucket of RECOVERY_BUCKETS) {
      if (elapsedMs >= bucket.startMs && elapsedMs < bucket.endMs) {
        recoveryWindow = bucket.id;
        break;
      }
    }
  }

  exec.vu.tags.phase = currentPhase;
  exec.vu.tags.recovery_window = recoveryWindow;

  return { phase: currentPhase, recoveryWindow, elapsedMs };
}

/**
 * Формує пороги продуктивності окремо по фазах (baseline, spike_surge, spike_hold, recovery)
 * та по кожному вікну відновлення (recovery_window:rec_w1..rec_w6), щоб k6 агрегував
 * p(95), p(99), failure rate і dropped requests для підсумкового звіту.
 */
function buildSpikeThresholds() {
  const thresholds = {
    ...STRESS_THRESHOLDS,

    // Глобальні межі під час spike-тесту
    'http_req_duration': [`p(95)<${SPIKE_MAX_P95_MS}`],
    'http_req_failed': [`rate<${SPIKE_MAX_ERROR_RATE}`],

    // Фаза 1: Baseline (100 VUs) — очікується стабільна низька затримка і мінімум помилок
    'http_req_duration{phase:baseline}': [`p(95)<${RECOVERY_TARGET_P95_MS}`, 'p(99)<1200'],
    'http_req_failed{phase:baseline}': [`rate<${RECOVERY_TARGET_ERROR_RATE}`],
    'spike_dropped_or_failed_ops{phase:baseline}': ['count>=0'],
    'spike_iteration_success{phase:baseline}': ['rate>0.95'],

    // Фаза 2a: Spike Surge (різкий стрибок 100 -> 2000 VUs)
    'http_req_duration{phase:spike_surge}': [`p(95)<${SPIKE_MAX_P95_MS}`],
    'http_req_failed{phase:spike_surge}': [`rate<${SPIKE_MAX_ERROR_RATE}`],
    'spike_dropped_or_failed_ops{phase:spike_surge}': ['count>=0'],
    'spike_iteration_success{phase:spike_surge}': ['rate>0.75'],

    // Фаза 2b: Spike Hold (утримання 2000 VUs)
    'http_req_duration{phase:spike_hold}': [`p(95)<${SPIKE_MAX_P95_MS}`],
    'http_req_failed{phase:spike_hold}': [`rate<${SPIKE_MAX_ERROR_RATE}`],
    'spike_dropped_or_failed_ops{phase:spike_hold}': ['count>=0'],
    'spike_iteration_success{phase:spike_hold}': ['rate>0.75'],

    // Фаза 3: Post-Spike Recovery (2000 -> 0 VUs) — перевірка повернення до стабільності
    'http_req_duration{phase:recovery}': [`p(95)<${ Math.round(RECOVERY_TARGET_P95_MS * 1.5) }`],
    'http_req_failed{phase:recovery}': [`rate<${ Math.max(0.03, RECOVERY_TARGET_ERROR_RATE * 2) }`],
    'spike_dropped_or_failed_ops{phase:recovery}': ['count>=0'],
    'spike_iteration_success{phase:recovery}': ['rate>0.90'],

    // Відстеження часу відновлення
    'post_spike_recovery_probe_ms': [`p(95)<${RECOVERY_TARGET_P95_MS * 2}`],
  };

  // Реєструємо під-метрики для кожного 10-секундного вікна фази recovery
  for (const bucket of RECOVERY_BUCKETS) {
    thresholds[`http_req_duration{recovery_window:${bucket.id}}`] = [
      `p(95)<${SPIKE_MAX_P95_MS}`,
    ];
    thresholds[`http_req_failed{recovery_window:${bucket.id}}`] = [
      `rate<${SPIKE_MAX_ERROR_RATE}`,
    ];
  }

  return thresholds;
}

// ============================================================================
// КАСТОМНІ МЕТРИКИ ДЛЯ SPIKE RESPONSE, DROPPED REQUESTS & RECOVERY TIME
// ============================================================================

const spikeIterationSuccess = new Rate('spike_iteration_success');
const spikeIterationDurationMs = new Trend('spike_iteration_duration_ms', true);
const spikeDroppedOrFailedOps = new Counter('spike_dropped_or_failed_ops');
const postSpikeRecoveryProbeMs = new Trend('post_spike_recovery_probe_ms', true);
const optimisticLockRetries = new Counter('spike_version_conflict_retries');
const planOperations = new Counter('spike_plan_operations');
const locationOperations = new Counter('spike_location_operations');

// ============================================================================
// НАЛАШТУВАННЯ K6 (options.stages)
// ============================================================================

export const options = {
  // Профіль: 2 хвилини на 100 VUs -> різкий стрибок до 2000 VUs на 2 хвилини -> спад до 0 VUs за 1 хвилину
  stages: [
    { duration: BASELINE_RAMP_DURATION, target: BASELINE_VUS }, // Швидкий вихід на базові 100 VUs (10s)
    { duration: BASELINE_HOLD_DURATION, target: BASELINE_VUS }, // Утримання 100 VUs (разом 2m)
    { duration: SPIKE_SURGE_DURATION, target: SPIKE_VUS },      // Раптовий стрибок 100 -> 2000 VUs (10s)
    { duration: SPIKE_HOLD_DURATION, target: SPIKE_VUS },       // Утримання пікового сплеску 2000 VUs (разом 2m)
    { duration: RECOVERY_DROP_DURATION, target: 0 },            // Спад навантаження до 0 VUs за 1m (recovery)
  ],

  ...MONITORING_OPTIONS,
  thresholds: buildSpikeThresholds(),
  noConnectionReuse: false,
  userAgent: 'K6-SpikeTest/1.0',
};

// ============================================================================
// OPTIMISTIC LOCKING HELPERS ДЛЯ PLANS & LOCATIONS
// ============================================================================

/**
 * Фіксує відхилену або неуспішну операцію (dropped connection / timeout / 5xx) з тегом поточної фази
 * @param {string} endpointKind - Тип операції ('plan' | 'location' | 'health')
 */
function recordDroppedOperation(endpointKind) {
  spikeDroppedOrFailedOps.add(1, {
    phase: exec.vu.tags.phase || 'unknown',
    recovery_window: exec.vu.tags.recovery_window || 'none',
    resource: endpointKind,
  });
}

/**
 * Оновлює travel plan з обов'язковим полем version (optimistic locking) та retry при 409 Conflict
 * @param {string} planId - ID плану
 * @param {number} knownVersion - Поточна відома версія плану
 * @param {function} buildPayloadFn - Функція (version, planSnapshot) => updatePayload
 * @param {number} maxRetries - Кількість повторних спроб при 409 Conflict
 * @returns {{ updated: object|null, conflictExhausted: boolean }}
 */
function updatePlanWithOptimisticLock(planId, knownVersion, buildPayloadFn, maxRetries = 2) {
  let versionToUse = knownVersion;
  let latestSnapshot = null;

  for (let attempt = 0; attempt <= maxRetries; attempt++) {
    if (!Number.isInteger(versionToUse) || attempt > 0) {
      latestSnapshot = getTravelPlan(planId);
      planOperations.add(1);
      if (!latestSnapshot) {
        recordDroppedOperation('plan_read');
        return { updated: null, conflictExhausted: false };
      }
      versionToUse = latestSnapshot.version;
    }

    const payload = buildPayloadFn(versionToUse, latestSnapshot);
    const responseObj = updateTravelPlan(planId, payload);
    planOperations.add(1);

    if (responseObj && !responseObj.conflict) {
      return { updated: responseObj, conflictExhausted: false };
    }

    if (responseObj && responseObj.conflict) {
      optimisticLockRetries.add(1);
      const serverVersion = responseObj.body?.current_version;
      versionToUse = Number.isInteger(serverVersion) ? serverVersion : null;
      sleep(0.04 * (attempt + 1));
      continue;
    }

    // Якщо null — запит відхилено (timeout, connection reset, 5xx тощо)
    recordDroppedOperation('plan_update');
    return { updated: null, conflictExhausted: false };
  }

  return { updated: null, conflictExhausted: true };
}

/**
 * Оновлює локацію з обов'язковим полем version (optimistic locking) та перечитуванням
 * актуальної версії локації з плану у разі конкурентного конфлікту 409.
 * @param {string} planId - ID батьківського плану
 * @param {object} locationSnapshot - Поточний стан локації (id, version, ...)
 * @param {function} buildPayloadFn - Функція (freshLocation) => updatePayload
 * @param {number} maxRetries - Кількість повторних спроб при 409 Conflict
 * @returns {{ updated: object|null, conflictExhausted: boolean }}
 */
function updateLocationWithOptimisticLock(planId, locationSnapshot, buildPayloadFn, maxRetries = 2) {
  let currentLoc = locationSnapshot;

  for (let attempt = 0; attempt <= maxRetries; attempt++) {
    if (!currentLoc || !Number.isInteger(currentLoc.version) || attempt > 0) {
      const refreshedPlan = getTravelPlan(planId);
      planOperations.add(1);
      if (!refreshedPlan) {
        recordDroppedOperation('plan_read');
        return { updated: null, conflictExhausted: false };
      }
      const found = Array.isArray(refreshedPlan.locations)
        ? refreshedPlan.locations.find((loc) => loc.id === locationSnapshot.id)
        : null;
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
    locationOperations.add(1);

    if (updatedLoc) {
      check(updatedLoc, {
        'location version incremented': (loc) => loc.version === currentLoc.version + 1,
      });
      return { updated: updatedLoc, conflictExhausted: false };
    }

    // updateLocation повертає null як на 409 Conflict, так і при транспортній/5xx помилці;
    // робимо повторну спробу з перечитуванням свіжої версії
    optimisticLockRetries.add(1);
    sleep(0.04 * (attempt + 1));
  }

  return { updated: null, conflictExhausted: true };
}

// ============================================================================
// SETUP: Перевірка готовності сервісу та підготовка пулу даних для spike-трафіку
// ============================================================================

export function setup() {
  exec.vu.tags.phase = 'setup';
  exec.vu.tags.recovery_window = 'none';

  console.log('='.repeat(84));
  console.log('Starting TravelAPI Spike Test');
  console.log(`Target Base URL : ${BASE_URL}`);
  console.log(
    `Spike Profile   : Hold ${BASELINE_VUS} VUs (2m) -> Spike to ${SPIKE_VUS} VUs (2m) -> Drop to 0 VUs (1m)`
  );
  console.log(
    `Phases          : baseline -> spike_surge -> spike_hold -> recovery (${RECOVERY_BUCKET_COUNT} recovery windows)`
  );
  console.log('='.repeat(84));

  if (!checkHealth()) {
    throw new Error('API health check failed during setup(). Aborting spike test.');
  }

  const seededPlans = [];

  for (let i = 0; i < SEED_PLANS_COUNT; i++) {
    const plan = createTravelPlan({
      ...generateTravelPlan(),
      title: `Spike Seeded Plan #${i + 1}`,
      is_public: true,
    });

    if (plan) {
      const loc1 = addLocation(plan.id, generateLocation());
      const loc2 = addLocation(plan.id, generateLocationWithDates(25 + (i % 14)));

      seededPlans.push({
        id: plan.id,
        version: plan.version,
        locationIds: [loc1?.id, loc2?.id].filter(Boolean),
      });
    }
  }

  console.log(`Seeded ${seededPlans.length} shared travel plans with locations for spike traffic.`);
  return { seededPlans };
}

// ============================================================================
// ОСНОВНИЙ СЦЕНАРІЙ ВІРТУАЛЬНОГО КОРИСТУВАЧА
// ============================================================================

export default function (data) {
  const phaseCtx = applyCurrentPhaseTags();
  const iterationStart = Date.now();
  const seededPlans = data?.seededPlans || [];

  let ok = true;

  // Під час фази recovery додатково вимірюємо чистий час відповіді контрольного читання
  if (phaseCtx.phase === 'recovery') {
    const probeStart = Date.now();
    const healthy = checkHealth();
    const probeElapsed = Date.now() - probeStart;
    postSpikeRecoveryProbeMs.add(probeElapsed, {
      phase: phaseCtx.phase,
      recovery_window: phaseCtx.recoveryWindow,
    });
    if (!healthy) {
      recordDroppedOperation('health');
      ok = false;
    }
  }

  // Реалістичний розподіл трафіку під час сплеску (flash crowd):
  // - 55%: Масовий перегляд списку планів та деталей маршрутів із локаціями (Read surge)
  // - 30%: Повний цикл створення/оновлення/видалення плану та локацій із optimistic locking
  // - 15%: Гаряча конкуренція на популярних спільних планах та локаціях (version contention)
  const roll = Math.random();
  let flowOk = true;

  if (roll < 0.55) {
    flowOk = executeSpikeReadBurstFlow(seededPlans);
  } else if (roll < 0.85) {
    flowOk = executeIsolatedCrudWithLockingFlow();
  } else {
    flowOk = executeHotspotOptimisticLockFlow(seededPlans);
  }

  ok = ok && flowOk;

  spikeIterationDurationMs.add(Date.now() - iterationStart, {
    phase: phaseCtx.phase,
    recovery_window: phaseCtx.recoveryWindow,
  });
  spikeIterationSuccess.add(ok ? 1 : 0, {
    phase: phaseCtx.phase,
    recovery_window: phaseCtx.recoveryWindow,
  });

  thinkTime(0.15, 0.5);
}

// ============================================================================
// ПОТІК 1: МАСОВИЙ ЧИТАЦЬКИЙ СПЛЕСК (55%)
// ============================================================================

function executeSpikeReadBurstFlow(seededPlans) {
  let ok = true;

  group('Spike Flow 1: Flash-Crowd Read Burst', function () {
    const plans = listTravelPlans();
    planOperations.add(1);

    if (!plans) {
      recordDroppedOperation('plan_list');
      ok = false;
      return;
    }

    const candidateIds = seededPlans.length > 0
      ? seededPlans.map((p) => p.id)
      : plans.map((p) => p.id);

    if (candidateIds.length === 0) {
      return;
    }

    const targetId = candidateIds[Math.floor(Math.random() * candidateIds.length)];
    const details = getTravelPlan(targetId);
    planOperations.add(1);

    if (!details) {
      recordDroppedOperation('plan_get');
      ok = false;
      return;
    }

    check(details, {
      'plan contains locations array during spike': (p) => Array.isArray(p.locations),
    });
  });

  return ok;
}

// ============================================================================
// ПОТІК 2: ПОВНИЙ ЖИТТЄВИЙ ЦИКЛ ПЛАНУ ТА ЛОКАЦІЙ З OPTIMISTIC LOCKING (30%)
// ============================================================================

function executeIsolatedCrudWithLockingFlow() {
  let ok = true;

  group('Spike Flow 2: Plan & Location CRUD with Optimistic Locking', function () {
    // 1. Створення плану (version = 1)
    const createdPlan = createTravelPlan(generateTravelPlan());
    planOperations.add(1);

    if (!createdPlan) {
      recordDroppedOperation('plan_create');
      ok = false;
      return;
    }

    const planId = createdPlan.id;
    let planVersion = createdPlan.version;

    // 2. Додавання двох локацій з перевіркою auto-ordering та version = 1
    const loc1 = addLocation(planId, generateLocation());
    locationOperations.add(1);
    const loc2 = addLocation(planId, generateLocationWithDates(28));
    locationOperations.add(1);

    if (!loc1 || !loc2) {
      recordDroppedOperation('location_create');
      ok = false;
      deleteTravelPlan(planId);
      planOperations.add(1);
      return;
    }

    check({ loc1, loc2 }, {
      'spike locations sequential visit_order 1 and 2': ({ loc1: a, loc2: b }) =>
        a.visit_order === 1 && b.visit_order === 2,
      'spike locations have initial version 1': ({ loc1: a, loc2: b }) =>
        a.version === 1 && b.version === 1,
    });

    // 3. Оновлення локації з обов'язковою передачею version (optimistic locking)
    const locUpdate = updateLocationWithOptimisticLock(planId, loc1, (curr) => ({
      name: `${curr.name} (Spike Edit)`,
      address: curr.address,
      latitude: curr.latitude,
      longitude: curr.longitude,
      budget: parseFloat(((curr.budget || 40) + 15).toFixed(2)),
      notes: `Updated during ${exec.vu.tags.phase} phase`,
    }));

    if (!locUpdate.updated) {
      if (!locUpdate.conflictExhausted) {
        recordDroppedOperation('location_update');
      }
      ok = false;
    }

    // 4. Актуалізація версії плану та оновлення плану з optimistic locking
    const freshPlan = getTravelPlan(planId);
    planOperations.add(1);
    if (freshPlan) {
      planVersion = freshPlan.version;
    } else {
      recordDroppedOperation('plan_get');
      ok = false;
    }

    const planUpdate = updatePlanWithOptimisticLock(planId, planVersion, (ver) =>
      generateTravelPlanUpdate(ver)
    );

    if (!planUpdate.updated) {
      ok = false;
    }

    // 5. Видалення другої локації та каскадне видалення плану з перевіркою 404
    if (!deleteLocation(loc2.id)) {
      recordDroppedOperation('location_delete');
      ok = false;
    }
    locationOperations.add(1);

    if (!deleteTravelPlan(planId)) {
      recordDroppedOperation('plan_delete');
      ok = false;
    } else {
      planOperations.add(1);
      if (!verifyPlanDeleted(planId)) {
        ok = false;
      }
      planOperations.add(1);
    }
  });

  return ok;
}

// ============================================================================
// ПОТІК 3: ГАРЯЧА КОНКУРЕНЦІЯ НА СПІЛЬНИХ ПЛАНАХ І ЛОКАЦІЯХ (15%)
// ============================================================================

function executeHotspotOptimisticLockFlow(seededPlans) {
  if (seededPlans.length === 0) {
    return executeSpikeReadBurstFlow(seededPlans);
  }

  let ok = true;

  group('Spike Flow 3: Hotspot Plan & Location Optimistic Lock Contention', function () {
    const hotspot = seededPlans[Math.floor(Math.random() * seededPlans.length)];
    const currentPlan = getTravelPlan(hotspot.id);
    planOperations.add(1);

    if (!currentPlan) {
      recordDroppedOperation('plan_get');
      ok = false;
      return;
    }

    // 1. Конкурентне редагування локації спільного плану з обробкою версії
    if (Array.isArray(currentPlan.locations) && currentPlan.locations.length > 0) {
      const targetLoc = currentPlan.locations[0];
      const locRes = updateLocationWithOptimisticLock(
        currentPlan.id,
        targetLoc,
        (fresh) => ({
          name: fresh.name.replace(/\s+\[v\d+\]$/, '') + ` [v${fresh.version + 1}]`,
          address: fresh.address,
          latitude: fresh.latitude,
          longitude: fresh.longitude,
          budget: parseFloat(((fresh.budget || 80) + 1).toFixed(2)),
          notes: `Spike hotspot edit (${exec.vu.tags.phase})`,
        }),
        2
      );

      // Якщо оновлення не вдалося не через 409-конкуренцію, перевіряємо доступність API
      if (!locRes.updated && !locRes.conflictExhausted) {
        const alive = getTravelPlan(currentPlan.id);
        planOperations.add(1);
        if (!alive) {
          recordDroppedOperation('plan_get');
          ok = false;
        }
      }
    }

    // 2. Конкурентне редагування самого спільного плану з optimistic locking
    const planRes = updatePlanWithOptimisticLock(
      currentPlan.id,
      currentPlan.version,
      (ver, snapshot) => {
        const base = snapshot || currentPlan;
        return {
          title: base.title,
          description: `Hotspot spike edit (${exec.vu.tags.phase}) at ${Date.now()}`,
          start_date: base.start_date,
          end_date: base.end_date,
          budget: base.budget || 1800.0,
          currency: base.currency || 'USD',
          is_public: true,
          version: ver,
        };
      },
      2
    );

    if (!planRes.updated && !planRes.conflictExhausted) {
      ok = false;
    }
  });

  return ok;
}

// ============================================================================
// TEARDOWN: Фінальна перевірка відновлення та очищення спільних планів
// ============================================================================

export function teardown(data) {
  exec.vu.tags.phase = 'teardown';
  exec.vu.tags.recovery_window = 'none';

  console.log('='.repeat(84));
  console.log('Teardown: verifying post-spike API health and removing seeded plans...');

  const healthy = checkHealth();
  console.log(`Final post-spike health check: ${healthy ? 'HEALTHY' : 'UNHEALTHY'}`);

  const seededPlans = data?.seededPlans || [];
  let cleaned = 0;

  for (const plan of seededPlans) {
    if (deleteTravelPlan(plan.id)) {
      cleaned++;
    }
    sleep(0.05);
  }

  console.log(`Cleanup complete: ${cleaned}/${seededPlans.length} seeded plans deleted.`);
  console.log('='.repeat(84));
}

// ============================================================================
// ПІДСУМКОВИЙ ЗВІТ ПО ФАЗАХ (SPIKE RESPONSE, DROPPED REQUESTS, RECOVERY TIME)
// ============================================================================

export function handleSummary(data) {
  const analysis = analyzeSpikePhasesAndRecovery(data);
  return {
    stdout: formatSpikeSummaryReport(data, analysis),
  };
}

/**
 * Обчислює метрики по кожній фазі (baseline, spike_surge, spike_hold, recovery),
 * кількість відхилених/втрачених запитів (dropped iterations + HTTP failures + dropped ops)
 * та час відновлення після завершення піку 2000 VUs.
 */
function analyzeSpikePhasesAndRecovery(data) {
  const metrics = data?.metrics || {};
  const phaseRows = [];

  for (const phase of PHASE_WINDOWS) {
    const dur = metrics[`http_req_duration{phase:${phase.name}}`]?.values || null;
    const fail = metrics[`http_req_failed{phase:${phase.name}}`]?.values || null;
    const droppedOps =
      metrics[`spike_dropped_or_failed_ops{phase:${phase.name}}`]?.values?.count || 0;
    const iterSucc = metrics[`spike_iteration_success{phase:${phase.name}}`]?.values || null;

    const failedReqs = fail?.passes || 0;
    const succeededReqs = fail?.fails || 0;
    const totalReqs = failedReqs + succeededReqs;

    phaseRows.push({
      phase: phase.name,
      targetVUs: phase.targetVUs,
      totalReqs,
      failedReqs,
      droppedOps,
      failRate: fail && Number.isFinite(fail.rate) ? fail.rate : null,
      avg: dur && Number.isFinite(dur.avg) ? dur.avg : null,
      p95: dur && Number.isFinite(dur['p(95)']) ? dur['p(95)'] : null,
      p99: dur && Number.isFinite(dur['p(99)']) ? dur['p(99)'] : null,
      iterSuccessRate: iterSucc && Number.isFinite(iterSucc.rate) ? iterSucc.rate : null,
    });
  }

  // Оцінка часу відновлення після піку (за 10-секундними вікнами фази recovery)
  const baselineRow = phaseRows.find((r) => r.phase === 'baseline');
  const dynamicRecoveryP95Limit =
    baselineRow && baselineRow.p95 !== null
      ? Math.max(RECOVERY_TARGET_P95_MS, baselineRow.p95 * 1.5)
      : RECOVERY_TARGET_P95_MS;

  const recoveryWindows = [];
  let stabilizedWindow = null;

  for (const bucket of RECOVERY_BUCKETS) {
    const dur = metrics[`http_req_duration{recovery_window:${bucket.id}}`]?.values || null;
    const fail = metrics[`http_req_failed{recovery_window:${bucket.id}}`]?.values || null;

    const reqs = fail ? (fail.passes || 0) + (fail.fails || 0) : 0;
    const p95 = dur && Number.isFinite(dur['p(95)']) ? dur['p(95)'] : null;
    const failRate = fail && Number.isFinite(fail.rate) ? fail.rate : null;

    const isHealthyWindow =
      reqs > 0 &&
      p95 !== null &&
      p95 <= dynamicRecoveryP95Limit &&
      (failRate === null || failRate <= RECOVERY_TARGET_ERROR_RATE);

    recoveryWindows.push({
      id: bucket.id,
      rangeLabel: `+${bucket.offsetStartSec}s..+${bucket.offsetEndSec}s`,
      offsetEndSec: bucket.offsetEndSec,
      reqs,
      p95,
      failRate,
      healthy: isHealthyWindow,
    });
  }

  // Знаходимо перше вікно після піку, з якого система стабільно залишається в нормі
  for (let i = 0; i < recoveryWindows.length; i++) {
    const win = recoveryWindows[i];
    if (!win.healthy) continue;

    const remainingActive = recoveryWindows.slice(i + 1).filter((w) => w.reqs > 0);
    const staysHealthy = remainingActive.every((w) => w.healthy);
    if (staysHealthy) {
      stabilizedWindow = win;
      break;
    }
  }

  return {
    phaseRows,
    recoveryWindows,
    dynamicRecoveryP95Limit,
    stabilizedWindow,
  };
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

function formatSpikeSummaryReport(data, analysis) {
  const m = data?.metrics || {};
  const totalReqs = m.http_reqs?.values?.count || 0;
  const rps = m.http_reqs?.values?.rate || 0;
  const totalFailedHttp = m.http_req_failed?.values?.passes || 0;
  const globalFailRate = m.http_req_failed?.values?.rate ?? null;
  const k6DroppedIterations = m.dropped_iterations?.values?.count || 0;
  const totalDroppedOps = m.spike_dropped_or_failed_ops?.values?.count || 0;
  const lockConflicts = m.optimistic_lock_conflicts?.values?.passes || 0;
  const lockRetries = m.spike_version_conflict_retries?.values?.count || 0;

  const baselineRow = analysis.phaseRows.find((r) => r.phase === 'baseline');
  const spikeHoldRow = analysis.phaseRows.find((r) => r.phase === 'spike_hold');
  const latencyMultiplier =
    baselineRow?.p95 && spikeHoldRow?.p95 && baselineRow.p95 > 0
      ? `${(spikeHoldRow.p95 / baselineRow.p95).toFixed(2)}x`
      : 'n/a';

  const lines = [];
  lines.push('');
  lines.push('='.repeat(102));
  lines.push('TRAVELAPI SPIKE TEST SUMMARY — SPIKE RESPONSE, DROPPED REQUESTS & POST-SPIKE RECOVERY');
  lines.push('='.repeat(102));
  lines.push(
    `Total HTTP Requests : ${totalReqs} (${rps.toFixed(1)} req/s) | ` +
      `Failed HTTP Requests: ${totalFailedHttp} (${formatPct(globalFailRate)})`
  );
  lines.push(
    `Dropped / Failed    : ${totalFailedHttp} failed HTTP reqs | ` +
      `${totalDroppedOps} dropped workflow ops | ${k6DroppedIterations} k6 dropped_iterations`
  );
  lines.push(
    `Optimistic Locking  : ${lockConflicts} HTTP 409 conflicts | ` +
      `${lockRetries} version retry attempts`
  );
  lines.push(`Spike Amplification : p(95) latency factor (spike_hold vs baseline) = ${latencyMultiplier}`);
  lines.push('-'.repeat(102));
  lines.push(
    padRight('PHASE', 15) +
      padRight('VUs', 8) +
      padRight('REQS', 10) +
      padRight('FAILED', 10) +
      padRight('DROP OPS', 10) +
      padRight('AVG', 11) +
      padRight('P(95)', 11) +
      padRight('P(99)', 11) +
      'ERR RATE'
  );
  lines.push('-'.repeat(102));

  for (const r of analysis.phaseRows) {
    lines.push(
      padRight(r.phase, 15) +
        padRight(r.targetVUs, 8) +
        padRight(r.totalReqs, 10) +
        padRight(r.failedReqs, 10) +
        padRight(r.droppedOps, 10) +
        padRight(formatMs(r.avg), 11) +
        padRight(formatMs(r.p95), 11) +
        padRight(formatMs(r.p99), 11) +
        formatPct(r.failRate)
    );
  }

  lines.push('-'.repeat(102));
  lines.push(
    `POST-SPIKE RECOVERY WINDOWS (target: p(95)<=${analysis.dynamicRecoveryP95Limit.toFixed(0)}ms & err_rate<=${formatPct(RECOVERY_TARGET_ERROR_RATE)}):`
  );

  for (const w of analysis.recoveryWindows) {
    const stateLabel = w.reqs === 0 ? 'NO_TRAFFIC' : w.healthy ? 'RECOVERED' : 'RECOVERING';
    lines.push(
      `  [${w.id} ${padRight(w.rangeLabel, 12)}] reqs=${padRight(w.reqs, 7)} ` +
        `p(95)=${padRight(formatMs(w.p95), 11)} err_rate=${padRight(formatPct(w.failRate), 9)} -> ${stateLabel}`
    );
  }

  lines.push('-'.repeat(102));
  if (analysis.stabilizedWindow) {
    lines.push(
      `Post-Spike Recovery Time : <= ${analysis.stabilizedWindow.offsetEndSec}s after spike end ` +
        `(stabilized in ${analysis.stabilizedWindow.id} [${analysis.stabilizedWindow.rangeLabel}], ` +
        `p(95)=${formatMs(analysis.stabilizedWindow.p95)}, err_rate=${formatPct(analysis.stabilizedWindow.failRate)})`
    );
  } else {
    lines.push(
      'Post-Spike Recovery Time : Did not fully stabilize within the 60s post-spike drop window'
    );
  }
  lines.push('='.repeat(102));
  lines.push('');

  return lines.join('\n');
}
