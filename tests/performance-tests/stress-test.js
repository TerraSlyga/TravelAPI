/**
 * ============================================================================
 * STEPPING STRESS TEST & BREAKING-POINT DETECTOR (TRAVEL PLANS & LOCATIONS)
 * ============================================================================
 *
 * МЕТА:
 * Визначити межу пропускної здатності та точку відмови (breaking point)
 * Travel Planner API шляхом ступінчастого нарощування навантаження
 * (100 → 200 → 400 → 600 → 800 → 1000 → 1200 VUs) із фінальною фазою
 * відновлення (recovery: 1200 → 100 → 0 VUs).
 *
 * КЛЮЧОВІ МЕХАНІЗМИ:
 * 1. Stepping Stages: кожен рівень навантаження має короткий ramp-up та
 *    плато утримання (hold), щоб зафіксувати стабільну поведінку або деградацію.
 * 2. Strict Thresholds з abortOnFail: true на http_req_failed та
 *    http_req_duration p(95) автоматично зупиняють k6 у точці зламу системи.
 * 3. Stage Tagging (exec.vu.tags.stage): усі HTTP-запити, checks та кастомні
 *    метрики тегуються поточною стадією для точного визначення:
 *    - початку деградації (degradation onset),
 *    - порогу відмови (failure threshold / breaking point),
 *    - здатності до відновлення (recovery).
 * 4. Optimistic Locking: усі оновлення планів (PUT /api/travel-plans/{id}) та
 *    локацій (PUT /api/locations/{id}) передають обов'язкове поле version та
 *    коректно обробляють 409 Conflict із перечитуванням актуальної версії.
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

const STEP_RAMP_DURATION = __ENV.STEP_RAMP_DURATION || '30s';
const STEP_HOLD_DURATION = __ENV.STEP_HOLD_DURATION || '1m';
const RECOVERY_HOLD_VUS = parseInt(__ENV.RECOVERY_HOLD_VUS || '50', 10);
const RECOVERY_HOLD_DURATION = __ENV.RECOVERY_HOLD_DURATION || '1m';
const RECOVERY_COOLDOWN_DURATION = __ENV.RECOVERY_COOLDOWN_DURATION || '30s';

// Суворі пороги breaking point (зупиняють тест автоматично через abortOnFail: true)
const ABORT_MAX_ERROR_RATE = parseFloat(__ENV.ABORT_MAX_ERROR_RATE || '0.05');
const ABORT_P95_MS = parseInt(__ENV.ABORT_P95_MS || '1500', 10);
const ABORT_EVAL_DELAY = __ENV.ABORT_EVAL_DELAY || '15s';

// Пороги для діагностики початку деградації (degradation onset) у звіті
const DEGRADATION_P95_MS = parseInt(__ENV.DEGRADATION_P95_MS || '600', 10);
const DEGRADATION_ERROR_RATE = parseFloat(__ENV.DEGRADATION_ERROR_RATE || '0.01');

const SEED_PLANS_COUNT = parseInt(__ENV.SEED_PLANS_COUNT || '12', 10);

// Ступені навантаження (VUs)
const STEP_VUS = (__ENV.STEP_VUS || '100,200,400,600,800,1000,1200')
  .split(',')
  .map((v) => parseInt(v.trim(), 10))
  .filter((v) => Number.isFinite(v) && v > 0);

// ============================================================================
// ДОПОМІЖНІ ФУНКЦІЇ ДЛЯ ПОБУДОВИ СТАДІЙ ТА ОБЧИСЛЕННЯ ПОТОЧНОГО ТЕГУ STAGE
// ============================================================================

/**
 * Парсить тривалість k6 (наприклад '30s', '1m', '1m30s') у мілісекунди
 * @param {string} durationStr - Рядок тривалості
 * @returns {number} Тривалість у мс
 */
function parseDurationToMs(durationStr) {
  const regex = /(\d+(?:\.\d+)?)(ms|s|m|h)/g;
  let totalMs = 0;
  let match;
  while ((match = regex.exec(durationStr)) !== null) {
    const value = parseFloat(match[1]);
    const unit = match[2];
    if (unit === 'ms') totalMs += value;
    else if (unit === 's') totalMs += value * 1000;
    else if (unit === 'm') totalMs += value * 60 * 1000;
    else if (unit === 'h') totalMs += value * 3600 * 1000;
  }
  return totalMs > 0 ? totalMs : 60000;
}

