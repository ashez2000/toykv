import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const KEYSPACE = parseInt(__ENV.KEYSPACE || '1000');
const READ_RATIO = parseFloat(__ENV.READ_RATIO || '0.8'); // 80% GET, 20% PUT

const unexpected = new Counter('unexpected_status');

export const options = {
  stages: [
    { duration: '15s', target: 50 }, // ramp up
    { duration: '45s', target: 50 }, // hold
    { duration: '10s', target: 0 },  // ramp down
  ],
  thresholds: {
    http_req_failed: ['rate<0.01'],     // note: 404 on GET counts as failed unless expected (see setup)
    http_req_duration: ['p(95)<100'],
    unexpected_status: ['count==0'],
  },
};

// Preload keys so reads hit existing data.
export function setup() {
  for (let i = 0; i < KEYSPACE; i++) {
    http.put(`${BASE_URL}/kv/key-${i}`, `initial-${i}`);
  }
}

export default function () {
  const key = `key-${Math.floor(Math.random() * KEYSPACE)}`;
  const url = `${BASE_URL}/kv/${key}`;

  if (Math.random() < READ_RATIO) {
    const res = http.get(url);
    check(res, { 'GET 200': (r) => r.status === 200 }) || unexpected.add(1);
  } else {
    const res = http.put(url, `value-${__VU}-${__ITER}`);
    check(res, { 'PUT 201': (r) => r.status === 201 }) || unexpected.add(1);
  }
}
