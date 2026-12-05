import http from 'k6/http';
import { check } from 'k6';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const INITIAL_QUOTA = 10000000; // $10.00 in micro-USD

export const options = {
  scenarios: {
    concurrent_gateway_load: {
      executor: 'constant-vus',
      vus: 20,
      duration: '15s',
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    http_req_duration: ['p(99)<500'],
  },
};

export function setup() {
  const uniq = Date.now();
  const userResp = http.post(
    `${BASE_URL}/admin/users`,
    JSON.stringify({ username: `k6-user-${uniq}`, quotaBalance: INITIAL_QUOTA, unlimitedQuota: false }),
    { headers: { 'Content-Type': 'application/json' } }
  );
  const user = userResp.json();

  const tokenResp = http.post(
    `${BASE_URL}/admin/tokens`,
    JSON.stringify({ userId: user.id, name: 'k6-bench', rpmLimit: 100000, tpmLimit: 100000000 }),
    { headers: { 'Content-Type': 'application/json' } }
  );
  const apiKey = tokenResp.json().apiKey;

  http.post(
    `${BASE_URL}/admin/channels`,
    JSON.stringify({
      name: `k6-mock-${uniq}`,
      providerType: 'MOCK',
      baseUrl: 'mock://ok',
      apiKey: 'mock-secret',
      models: 'mock-fast,gpt-4o-mini',
      priority: 10,
      weight: 100,
    }),
    { headers: { 'Content-Type': 'application/json' } }
  );

  return { userId: user.id, apiKey };
}

export default function (data) {
  const res = http.post(
    `${BASE_URL}/v1/chat/completions`,
    JSON.stringify({
      model: 'mock-fast',
      messages: [{ role: 'user', content: 'Benchmark concurrent TCC optimistic locking and throughput.' }],
      max_tokens: 64,
      stream: false,
    }),
    {
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${data.apiKey}`,
      },
    }
  );
  check(res, {
    'status is 200': (r) => r.status === 200,
  });
}

export function teardown(data) {
  const user = http.get(`${BASE_URL}/admin/users/${data.userId}`).json();
  const analytics = http.get(`${BASE_URL}/admin/analytics/usage?userId=${data.userId}`).json();
  const expectedRemaining = INITIAL_QUOTA - analytics.totalCostQuota;
  console.log(
    `[Conservation Audit] calls=${analytics.totalCalls}, billed=${analytics.totalCostQuota}, ` +
    `remaining=${user.quotaBalance}, expected=${expectedRemaining}, frozen=${user.frozenQuota}`
  );
  if (user.frozenQuota !== 0 || user.quotaBalance !== expectedRemaining) {
    throw new Error(`Quota conservation violated! balance=${user.quotaBalance}, expected=${expectedRemaining}, frozen=${user.frozenQuota}`);
  }
}