/**
 * Формує ступінчастий розклад навантаження та таблицю часових вікон для тегування
 */
function buildSteppingSchedule() {
  const k6Stages = [];
  const timeline = [];
  let cursorMs = 0;

  // Ступінчасті фази нарощування та утримання (100, 200, 400, 600, 800, 1000, 1200 VUs)
  for (const targetVUs of STEP_VUS) {
    const label = `step_${targetVUs}vus`;
    const rampMs = parseDurationToMs(STEP_RAMP_DURATION);
    const holdMs = parseDurationToMs(STEP_HOLD_DURATION);

    k6Stages.push({ duration: STEP_RAMP_DURATION, target: targetVUs });
    k6Stages.push({ duration: STEP_HOLD_DURATION, target: targetVUs });

    timeline.push({
      name: label,
      phase: 'step',
      targetVUs,
      startMs: cursorMs,
      endMs: cursorMs + rampMs + holdMs,
    });

    cursorMs += rampMs + holdMs;
  }

  // Фаза відновлення (Recovery): скидання пікового навантаження до контрольного рівня, потім до 0
  const recRampDownDuration = STEP_RAMP_DURATION;
  const recRampDownMs = parseDurationToMs(recRampDownDuration);
  const recHoldMs = parseDurationToMs(RECOVERY_HOLD_DURATION);
  const recCooldownMs = parseDurationToMs(RECOVERY_COOLDOWN_DURATION);

  if (RECOVERY_HOLD_VUS > 0) {
    k6Stages.push({ duration: recRampDownDuration, target: RECOVERY_HOLD_VUS });
    k6Stages.push({ duration: RECOVERY_HOLD_DURATION, target: RECOVERY_HOLD_VUS });
  }
  k6Stages.push({ duration: RECOVERY_COOLDOWN_DURATION, target: 0 });

  timeline.push({
    name: 'recovery_0vus',
    phase: 'recovery',
    targetVUs: 0,
    recoveryProbeVUs: RECOVERY_HOLD_VUS,
    startMs: cursorMs,
    endMs: cursorMs + (RECOVERY_HOLD_VUS > 0 ? recRampDownMs + recHoldMs : 0) + recCooldownMs,
  });

  return { k6Stages, timeline };
}

const { k6Stages: STRESS_STAGES, timeline: STAGE_TIMELINE } = buildSteppingSchedule();

/**
 * Визначає назву поточної стадії за часом виконання сценарію та встановлює VU-теги,
 * які автоматично додаються до всіх HTTP-запитів, checks та кастомних метрик.
 * @returns {object} Метадані поточної стадії
 */
function applyCurrentStageTags() {
  const elapsedMs = Date.now() - exec.scenario.startTime;

  let current = STAGE_TIMELINE[STAGE_TIMELINE.length - 1];
  for (const window of STAGE_TIMELINE) {
    if (elapsedMs >= window.startMs && elapsedMs < window.endMs) {
      current = window;
      break;
    }
  }

  exec.vu.tags.stage = current.name;
  exec.vu.tags.phase = current.phase;
  return current;
}

/**
 * Формує пороги k6:
 * - Глобальні суворі пороги з abortOnFail: true (автоматична зупинка в точці відмови)
 * - Під-метрики по кожній стадії (stage:step_* та stage:recovery_*) без abortOnFail,
 *   щоб k6 агрегував p(95), p(99) та failure rate окремо для кожного ступеня у звіті.
 */
