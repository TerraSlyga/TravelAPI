/**
 * ============================================================================
 * STANDARD LOAD TEST (TRAVEL PLANS & LOCATIONS)
 * ============================================================================
 *
 * МЕТА:
 * Комплексна перевірка продуктивності та стабільності Travel Planner API під
 * реалістичним робочим навантаженням із поступовим нарощуванням кількості
 * віртуальних користувачів (ramp-up), утриманням пікової конкурентності
 * (sustained peak concurrency) та плавним зниженням навантаження (ramp-down).
 *
 * ОХОПЛЕНІ ENDPOINTS:
 * - GET    /health                              (перевірка стану сервісу та БД)
 * - GET    /api/travel-plans                    (отримання списку планів)
 * - POST   /api/travel-plans                    (створення плану подорожі)
 * - GET    /api/travel-plans/{id}               (отримання плану з локаціями)
 * - PUT    /api/travel-plans/{id}               (оновлення плану з optimistic locking)
 * - DELETE /api/travel-plans/{id}               (каскадне видалення плану)
 * - POST   /api/travel-plans/{id}/locations     (додавання локації з auto-ordering)
 * - PUT    /api/locations/{id}                  (оновлення локації з optimistic locking)
 * - DELETE /api/locations/{id}                  (видалення локації)
 *
 * ПРОФІЛЬ НАВАНТАЖЕННЯ (STAGES):
 * 1. Warm-up / Ramp-up 1 (1m):  0  → 20 VUs (початковий розігрів)
 * 2. Gradual Ramp-up 2   (2m):  20 → 50 VUs (плавне виведення на пікову потужність)
 * 3. Sustained Peak      (5m):  50 VUs      (тривале утримання пікової конкурентності)
 * 4. Gradual Ramp-down 1 (1m):  50 → 20 VUs (поступове зниження активності)
 * 5. Cool-down           (1m):  20 → 0  VUs (повне завершення активних сесій)
 * (Тривалості та кількість VUs можна перевизначити через змінні середовища)
 *
 * ПОРОГИ (THRESHOLDS):
 * - Затримка (Latency): p(95) / p(99) загалом, окремо для read/write та по кожному endpoint
 * - Частота помилок (Failure Rate): http_req_failed < 1%, api_errors < 1%
 * - Успішність бізнес-перевірок (Checks): rate > 95%
 *
 * ============================================================================
 */

import { check, group, sleep } from 'k6';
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

const WARMUP_VUS = parseInt(__ENV.WARMUP_VUS || '400', 10);
const PEAK_VUS = parseInt(__ENV.PEAK_VUS || '1000', 10);

const STAGE_WARMUP_DURATION = __ENV.WARMUP_DURATION || '1m';
const STAGE_RAMPUP_DURATION = __ENV.RAMPUP_DURATION || '2m';
const STAGE_PEAK_DURATION = __ENV.PEAK_DURATION || '5m';
const STAGE_RAMPDOWN_DURATION = __ENV.RAMPDOWN_DURATION || '1m';
const STAGE_COOLDOWN_DURATION = __ENV.COOLDOWN_DURATION || '1m';

const SEED_PLANS_COUNT = parseInt(__ENV.SEED_PLANS_COUNT || '10', 10);

// ============================================================================
// КАСТОМНІ МЕТРИКИ
// ============================================================================

const workflowSuccessRate = new Rate('workflow_success_rate');
const workflowDurationMs = new Trend('workflow_duration_ms', true);
const planOperationsCount = new Counter('travel_plan_operations');
const locationOperationsCount = new Counter('location_operations');

// ============================================================================
// НАЛАШТУВАННЯ K6 (STAGES & THRESHOLDS)
// ============================================================================

