// Every buyer sends one claim at the same moment. Exactly TICKETS of them may succeed.
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const servers = __ENV.SERVERS.split(',');
const buyers = Number(__ENV.BUYERS || 5000);
const tickets = Number(__ENV.TICKETS || 200);

const held = new Counter('claims_held');
const refused = new Counter('claims_refused');
const unexpected = new Counter('claims_unexpected');

// "Sold out" is an expected answer, not a failed request.
http.setResponseCallback(http.expectedStatuses(200, 201, 409));

export const options = {
  scenarios: {
    rush: { executor: 'per-vu-iterations', vus: buyers, iterations: 1, maxDuration: '60s' },
  },
  thresholds: {
    claims_held: [`count==${tickets}`],
    claims_refused: [`count==${buyers - tickets}`],
    checks: ['rate==1'],
  },
  summaryTrendStats: ['med', 'p(95)', 'max'],
};

const json = { 'Content-Type': 'application/json' };

export function setup() {
  const body = JSON.stringify({ name: 'rush', ticketCount: tickets });
  const drop = http.post(`${servers[0]}/api/drops`, body, { headers: json }).json();
  console.log(`drop ${drop.id}`);
  return { id: drop.id };
}

export default function (drop) {
  const account = `00000000-0000-4000-8000-${String(__VU).padStart(12, '0')}`;
  const res = http.post(
    `${servers[__VU % servers.length]}/api/drops/${drop.id}/holds`,
    JSON.stringify({ quantity: 1 }),
    { headers: { ...json, 'X-Account-Id': account }, timeout: '60s' },
  );
  if (res.status === 201) held.add(1);
  else if (res.status === 409) refused.add(1);
  else unexpected.add(1, { status: String(res.status) });
}

export function teardown(drop) {
  const after = http.get(`${servers[0]}/api/drops/${drop.id}`).json();
  check(after, {
    'every ticket is held': (d) => d.held === tickets,
    'none are left over': (d) => d.available === 0,
  });
}