function buildThresholds() {
  const thresholds = {
    ...STRESS_THRESHOLDS,

    // СУВОРІ ПОРОГИ BREAKING POINT (автоматично зупиняють k6 при перевищенні)
    'http_req_failed': [
      {
        threshold: `rate<${ABORT_MAX_ERROR_RATE}`,
        abortOnFail: true,
        delayAbortEval: ABORT_EVAL_DELAY,
      },
    ],
    'http_req_duration': [
      {
        threshold: `p(95)<${ABORT_P95_MS}`,
        abortOnFail: true,
        delayAbortEval: ABORT_EVAL_DELAY,
      },
      'p(99)<3000',
    ],

    // Додаткові суворі пороги для операцій читання/запису та помилок API
    'http_req_duration{type:read}': [
      {
        threshold: `p(95)<${Math.round(ABORT_P95_MS * 0.75)}`,
        abortOnFail: false,
      },
    ],
    'http_req_duration{type:write}': [
      {
        threshold: `p(95)<${Math.round(ABORT_P95_MS * 1.25)}`,
        abortOnFail: false,
      },
    ],
    'http_req_failed{type:read}': [`rate<${ABORT_MAX_ERROR_RATE}`],
    'http_req_failed{type:write}': [`rate<${ABORT_MAX_ERROR_RATE}`],
    'api_errors': [
      {
        threshold: `rate<${ABORT_MAX_ERROR_RATE}`,
        abortOnFail: true,
        delayAbortEval: ABORT_EVAL_DELAY,
      },
    ],

    // Метрики бізнес-логіки та optimistic locking
    'stress_iteration_success': ['rate>0.90'],
    'checks': ['rate>0.90'],
  };

  // Реєструємо під-метрики для кожної стадії, щоб k6 зберігав перцентилі та error rate по стадіях
  for (const stage of STAGE_TIMELINE) {
    const isRecovery = stage.phase === 'recovery';
    const targetLatency = isRecovery ? DEGRADATION_P95_MS : ABORT_P95_MS;
    const targetErrRate = isRecovery ? DEGRADATION_ERROR_RATE : ABORT_MAX_ERROR_RATE;

    thresholds[`http_req_duration{stage:${stage.name}}`] = [`p(95)<${targetLatency}`];
    thresholds[`http_req_failed{stage:${stage.name}}`] = [`rate<${targetErrRate}`];
    thresholds[`stress_iteration_success{stage:${stage.name}}`] = ['rate>0.90'];
  }

  return thresholds;
}

// ============================================================================
// КАСТОМНІ МЕТРИКИ
// ============================================================================

const stressIterationSuccess = new Rate('stress_iteration_success');
const stressIterationDurationMs = new Trend('stress_iteration_duration_ms', true);
const versionConflictRetries = new Counter('version_conflict_retries');
const planCrudOps = new Counter('stress_plan_operations');
const locationCrudOps = new Counter('stress_location_operations');

// ============================================================================
// НАЛАШТУВАННЯ K6 (STEPPING STAGES + ABORT-ON-FAIL THRESHOLDS)
// ============================================================================

export const options = {
  scenarios: {
    stepping_stress_profile: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: STRESS_STAGES,
      gracefulRampDown: '15s',
    },
  },

  thresholds: buildThresholds(),

  ...MONITORING_OPTIONS,
  noConnectionReuse: false,
  userAgent: 'K6-SteppingStressTest/1.0',
};

// ============================================================================
// OPTIMISTIC LOCKING HELPERS ДЛЯ PLANS & LOCATIONS
// ============================================================================

/**
 * Оновлює travel plan з підтримкою optimistic locking (version) та retry при 409 Conflict
 * @param {string} planId - UUID плану
 * @param {number} knownVersion - Поточна відома версія плану
 * @param {function} buildPayloadFn - Функція (version, latestPlan) => updatePayload
 * @param {number} maxRetries - Максимальна кількість повторних спроб при 409
 * @returns {object|null} Оновлений план або null
 */
function updatePlanWithVersionRetry(planId, knownVersion, buildPayloadFn, maxRetries = 2) {
  let versionToUse = knownVersion;
  let latestPlanSnapshot = null;

  for (let attempt = 0; attempt <= maxRetries; attempt++) {
    if (!versionToUse || attempt > 0) {
      latestPlanSnapshot = getTravelPlan(planId);
      planCrudOps.add(1);
      if (!latestPlanSnapshot) {
        return null;
      }
      versionToUse = latestPlanSnapshot.version;
    }

    const payload = buildPayloadFn(versionToUse, latestPlanSnapshot);
    const result = updateTravelPlan(planId, payload);
    planCrudOps.add(1);

    if (result && !result.conflict) {
      return result;
    }

    if (result && result.conflict) {
      versionConflictRetries.add(1);
      const serverVersion = result.body?.current_version;
      versionToUse = Number.isInteger(serverVersion) ? serverVersion : null;
      sleep(0.05 * (attempt + 1));
      continue;
    }

    return null;
  }

  return null;
}

