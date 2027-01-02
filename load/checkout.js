// 200 buyers hold a ticket each, pay, and wait until the sale is final.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const servers = __ENV.SERVERS.split(',');
const stripe = 'http://fake-stripe:12111';
const tickets = 200;

const sales = new Counter('sales');
const settled = new Trend('payment_to_sale', true);

export const options = {
  scenarios: {
    checkout: { executor: 'per-vu-iterations', vus: tickets, iterations: 1, maxDuration: '90s' },
  },
  thresholds: { sales: [`count==${tickets}`], checks: ['rate==1'] },
  summaryTrendStats: ['med', 'p(95)', 'max'],
};

const json = { 'Content-Type': 'application/json' };

export function setup() {
  const body = JSON.stringify({ name: 'checkout', ticketCount: tickets });
  const drop = http.post(`${servers[0]}/api/drops`, body, { headers: json }).json();
  return { id: drop.id, charges: http.get(`${stripe}/stats`).json('charges') };
}

export default function (drop) {
  const server = servers[__VU % servers.length];
  const headers = { ...json, 'X-Account-Id': `00000000-0000-4000-8000-${String(__VU).padStart(12, '0')}` };
  const hold = http.post(`${server}/api/drops/${drop.id}/holds`, JSON.stringify({ quantity: 1 }), { headers });
  if (!check(hold, { 'ticket held': (r) => r.status === 201 })) return;
  const holdId = hold.json('holdId');

  const payment = http.post(`${server}/api/holds/${holdId}/payment`, null, { headers });
  if (!check(payment, { 'payment started': (r) => r.status === 200 })) return;
  sleep(Math.random() * 3);
  http.post(`${stripe}/v1/payment_intents/${payment.json('intentId')}/confirm`);

  const start = Date.now();
  while (Date.now() - start < 60000) {
    if (http.get(`${server}/api/holds/${holdId}`, { headers }).json('status') === 'paid') {
      sales.add(1);
      settled.add(Date.now() - start);
      return;
    }
    sleep(0.25);
  }
}

export function teardown(before) {
  sleep(2); // let repeated events arrive
  const drop = http.get(`${servers[0]}/api/drops/${before.id}`).json();
  const stats = http.get(`${stripe}/stats`).json();
  check(drop, { 'every ticket is sold': (d) => d.sold === tickets });
  check(stats, {
    'one charge per ticket': (s) => s.charges - before.charges === tickets,
    'no payment charged twice': (s) => s.most_charges_on_one_payment === 1,
  });
}
