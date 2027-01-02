// A crowd joins a drop early, waits for the draw, and buys when its turn comes. Some people ignore their
// turn, and some never pay, so tickets come back and the queue moves on.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const servers = __ENV.SERVERS.split(',');
const stripe = 'http://fake-stripe:12111';
const buyers = Number(__ENV.BUYERS);
const tickets = 200;
const joinFor = 20; // seconds

const claimTime = new Trend('claim_time', true);
const positionTime = new Trend('position_time', true);
const missed = new Counter('turns_missed');
const unpaid = new Counter('holds_left_unpaid');
const unexpected = new Counter('unexpected_answers');

http.setResponseCallback(http.expectedStatuses(200, 201));

export const options = {
  scenarios: {
    crowd: { executor: 'per-vu-iterations', vus: buyers, iterations: 1, maxDuration: '3m' },
  },
  setupTimeout: '20s',
  thresholds: {
    checks: ['rate==1'],
    unexpected_answers: ['count==0'],
  },
  summaryTrendStats: ['med', 'p(95)', 'max'],
};

const json = { 'Content-Type': 'application/json' };

export function setup() {
  const opensAt = Date.now() + (joinFor + 10) * 1000;
  const drop = http.post(`${servers[0]}/api/drops`,
    JSON.stringify({ name: 'waiting room', ticketCount: tickets, opensAt: new Date(opensAt).toISOString() }),
    { headers: { ...json, Cookie: 'session=load-test-1' } }).json();
  console.log(`drop ${drop.id}`);
  return { id: drop.id, opensAt };
}

export default function (drop) {
  const url = `${servers[__VU % servers.length]}/api/drops/${drop.id}`;
  const headers = { ...json, Cookie: `session=load-test-${__VU}` };
  const ok = (res) => {
    if (res.status === 200 || res.status === 201) return true;
    unexpected.add(1, { status: String(res.status) });
    return false;
  };

  sleep(Math.random() * joinFor);
  if (!ok(http.post(`${url}/entry`, null, { headers }))) return;
  sleep((drop.opensAt - Date.now()) / 1000 + 5 + Math.random() * 3);

  while (true) {
    const res = http.get(`${url}/entry`, { headers });
    if (!ok(res)) return;
    positionTime.add(res.timings.duration);
    const entry = res.json();
    if (entry.status === 'open') return takeTurn(url, headers, ok, entry.maxTickets);
    if (entry.status !== 'waiting') return; // sold out
    if (entry.position === null) sleep(1 + Math.random() * 2); // the draw is about to happen
    else if (entry.position <= 400) sleep(1);
    else sleep(4 + Math.random() * 2);
  }
}

function takeTurn(url, headers, ok, maxTickets) {
  const kind = Math.random();
  if (kind < 0.1) return missed.add(1);
  const claim = http.post(`${url}/holds`, JSON.stringify({ quantity: kind < 0.3 ? 1 : maxTickets }), { headers });
  if (!ok(claim)) return;
  claimTime.add(claim.timings.duration);
  if (kind > 0.9) return unpaid.add(1);
  const payment = http.post(`${url.split('/api/')[0]}/api/holds/${claim.json('holdId')}/payment`, null, { headers });
  if (ok(payment)) http.post(`${stripe}/v1/payment_intents/${payment.json('intentId')}/confirm`);
}

export function teardown(drop) {
  check(http.get(`${servers[0]}/api/drops/${drop.id}`).json(), { 'every ticket is sold': (d) => d.sold === tickets });
}