/**
 * Оновлює локацію з обов'язковим полем version (optimistic locking) та перечитуванням
 * версії з батьківського плану у випадку конкурентного конфлікту (409 Conflict).
 * @param {string} planId - UUID батьківського плану
 * @param {object} locationSnapshot - Поточний об'єкт локації (містить id та version)
 * @param {function} buildPayloadFn - Функція (locSnapshot) => updatePayload з полем version
 * @param {number} maxRetries - Кількість повторних спроб при конфлікті версій
 * @returns {object|null} Оновлена локація або null
 */
function updateLocationWithVersionRetry(planId, locationSnapshot, buildPayloadFn, maxRetries = 2) {
  let currentLoc = locationSnapshot;

  for (let attempt = 0; attempt <= maxRetries; attempt++) {
    if (!currentLoc || !Number.isInteger(currentLoc.version) || attempt > 0) {
      const refreshedPlan = getTravelPlan(planId);
      planCrudOps.add(1);
      if (!refreshedPlan || !Array.isArray(refreshedPlan.locations)) {
        return null;
      }
      const found = refreshedPlan.locations.find((l) => l.id === locationSnapshot.id);
      if (!found) {
        return null;
      }
      currentLoc = found;
    }

    const payload = {
      ...buildPayloadFn(currentLoc),
      version: currentLoc.version,
    };

    const updated = updateLocation(currentLoc.id, payload);
    locationCrudOps.add(1);

    if (updated) {
      check(updated, {
        'location version incremented after update': (loc) => loc.version === currentLoc.version + 1,
      });
      return updated;
    }

    // updateLocation повертає null при 409 Conflict (або помилці); пробуємо оновити версію і повторити
    versionConflictRetries.add(1);
    sleep(0.05 * (attempt + 1));
  }

  return null;
}

// ============================================================================
// SETUP: Перевірка здоров'я API та створення пулу спільних планів і локацій
// ============================================================================

export function setup() {
  exec.vu.tags.stage = 'setup';
  exec.vu.tags.phase = 'setup';

  console.log('='.repeat(80));
  console.log('Starting TravelAPI Stepping Stress Test');
  console.log(`Target Base URL : ${BASE_URL}`);
  console.log(`Stepping VUs    : ${STEP_VUS.join(' -> ')} -> recovery (${RECOVERY_HOLD_VUS} -> 0)`);
  console.log(`Step Timing     : ${STEP_RAMP_DURATION} ramp + ${STEP_HOLD_DURATION} hold per step`);
  console.log(`Abort Thresholds: http_req_failed rate<${ABORT_MAX_ERROR_RATE}, http_req_duration p(95)<${ABORT_P95_MS}ms (abortOnFail=true)`);
  console.log('='.repeat(80));

  if (!checkHealth()) {
    throw new Error('API health check failed in setup(). Aborting stress test.');
  }

  const seededPlans = [];

  for (let i = 0; i < SEED_PLANS_COUNT; i++) {
    const created = createTravelPlan({
      ...generateTravelPlan(),
      title: `Stress Seeded Plan #${i + 1}`,
      is_public: true,
    });

    if (created) {
      const loc1 = addLocation(created.id, generateLocation());
      const loc2 = addLocation(created.id, generateLocationWithDates(30 + (i % 15)));

      seededPlans.push({
        id: created.id,
        version: created.version,
        locationIds: [loc1?.id, loc2?.id].filter(Boolean),
      });
    }
  }

  console.log(`Seeded ${seededPlans.length} shared travel plans with locations for concurrent contention.`);
  return { seededPlans };
}

// ============================================================================
// ОСНОВНИЙ СЦЕНАРІЙ ВІРТУАЛЬНОГО КОРИСТУВАЧА
// ============================================================================

