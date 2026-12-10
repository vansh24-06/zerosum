// k6 load test for Zerosum. Run with loadtest/run.sh against the Compose stack.
//
// setup():    signs up USERS users, logs each in, each opens a wallet, and an admin funds every wallet
//             from one cash account in a single balanced posting.
// scenarios:  run at the same time for DURATION:
//   spread    random user pays random user: contention spread across many accounts
//   hot       everyone pays one "hot" wallet and it pays them back: all lock the SAME row
//   retries   groups of iterations share one Idempotency-Key and resend it: must move money once
// teardown(): sums every wallet's balance (must equal what setup put in) and checks none is negative.
//
// 422 "Insufficient funds" is an expected answer (the overdraft check working), not an error. So is a 422
// risk refusal (a problem with a "code", e.g. DAILY_LIMIT), counted separately and tagged by rule.

import http from 'k6/http';
import exec from 'k6/execution';
import { check, fail } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://app:8080';
const USERS = Number(__ENV.USERS || 50);
const START_PAISE = 20_000;                // ₹200.00 per wallet: small, so overdraft attempts are common
const HOT_START_PAISE = 200_000;           // the hot wallet starts with ₹2,000.00
const DURATION = __ENV.DURATION || '60s';
const RUN = __ENV.RUN_ID || String(Date.now());

// 201 created, 200 idempotent replay, 422 refused (insufficient funds or a risk rule). Anything else fails.
http.setResponseCallback(http.expectedStatuses(200, 201, 422));

const created = new Counter('transfers_created');
const replayed = new Counter('transfers_replayed');
const refused = new Counter('transfers_refused_insufficient_funds');
const refusedRisk = new Counter('transfers_refused_risk'); // tagged with the rule
const transferLatency = new Trend('transfer_latency', true);

export const options = {
  setupTimeout: '180s',
  teardownTimeout: '120s',
  scenarios: {
    spread:  { executor: 'constant-vus', vus: 30, duration: DURATION, exec: 'spread' },
    hot:     { executor: 'constant-vus', vus: 20, duration: DURATION, exec: 'hot' },
    retries: { executor: 'constant-vus', vus: 10, duration: DURATION, exec: 'retries' },
  },
  thresholds: {
    http_req_failed: ['rate<0.001'],                      // no 5xx, no deadlocks surfacing as errors
    'transfer_latency': ['p(95)<500'],
    'transfer_latency{scenario:hot}': ['p(95)<1000'],     // one locked row: slower, but bounded
    checks: ['rate==1'],
    'checks{phase:final}': ['rate==1'],                   // the money invariants in teardown()
  },
};

const json = { 'Content-Type': 'application/json' };
const bearer = (token) => ({ ...json, Authorization: `Bearer ${token}` });

function must(res, status, what) {
  if (res.status !== status) fail(`${what}: HTTP ${res.status} ${res.body}`);
  return res.json();
}

export function setup() {
  const admin = must(http.post(`${BASE}/auth/login`, JSON.stringify({
    username: __ENV.ADMIN_USERNAME, password: __ENV.ADMIN_PASSWORD }), { headers: json }), 200, 'admin login')
    .accessToken;

  // Users sign up and log in (in parallel batches: BCrypt is deliberately slow).
  const creds = [...Array(USERS).keys()].map((i) => ({ username: `lt${RUN}u${i}`, password: `pw-${RUN}-${i}` }));
  http.batch(creds.map((c) => ['POST', `${BASE}/auth/register`, JSON.stringify(c), { headers: json }]))
    .forEach((r, i) => must(r, 201, `register ${i}`));
  const tokens = http.batch(creds.map((c) => ['POST', `${BASE}/auth/login`, JSON.stringify(c), { headers: json }]))
    .map((r, i) => must(r, 200, `login ${i}`).accessToken);

  // Each user opens their own wallet.
  const wallets = http.batch(tokens.map((t, i) => ['POST', `${BASE}/accounts`,
    JSON.stringify({ code: `lt:${RUN}:w${i}`, name: `load ${i}`, type: 'LIABILITY' }), { headers: bearer(t) }]))
    .map((r, i) => must(r, 201, `wallet ${i}`).id);

  // One balanced posting funds them all: debit cash once, credit every wallet.
  const cash = must(http.post(`${BASE}/accounts`, JSON.stringify({ code: `lt:${RUN}:cash`, name: 'load cash',
    type: 'ASSET' }), { headers: bearer(admin) }), 201, 'cash account').id;
  const amounts = wallets.map((_, i) => (i === 0 ? HOT_START_PAISE : START_PAISE));
  const total = amounts.reduce((a, b) => a + b, 0);
  must(http.post(`${BASE}/ledger-transactions`, JSON.stringify({
    description: `load test ${RUN} funding`,
    lines: [{ accountId: cash, direction: 'DEBIT', amountPaise: total },
      ...wallets.map((w, i) => ({ accountId: w, direction: 'CREDIT', amountPaise: amounts[i] }))],
  }), { headers: bearer(admin) }), 201, 'funding');

  // Wallet 0 is the hot account.
  return { admin, users: wallets.map((w, i) => ({ wallet: w, token: tokens[i] })), total };
}

