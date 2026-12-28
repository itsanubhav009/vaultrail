// One benchmark part: a fixed number of clients send transfers as fast as they are answered.
// Started by bench/run.sh, which sets every variable below.
import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const BASE = `${__ENV.BASE_URL}/api/v1`;
const WALLETS = Number(__ENV.WALLETS);
const CLIENTS = Number(__ENV.CLIENTS);
const WARMUP = Number(__ENV.WARMUP_SECONDS);
const SECONDS = Number(__ENV.MEASURE_SECONDS);

const transfers = new Counter('transfers_committed');
const gaveUp = new Counter('transfers_gave_up');

http.setResponseCallback(http.expectedStatuses(200, 201, 503));

export const options = {
  setupTimeout: '180s',
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    // The JIT compiler and the connection pool need a few seconds; they are not measured.
    warmup: { executor: 'constant-vus', vus: CLIENTS, duration: `${WARMUP}s`, gracefulStop: '0s' },
    measured: { executor: 'constant-vus', vus: CLIENTS, startTime: `${WARMUP}s`, duration: `${SECONDS}s` },
  },
  thresholds: {
    // Thresholds make k6 report these for the measured scenario alone.
    'http_req_duration{scenario:measured,name:transfer}': ['max>=0'],
    'transfers_committed{scenario:measured}': ['count>0'],
    'transfers_gave_up{scenario:measured}': ['count>=0'],
    checks: ['rate==1'],
  },
};

function headers(token, key) {
  const h = { 'Content-Type': 'application/json' };
  if (token) h.Authorization = `Bearer ${token}`;
  if (key) h['Idempotency-Key'] = key;
  return { headers: h, tags: { name: key ? 'transfer' : 'setup' } };
}

function mustPost(path, body, params, status) {
  const response = http.post(`${BASE}${path}`, JSON.stringify(body), params);
  if (response.status !== status) fail(`${path}: ${response.status} ${response.body}`);
  return response.json();
}

export function setup() {
  const run = `${Date.now()}`;
  const wallets = [];
  for (let i = 0; i < WALLETS; i++) {
    const account = { email: `bench-${run}-${i}@example.test`, password: `bench-password-${run}` };
    mustPost('/auth/register', account, headers(), 201);
    const token = mustPost('/auth/login', account, headers(), 200).accessToken;
    const id = mustPost('/wallets', { currency: 'INR' }, headers(token), 201).id;
    mustPost(`/wallets/${id}/top-ups`, { amountMinor: 100000000000 }, headers(token, `top-up-${run}-${i}`), 201);
    wallets.push({ id, token });
  }
  return { run, wallets };
}

export default function ({ run, wallets }) {
  const from = Math.floor(Math.random() * wallets.length);
  const to = (from + 1 + Math.floor(Math.random() * (wallets.length - 1))) % wallets.length;
  const response = http.post(
    `${BASE}/transfers`,
    JSON.stringify({ fromWalletId: wallets[from].id, toWalletId: wallets[to].id, amountMinor: 1 }),
    headers(wallets[from].token, `${run}-${__VU}-${__ITER}`),
  );
  if (response.status === 201) transfers.add(1);
  if (response.status === 503) gaveUp.add(1);
  check(response, { 'committed, or refused as contention': (r) => r.status === 201 || r.status === 503 });
}

export function handleSummary(data) {
  const latency = data.metrics['http_req_duration{scenario:measured,name:transfer}'].values;
  const count = (name) => (data.metrics[`${name}{scenario:measured}`]?.values.count ?? 0);
  const result = {
    locking: __ENV.LOCKING_MODE,
    contention: __ENV.CONTENTION,
    wallets: WALLETS,
    clients: CLIENTS,
    seconds: SECONDS,
    committed: count('transfers_committed'),
    gaveUp503: count('transfers_gave_up'),
    committedPerSecond: Math.round(count('transfers_committed') / SECONDS),
    latencyMs: { median: latency.med, p95: latency['p(95)'], p99: latency['p(99)'], max: latency.max },
    allChecksPassed: data.metrics.checks.values.fails === 0,
  };
  return { [__ENV.RESULT_FILE]: `${JSON.stringify(result, null, 2)}\n` };
}