export default function (data) {
  const stageInfo = applyCurrentStageTags();
  const iterationStart = Date.now();
  const seededPlans = data?.seededPlans || [];

  let ok = true;
  const roll = Math.random();

  // Розподіл навантаження під час стрес-тесту:
  // - 50%: Повний CRUD-життєвий цикл плану та локацій із optimistic locking
  // - 30%: Інтенсивне читання списку, деталей маршрутів та health-моніторинг
  // - 20%: Висококонкурентна робота зі спільними планами та локаціями (contention & version retries)
  if (roll < 0.50) {
    ok = executePlanAndLocationLifecycleFlow();
  } else if (roll < 0.80) {
    ok = executeHighThroughputReadFlow(seededPlans);
  } else {
    ok = executeSharedContentionOptimisticLockFlow(seededPlans);
  }

  stressIterationDurationMs.add(Date.now() - iterationStart, {
    stage: stageInfo.name,
    phase: stageInfo.phase,
  });
  stressIterationSuccess.add(ok ? 1 : 0, {
    stage: stageInfo.name,
    phase: stageInfo.phase,
  });

  // Короткий thinkTime, щоб підтримувати високий RPS на кожному ступені VUs
  thinkTime(0.15, 0.45);
}

// ============================================================================
// ПОТІК 1: ПОВНИЙ ЖИТТЄВИЙ ЦИКЛ ПЛАНУ ТА ЛОКАЦІЙ З OPTIMISTIC LOCKING (50%)
// ============================================================================

function executePlanAndLocationLifecycleFlow() {
  let ok = true;

  group('Stress Flow 1: Plan & Location CRUD with Optimistic Locking', function () {
    // 1. Створення плану подорожі (version = 1)
    const basePlanData = generateTravelPlan();
    const createdPlan = createTravelPlan(basePlanData);
    planCrudOps.add(1);

    if (!createdPlan) {
      ok = false;
      return;
    }

    const planId = createdPlan.id;
    let currentPlanVersion = createdPlan.version;

    // 2. Додавання двох локацій (перевірка auto-ordering: visit_order 1, 2 та початкової version = 1)
    const loc1 = addLocation(planId, generateLocation());
    locationCrudOps.add(1);

    const loc2 = addLocation(planId, generateLocationWithDates(35));
    locationCrudOps.add(1);

    if (!loc1 || !loc2) {
      ok = false;
      deleteTravelPlan(planId);
      planCrudOps.add(1);
      return;
    }

    check({ loc1, loc2 }, {
      'locations assigned sequential visit_order 1 and 2': ({ loc1: a, loc2: b }) =>
        a.visit_order === 1 && b.visit_order === 2,
      'locations initialized with version 1': ({ loc1: a, loc2: b }) =>
        a.version === 1 && b.version === 1,
    });

    // 3. Оновлення першої локації з передачею version (optimistic locking)
    const updatedLoc1 = updateLocationWithVersionRetry(planId, loc1, (current) => ({
      name: `${current.name} [Stress-Edited]`,
      address: current.address,
      latitude: current.latitude,
      longitude: current.longitude,
      budget: parseFloat(((current.budget || 50) + 20).toFixed(2)),
      notes: 'Updated with optimistic locking during stepping stress test',
    }));

    if (!updatedLoc1) {
      ok = false;
    }

    // 4. Читання актуального стану плану та локацій перед оновленням плану
    const planSnapshot = getTravelPlan(planId);
    planCrudOps.add(1);
    if (planSnapshot) {
      currentPlanVersion = planSnapshot.version;
    } else {
      ok = false;
    }

    // 5. Оновлення travel plan з актуальною версією (version -> version + 1)
    const updatedPlan = updatePlanWithVersionRetry(planId, currentPlanVersion, (version) =>
      generateTravelPlanUpdate(version)
    );

    if (!updatedPlan) {
      ok = false;
    }

    // 6. Видалення другої локації та каскадне видалення плану
    if (!deleteLocation(loc2.id)) {
      ok = false;
    }
    locationCrudOps.add(1);

    if (!deleteTravelPlan(planId)) {
      ok = false;
    } else {
      planCrudOps.add(1);
      if (!verifyPlanDeleted(planId)) {
        ok = false;
      }
      planCrudOps.add(1);
    }
  });

  return ok;
}

// ============================================================================
// ПОТІК 2: ІНТЕНСИВНЕ ЧИТАННЯ СПИСКУ, МАРШРУТІВ ТА HEALTH (30%)
// ============================================================================