export const options = {
  scenarios: {
    gradual_load_profile: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: STAGE_WARMUP_DURATION, target: WARMUP_VUS },     // Початковий розігрів
        { duration: STAGE_RAMPUP_DURATION, target: PEAK_VUS },       // Поступовий вихід на пік
        { duration: STAGE_PEAK_DURATION, target: PEAK_VUS },         // Утримання пікової конкурентності
        { duration: STAGE_RAMPDOWN_DURATION, target: WARMUP_VUS },   // Плавне зниження навантаження
        { duration: STAGE_COOLDOWN_DURATION, target: 0 },            // Завершення роботи (cool-down)
      ],
      gracefulRampDown: '30s',
    },
  },

  thresholds: {
    ...DEFAULT_THRESHOLDS,
    ...LOAD_THRESHOLDS,

    // Загальні пороги затримки (latency)
    'http_req_duration': ['p(95)<600', 'p(99)<1200', 'avg<250'],
    'http_req_duration{type:read}': ['p(95)<350', 'p(99)<700'],
    'http_req_duration{type:write}': ['p(95)<800', 'p(99)<1500'],

    // Деталізовані пороги затримки для travel plans та locations endpoints
    [`http_req_duration{endpoint:${BASE_URL}/api/travel-plans}`]: ['p(95)<600'],
    [`http_req_duration{endpoint:${BASE_URL}/api/travel-plans/:id}`]: ['p(95)<650'],
    [`http_req_duration{endpoint:${BASE_URL}/api/travel-plans/:id/locations}`]: ['p(95)<800'],
    [`http_req_duration{endpoint:${BASE_URL}/api/locations/:id}`]: ['p(95)<750'],

    // Пороги частоти відмов (failure rate thresholds)
    'http_req_failed': ['rate<0.01'],
    'http_req_failed{type:read}': ['rate<0.01'],
    'http_req_failed{type:write}': ['rate<0.01'],
    'api_errors': ['rate<0.01'],

    // Успішність бізнес-логіки та сценаріїв
    'workflow_success_rate': ['rate>0.95'],
    'checks': ['rate>0.95'],
  },

  ...MONITORING_OPTIONS,
  noConnectionReuse: false,
  userAgent: 'K6-LoadTest/1.0',
};

// ============================================================================
// SETUP: Перевірка готовності API та створення початкового пулу даних
// ============================================================================

export function setup() {
  console.log('='.repeat(80));
  console.log('Starting Travel Planner API Load Test');
  console.log(`Stages: 0 -> ${WARMUP_VUS} (${STAGE_WARMUP_DURATION}) -> ${PEAK_VUS} (${STAGE_RAMPUP_DURATION}) -> ${PEAK_VUS} sustained (${STAGE_PEAK_DURATION}) -> ${WARMUP_VUS} (${STAGE_RAMPDOWN_DURATION}) -> 0 (${STAGE_COOLDOWN_DURATION})`);
  console.log('='.repeat(80));

  const healthy = checkHealth();
  if (!healthy) {
    throw new Error('API health check failed during setup. Aborting load test.');
  }

  const seededPlans = [];

  for (let i = 0; i < SEED_PLANS_COUNT; i++) {
    const planPayload = {
      ...generateTravelPlan(),
      title: `Seeded Load Test Plan #${i + 1}`,
      is_public: true,
    };

    const created = createTravelPlan(planPayload);
    if (created) {
      const loc1 = addLocation(created.id, generateLocation());
      const loc2 = addLocation(created.id, generateLocationWithDates(30 + i));

      seededPlans.push({
        id: created.id,
        locationIds: [loc1?.id, loc2?.id].filter(Boolean),
      });
    }
  }

  console.log(`Seeded ${seededPlans.length} baseline travel plans with locations.`);
  return { seededPlans };
}

// ============================================================================
// ОСНОВНИЙ СЦЕНАРІЙ ВІРТУАЛЬНОГО КОРИСТУВАЧА
// ============================================================================

export default function (data) {
  const iterationStart = Date.now();
  const seededPlans = data?.seededPlans || [];
  let success = true;

  // Змішане робоче навантаження:
  // - 60%: Повний життєвий цикл плану подорожі та його локацій (Read + Write)
  // - 30%: Читання списку планів та деталей випадкових маршрутів з локаціями (Read-only)
  // - 10%: Конкурентне додавання/оновлення локацій та планів із перевіркою здоров'я API
  const roll = Math.random();

  if (roll < 0.60) {
    success = executeFullPlanAndLocationsLifecycle();
  } else if (roll < 0.90) {
    success = executeBrowsePlansAndLocationsFlow(seededPlans);
  } else {
    success = executeSharedPlanCollaborationFlow(seededPlans);
  }

  workflowDurationMs.add(Date.now() - iterationStart);
  workflowSuccessRate.add(success ? 1 : 0);

  thinkTime(0.5, 1.5);
}