function transfer(payer, payee, paise, key, scenario) {
  const res = http.post(`${BASE}/transfers`, JSON.stringify({
    fromAccountId: payer.wallet, toAccountId: payee.wallet, amountPaise: paise, description: scenario,
  }), { headers: { ...bearer(payer.token), 'Idempotency-Key': key }, tags: { name: 'transfer' } });
  transferLatency.add(res.timings.duration, { scenario });
  if (res.status === 201) created.add(1);
  else if (res.status === 200) replayed.add(1);
  else if (res.status === 422 && res.body.includes('Insufficient funds')) refused.add(1);
  const riskCode = res.status === 422 ? riskRule(res) : null;
  if (riskCode) refusedRisk.add(1, { rule: riskCode });
  check(res, { 'transfer: 201, 200 replay, or 422 insufficient funds / risk refusal': (r) =>
    r.status === 201 || r.status === 200
      || (r.status === 422 && (r.body.includes('Insufficient funds') || riskCode !== null)) });
  return res;
}

/** A risk refusal's reason code ("DAILY_LIMIT"...), or null. */
function riskRule(res) {
  try {
    return res.json('code') || null;
  } catch (e) {
    return null;
  }
}

const pick = (n) => Math.floor(Math.random() * n);
function twoDistinct(n) {
  const a = pick(n);
  return [a, (a + 1 + pick(n - 1)) % n];
}
const key = () => `${RUN}-${exec.vu.idInTest}-${exec.scenario.iterationInTest}-${Math.random()}`;

export function spread(data) {
  const [a, b] = twoDistinct(data.users.length - 1).map((i) => i + 1); // everyone but the hot wallet
  transfer(data.users[a], data.users[b], 1 + pick(2_000), key(), 'spread');
}

export function hot(data) {
  const other = data.users[1 + pick(data.users.length - 1)];
  const hotUser = data.users[0];
  if (Math.random() < 0.5) transfer(other, hotUser, 1 + pick(1_000), key(), 'hot');
  else transfer(hotUser, other, 1 + pick(1_000), key(), 'hot');
}

// Every 3 consecutive iterations (spread over the 10 VUs, so concurrently) share one key and one body.
// Each sends it, then resends it: all answers for a key must be the SAME transfer.
export function retries(data) {
  const group = Math.floor(exec.scenario.iterationInTest / 3);
  const n = data.users.length - 1;
  const payer = data.users[1 + (group % n)];
  const payee = data.users[1 + ((group % n) + 1 + (group % (n - 1))) % n];
  const k = `${RUN}-retry-${group}`;
  const paise = 1 + ((group * 37) % 500);
  const first = transfer(payer, payee, paise, k, 'retries');
  const again = transfer(payer, payee, paise, k, 'retries');
  if (first.status < 300 && again.status < 300) {
    check(again, {
      'retry returns the same transfer': (r) => r.json('id') === first.json('id'),
      'retry is marked as a replay': (r) => r.headers['Idempotency-Replayed'] === 'true',
    });
  }
}

export function teardown(data) {
  const balances = http.batch(data.users.map((u) => ['GET', `${BASE}/accounts/${u.wallet}/balance`, null,
    { headers: bearer(data.admin) }])).map((r) => must(r, 200, 'balance').balancePaise);
  const sum = balances.reduce((a, b) => a + b, 0);
  const negative = balances.filter((b) => b < 0).length;
  console.log(`final: ${balances.length} wallets, sum ${sum} paise (expected ${data.total}), `
    + `${negative} negative, hot wallet ${balances[0]}`);
  check(null, {
    'sum of all balances unchanged': () => sum === data.total,
    'no overdrafts (no negative balance)': () => negative === 0,
  }, { phase: 'final' });
}