function executeHighThroughputReadFlow(seededPlans) {
  let ok = true;

  group('Stress Flow 2: High-Throughput Read & Health Probe', function () {
    if (Math.random() < 0.25) {
      if (!checkHealth()) {
        ok = false;
      }
    }

    const plans = listTravelPlans();
    planCrudOps.add(1);

    if (!plans) {
      ok = false;
      return;
    }

    const poolIds = seededPlans.length > 0
      ? seededPlans.map((p) => p.id)
      : plans.map((p) => p.id);

    if (poolIds.length === 0) {
      return;
    }

    const reads = Math.min(2, poolIds.length);
    for (let i = 0; i < reads; i++) {
      const targetId = poolIds[Math.floor(Math.random() * poolIds.length)];
      const planDetails = getTravelPlan(targetId);
      planCrudOps.add(1);

      if (!planDetails) {
        ok = false;
      }
    }
  });

  return ok;
}

// ============================================================================
// ПОТІК 3: КОНКУРЕНТНЕ ОНОВЛЕННЯ СПІЛЬНИХ ПЛАНІВ І ЛОКАЦІЙ (20%)
// ============================================================================

function executeSharedContentionOptimisticLockFlow(seededPlans) {
  if (seededPlans.length === 0) {
    return executeHighThroughputReadFlow(seededPlans);
  }

  let ok = true;

  group('Stress Flow 3: Shared Plan & Location Optimistic Lock Contention', function () {
    const shared = seededPlans[Math.floor(Math.random() * seededPlans.length)];
    const currentPlan = getTravelPlan(shared.id);
    planCrudOps.add(1);

    if (!currentPlan) {
      ok = false;
      return;
    }

    // 1. Конкурентне оновлення існуючої локації спільного плану з обробкою версій (409 -> retry)
    if (Array.isArray(currentPlan.locations) && currentPlan.locations.length > 0) {
      const targetLoc = currentPlan.locations[0];
      const locResult = updateLocationWithVersionRetry(
        currentPlan.id,
        targetLoc,
        (freshLoc) => ({
          name: freshLoc.name.replace(/\s+\[v\d+\]$/, '') + ` [v${freshLoc.version + 1}]`,
          address: freshLoc.address,
          latitude: freshLoc.latitude,
          longitude: freshLoc.longitude,
          budget: parseFloat(((freshLoc.budget || 100) + 1).toFixed(2)),
          notes: `Contention update by VU ${exec.vu.idInTest} in ${exec.vu.tags.stage}`,
        }),
        2
      );

      // Під екстремальною конкуренцією 1200 VUs кілька паралельних редакторів на один запис
      // можуть вичерпати ліміт ретраїв через легітимні 409 Conflict — перевіряємо лише працездатність плану.
      if (!locResult) {
        const checkAlive = getTravelPlan(currentPlan.id);
        planCrudOps.add(1);
        if (!checkAlive) {
          ok = false;
        }
      }
    }

    // 2. Конкурентне оновлення самого спільного плану з optimistic locking
    const planUpdateResult = updatePlanWithVersionRetry(
      currentPlan.id,
      currentPlan.version,
      (ver, snapshot) => {
        const src = snapshot || currentPlan;
        return {
          title: src.title,
          description: `Shared stress update (${exec.vu.tags.stage}) at ${Date.now()}`,
          start_date: src.start_date,
          end_date: src.end_date,
          budget: src.budget || 2000.0,
          currency: src.currency || 'USD',
          is_public: true,
          version: ver,
        };
      },
      2
    );

    if (!planUpdateResult) {
      const stillAccessible = getTravelPlan(currentPlan.id);
      planCrudOps.add(1);
      if (!stillAccessible) {
        ok = false;
      }
    }

    // 3. Додавання та швидке видалення тимчасової локації під конкурентним блокуванням плану
    const tempLoc = addLocation(currentPlan.id, generateLocation());
    locationCrudOps.add(1);

    if (!tempLoc) {
      ok = false;
      return;
    }

    if (!deleteLocation(tempLoc.id)) {
      ok = false;
    }
    locationCrudOps.add(1);
  });

  return ok;
}

// ============================================================================
// TEARDOWN: Очищення створених у setup() спільних планів
// ============================================================================