// ============================================================================
// ПОТІК 1: ПОВНИЙ ЖИТТЄВИЙ ЦИКЛ TRAVEL PLAN & LOCATIONS (60%)
// ============================================================================

function executeFullPlanAndLocationsLifecycle() {
  let ok = true;

  group('Full Travel Plan & Locations Lifecycle', function () {
    // 1. Отримання списку планів
    const plans = listTravelPlans();
    planOperationsCount.add(1);
    if (!plans) {
      ok = false;
    }

    thinkTime(0.3, 0.8);

    // 2. Створення нового плану подорожі
    const initialPlanData = generateTravelPlan();
    const createdPlan = createTravelPlan(initialPlanData);
    planOperationsCount.add(1);

    if (!createdPlan) {
      ok = false;
      return;
    }

    const planId = createdPlan.id;
    let planVersion = createdPlan.version;

    thinkTime(0.3, 0.8);

    // 3. Додавання двох локацій (перевірка auto-ordering: visit_order 1 та 2)
    const firstLocation = addLocation(planId, generateLocation());
    locationOperationsCount.add(1);

    const secondLocation = addLocation(planId, generateLocationWithDates(32));
    locationOperationsCount.add(1);

    if (!firstLocation || !secondLocation) {
      ok = false;
      deleteTravelPlan(planId);
      planOperationsCount.add(1);
      return;
    }

    check({ firstLocation, secondLocation }, {
      'locations sequential visit_order assigned': ({ firstLocation: l1, secondLocation: l2 }) =>
        l1.visit_order === 1 && l2.visit_order === 2,
    });

    thinkTime(0.3, 0.8);

    // 4. Читання плану разом зі створеними локаціями
    const fetchedPlan = getTravelPlan(planId);
    planOperationsCount.add(1);

    if (!fetchedPlan) {
      ok = false;
      deleteTravelPlan(planId);
      planOperationsCount.add(1);
      return;
    }

    planVersion = fetchedPlan.version;

    check(fetchedPlan, {
      'fetched plan includes both locations': (p) =>
        Array.isArray(p.locations) && p.locations.length === 2,
    });

    thinkTime(0.3, 0.8);

    // 5. Оновлення першої локації (з обов'язковою версією для optimistic locking)
    const locationUpdatePayload = {
      name: `${firstLocation.name} (Updated)`,
      address: firstLocation.address,
      latitude: firstLocation.latitude,
      longitude: firstLocation.longitude,
      budget: parseFloat(((firstLocation.budget || 50) + 25).toFixed(2)),
      notes: 'Updated during sustained load test',
      version: firstLocation.version || 1,
    };

    const updatedLocation = updateLocation(firstLocation.id, locationUpdatePayload);
    locationOperationsCount.add(1);

    if (!updatedLocation) {
      ok = false;
    } else {
      check(updatedLocation, {
        'location version incremented': (loc) => loc.version === (firstLocation.version || 1) + 1,
      });
    }

    thinkTime(0.3, 0.8);

    // 6. Оновлення самого travel plan з актуальною версією
    const latestPlanBeforeUpdate = getTravelPlan(planId);
    planOperationsCount.add(1);
    if (latestPlanBeforeUpdate) {
      planVersion = latestPlanBeforeUpdate.version;
    }

    const planUpdatePayload = generateTravelPlanUpdate(planVersion);
    const updatedPlan = updateTravelPlan(planId, planUpdatePayload);
    planOperationsCount.add(1);

    if (!updatedPlan || updatedPlan.conflict) {
      ok = false;
    }

    thinkTime(0.3, 0.8);

    // 7. Видалення другої локації
    const locationDeleted = deleteLocation(secondLocation.id);
    locationOperationsCount.add(1);
    if (!locationDeleted) {
      ok = false;
    }

    // 8. Верифікація стану плану після видалення локації
    const planAfterLocDelete = getTravelPlan(planId);
    planOperationsCount.add(1);
    if (!planAfterLocDelete) {
      ok = false;
    } else {
      check(planAfterLocDelete, {
        'one location remains after delete': (p) =>
          Array.isArray(p.locations) && p.locations.length === 1,
      });
    }

    thinkTime(0.2, 0.6);

    // 9. Видалення travel plan та перевірка 404
    const planDeleted = deleteTravelPlan(planId);
    planOperationsCount.add(1);

    if (!planDeleted) {
      ok = false;
    } else {
      const confirmedDeleted = verifyPlanDeleted(planId);
      planOperationsCount.add(1);
      if (!confirmedDeleted) {
        ok = false;
      }
    }
  });

  return ok;
}

