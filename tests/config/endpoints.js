/**
 * API Endpoints & Performance Thresholds Configuration
 * Конфігурація URL-адрес, заголовків та базових порогів продуктивності для k6 тестів
 */

export const BASE_URL = (__ENV.BASE_URL || 'http://127.0.0.1:4567').replace(/\/+$/, '');

export const DEFAULT_HEADERS = {
  'Content-Type': 'application/json',
  'Accept': 'application/json',
};

export const ENDPOINTS = {
  HEALTH: `${BASE_URL}/health`,
  TRAVEL_PLANS: `${BASE_URL}/api/travel-plans`,
  TRAVEL_PLAN_BY_ID: (id) => `${BASE_URL}/api/travel-plans/${id}`,
  LOCATIONS_FOR_PLAN: (planId) => `${BASE_URL}/api/travel-plans/${planId}/locations`,
  LOCATION_BY_ID: (id) => `${BASE_URL}/api/locations/${id}`,
};

export const SMOKE_THRESHOLDS = {
  'http_req_duration': ['p(95)<2000'],
  'http_req_failed': ['rate<0.05'],
  'api_errors': ['rate==0'],
};

export const DEFAULT_THRESHOLDS = {
  'http_req_duration': ['p(95)<800', 'p(99)<1500'],
  'http_req_failed': ['rate<0.01'],
  'api_errors': ['rate<0.01'],
};

export const LOAD_THRESHOLDS = {
  'http_req_duration': ['p(95)<500', 'p(99)<1000'],
  'http_req_duration{type:read}': ['p(95)<300', 'p(99)<600'],
  'http_req_duration{type:write}': ['p(95)<700', 'p(99)<1200'],
  'http_req_failed': ['rate<0.01'],
  'http_req_failed{type:read}': ['rate<0.01'],
  'http_req_failed{type:write}': ['rate<0.01'],
  'api_errors': ['rate<0.01'],
};

export const STRESS_THRESHOLDS = {
  'http_req_duration': ['p(95)<2000', 'p(99)<4000'],
  'http_req_failed': ['rate<0.05'],
  'api_errors': ['rate<0.05'],
};

/**
 * Спільні опції телеметрії k6 для стрімінгу метрик у Prometheus / Grafana:
 * - додає p(99) до summaryTrendStats поруч із avg, min, med, max, p(90), p(95)
 * - зберігає системні теги та кастомні теги stage / phase / time_window / type / endpoint
 */
export const MONITORING_OPTIONS = {
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
};