export function teardown(data) {
  exec.vu.tags.stage = 'teardown';
  exec.vu.tags.phase = 'teardown';

  console.log('='.repeat(80));
  console.log('Teardown: verifying post-stress API responsiveness and cleaning up seeded plans...');

  const healthyAfterStress = checkHealth();
  console.log(`Post-stress health check: ${healthyAfterStress ? 'HEALTHY' : 'UNHEALTHY'}`);

  const seededPlans = data?.seededPlans || [];
  let deletedCount = 0;

  for (const plan of seededPlans) {
    if (deleteTravelPlan(plan.id)) {
      deletedCount++;
    }
    sleep(0.05);
  }

  console.log(`Cleaned up ${deletedCount}/${seededPlans.length} seeded plans.`);
  console.log('='.repeat(80));
}

// ============================================================================
// АНАЛІЗ СТАДІЙ (DEGRADATION ONSET, FAILURE THRESHOLD / BREAKING POINT, RECOVERY)
// ============================================================================

export function handleSummary(data) {
  const stageReport = analyzeStageMetrics(data);
  const textReport = formatStressSummaryReport(data, stageReport);

  return {
    stdout: textReport,
  };
}

/**
 * Аналізує метрики по кожному тегу stage для визначення:
 * - degradationOnset: перша стадія, де p(95) >= DEGRADATION_P95_MS або errorRate >= DEGRADATION_ERROR_RATE
 * - failureThreshold: перша стадія, де p(95) >= ABORT_P95_MS або errorRate >= ABORT_MAX_ERROR_RATE
 * - recoveryStatus: стан системи на стадії recovery_0vus (якщо тест дійшов до неї без abort)
 */