// ============================================================================
// ПОТІК 2: АКТИВНИЙ ПЕРЕГЛЯД ПЛАНІВ ТА ЛОКАЦІЙ (30%)
// ============================================================================

function executeBrowsePlansAndLocationsFlow(seededPlans) {
  let ok = true;

  group('Browse Travel Plans & Locations', function () {
    const allPlans = listTravelPlans();
    planOperationsCount.add(1);

    if (!allPlans) {
      ok = false;
      return;
    }

    const candidateIds = seededPlans.length > 0
      ? seededPlans.map((p) => p.id)
      : allPlans.map((p) => p.id);

    if (candidateIds.length === 0) {
      return;
    }

    const readsCount = Math.min(3, candidateIds.length);
    for (let i = 0; i < readsCount; i++) {
      const targetId = candidateIds[Math.floor(Math.random() * candidateIds.length)];
      const details = getTravelPlan(targetId);
      planOperationsCount.add(1);

      if (!details) {
        ok = false;
      }
      thinkTime(0.3, 0.9);
    }
  });

  return ok;
}

// ============================================================================
// ПОТІК 3: КОНКУРЕНТНА РОБОТА ЗІ СПІЛЬНИМИ ПЛАНАМИ ТА HEALTH CHECK (10%)
// ============================================================================

function executeSharedPlanCollaborationFlow(seededPlans) {
  let ok = true;

  group('Concurrent Collaboration & Health Check', function () {
    if (!checkHealth()) {
      ok = false;
      return;
    }

    if (seededPlans.length === 0) {
      return;
    }

    const target = seededPlans[Math.floor(Math.random() * seededPlans.length)];
    const currentPlan = getTravelPlan(target.id);
    planOperationsCount.add(1);

    if (!currentPlan) {
      ok = false;
      return;
    }

    thinkTime(0.2, 0.5);

    // Додаємо тимчасову локацію до спільного плану під конкурентним навантаженням
    const tempLocation = addLocation(currentPlan.id, generateLocation());
    locationOperationsCount.add(1);

    if (!tempLocation) {
      ok = false;
      return;
    }

    thinkTime(0.2, 0.5);

    // Спроба конкурентного оновлення спільного плану (409 Conflict є допустимим при optimistic locking)
    const freshPlan = getTravelPlan(currentPlan.id);
    planOperationsCount.add(1);

    if (freshPlan) {
      const updatePayload = {
        title: freshPlan.title,
        description: `Concurrent update at ${Date.now()}`,
        start_date: freshPlan.start_date,
        end_date: freshPlan.end_date,
        budget: freshPlan.budget || 1500.0,
        currency: freshPlan.currency || 'USD',
        is_public: true,
        version: freshPlan.version,
      };

      const updateResult = updateTravelPlan(freshPlan.id, updatePayload);
      planOperationsCount.add(1);
      if (!updateResult) {
        ok = false;
      }
    }

    thinkTime(0.2, 0.5);

    // Прибираємо тимчасову локацію, щоб не переповнювати спільний план
    const removed = deleteLocation(tempLocation.id);
    locationOperationsCount.add(1);
    if (!removed) {
      ok = false;
    }
  });

  return ok;
}

// ============================================================================
// TEARDOWN: Очищення початкових тестових даних
// ============================================================================

export function teardown(data) {
  console.log('='.repeat(80));
  console.log('Cleaning up seeded travel plans...');

  const seededPlans = data?.seededPlans || [];
  let cleaned = 0;

  for (const plan of seededPlans) {
    if (deleteTravelPlan(plan.id)) {
      cleaned++;
    }
    sleep(0.05);
  }

  console.log(`Cleanup complete: ${cleaned}/${seededPlans.length} seeded plans removed.`);
  console.log('Travel Planner API Load Test finished.');
  console.log('='.repeat(80));
}