function analyzeStageMetrics(data) {
  const metrics = data?.metrics || {};
  const rows = [];

  let degradationOnset = null;
  let failureThreshold = null;
  let recoveryAssessment = 'NOT_REACHED (aborted at breaking point before recovery stage)';

  for (const stage of STAGE_TIMELINE) {
    const durMetric = metrics[`http_req_duration{stage:${stage.name}}`];
    const failMetric = metrics[`http_req_failed{stage:${stage.name}}`];
    const iterMetric = metrics[`stress_iteration_success{stage:${stage.name}}`];

    const durValues = durMetric?.values || null;
    const failValues = failMetric?.values || null;
    const iterValues = iterMetric?.values || null;

    const p95 = durValues && Number.isFinite(durValues['p(95)']) ? durValues['p(95)'] : null;
    const p99 = durValues && Number.isFinite(durValues['p(99)']) ? durValues['p(99)'] : null;
    const avg = durValues && Number.isFinite(durValues.avg) ? durValues.avg : null;
    const failRate = failValues && Number.isFinite(failValues.rate) ? failValues.rate : null;
    const requests = failValues
      ? (failValues.passes || 0) + (failValues.fails || 0)
      : 0;
    const iterSuccessRate = iterValues && Number.isFinite(iterValues.rate) ? iterValues.rate : null;

    const executed = requests > 0 || p95 !== null;
    let status = 'NOT_EXECUTED';

    if (executed) {
      const breachedFailure =
        (p95 !== null && p95 >= ABORT_P95_MS) ||
        (failRate !== null && failRate >= ABORT_MAX_ERROR_RATE);
      const breachedDegradation =
        (p95 !== null && p95 >= DEGRADATION_P95_MS) ||
        (failRate !== null && failRate >= DEGRADATION_ERROR_RATE);

      if (breachedFailure) {
        status = 'BREAKING_POINT';
        if (!failureThreshold && stage.phase === 'step') {
          failureThreshold = { stage: stage.name, targetVUs: stage.targetVUs, p95, failRate };
        }
        if (!degradationOnset && stage.phase === 'step') {
          degradationOnset = { stage: stage.name, targetVUs: stage.targetVUs, p95, failRate };
        }
      } else if (breachedDegradation) {
        status = 'DEGRADED';
        if (!degradationOnset && stage.phase === 'step') {
          degradationOnset = { stage: stage.name, targetVUs: stage.targetVUs, p95, failRate };
        }
      } else {
        status = 'HEALTHY';
      }

      if (stage.phase === 'recovery') {
        if (!breachedDegradation) {
          recoveryAssessment = `RECOVERED (p(95)=${formatMs(p95)}, error_rate=${formatPct(failRate)})`;
        } else if (!breachedFailure) {
          recoveryAssessment = `PARTIAL_RECOVERY (p(95)=${formatMs(p95)}, error_rate=${formatPct(failRate)})`;
        } else {
          recoveryAssessment = `FAILED_TO_RECOVER (p(95)=${formatMs(p95)}, error_rate=${formatPct(failRate)})`;
        }
      }
    }

    rows.push({
      stage: stage.name,
      phase: stage.phase,
      targetVUs: stage.targetVUs,
      requests,
      avg,
      p95,
      p99,
      failRate,
      iterSuccessRate,
      status,
    });
  }

  return {
    rows,
    degradationOnset,
    failureThreshold,
    recoveryAssessment,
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

function formatStressSummaryReport(data, report) {
  const m = data?.metrics || {};
  const totalReqs = m.http_reqs?.values?.count || 0;
  const rps = m.http_reqs?.values?.rate || 0;
  const globalP95 = m.http_req_duration?.values?.['p(95)'] ?? null;
  const globalP99 = m.http_req_duration?.values?.['p(99)'] ?? null;
  const globalFailRate = m.http_req_failed?.values?.rate ?? null;
  const lockConflicts = m.optimistic_lock_conflicts?.values?.passes || 0;
  const lockRetries = m.version_conflict_retries?.values?.count || 0;

  const lines = [];
  lines.push('');
  lines.push('='.repeat(98));
  lines.push('TRAVELAPI STEPPING STRESS TEST — STAGE & BREAKING-POINT SUMMARY');
  lines.push('='.repeat(98));
  lines.push(
    `Global Requests: ${totalReqs} (${rps.toFixed(1)} req/s) | ` +
      `Global p(95): ${formatMs(globalP95)} | Global p(99): ${formatMs(globalP99)} | ` +
      `Global Failure Rate: ${formatPct(globalFailRate)}`
  );
  lines.push(
    `Optimistic Locking: ${lockConflicts} HTTP 409 conflicts recorded | ` +
      `${lockRetries} version retry attempts executed`
  );
  lines.push(
    `Thresholds: Degradation onset at p(95)>=${DEGRADATION_P95_MS}ms or fail>=${formatPct(DEGRADATION_ERROR_RATE)} | ` +
      `Abort breaking point at p(95)>=${ABORT_P95_MS}ms or fail>=${formatPct(ABORT_MAX_ERROR_RATE)}`
  );
  lines.push('-'.repeat(98));
  lines.push(
    padRight('STAGE', 18) +
      padRight('VUs', 8) +
      padRight('REQS', 10) +
      padRight('AVG', 12) +
      padRight('P(95)', 12) +
      padRight('P(99)', 12) +
      padRight('ERR RATE', 11) +
      'STATUS'
  );
  lines.push('-'.repeat(98));

  for (const r of report.rows) {
    lines.push(
      padRight(r.stage, 18) +
        padRight(r.targetVUs, 8) +
        padRight(r.requests, 10) +
        padRight(formatMs(r.avg), 12) +
        padRight(formatMs(r.p95), 12) +
        padRight(formatMs(r.p99), 12) +
        padRight(formatPct(r.failRate), 11) +
        r.status
    );
  }

  lines.push('-'.repeat(98));

  if (report.degradationOnset) {
    const d = report.degradationOnset;
    lines.push(
      `Degradation Onset : ${d.stage} (${d.targetVUs} VUs) -> p(95)=${formatMs(d.p95)}, error_rate=${formatPct(d.failRate)}`
    );
  } else {
    lines.push('Degradation Onset : None detected across executed stages');
  }

  if (report.failureThreshold) {
    const f = report.failureThreshold;
    lines.push(
      `Failure Threshold : ${f.stage} (${f.targetVUs} VUs) -> p(95)=${formatMs(f.p95)}, error_rate=${formatPct(f.failRate)}`
    );
  } else {
    lines.push('Failure Threshold : Not reached (API survived up to maximum configured VUs)');
  }

  lines.push(`Recovery Status   : ${report.recoveryAssessment}`);
  lines.push('='.repeat(98));
  lines.push('');

  return lines.join('\n');
}
