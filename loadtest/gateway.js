import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';
import { Counter } from 'k6/metrics';

const mode = __ENV.LOAD_CASE;
const rate = Number(__ENV.LOAD_RATE);
const vus = Number(__ENV.LOAD_VUS);
const duration = __ENV.LOAD_DURATION + 's';
const stream = mode === 'stream';
const tight = mode === 'quota' || mode === 'dept_quota';
const expectedRejectionCode = mode === 'dept_quota' ? 'insufficient_department_quota' : 'insufficient_key_quota';

const scenarios = {
  rate: {
    executor: 'constant-arrival-rate', rate, timeUnit: '1s', duration,
    preAllocatedVUs: vus, maxVUs: vus, gracefulStop: '36s',
  },
  stream: { executor: 'constant-vus', vus, duration, gracefulStop: '36s' },
  quota: { executor: 'per-vu-iterations', vus, iterations: 1, maxDuration: '45s' },
  dept_quota: { executor: 'per-vu-iterations', vus, iterations: 1, maxDuration: '45s' },
};

export const options = {
  scenarios: { gateway: scenarios[mode] },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
};

const successful = new Counter('successful_completions');
const quotaRejected = new Counter('quota_rejections');
http.setResponseCallback(tight ? http.expectedStatuses(200, 402) : http.expectedStatuses(200));

const body = JSON.stringify({
  model: 'mock-load',
  max_tokens: 5,
  stream,
  ...(stream ? { stream_options: { include_usage: true } } : {}),
  messages: [{ role: 'user', content: 'Reply with a short greeting.' }],
});

function validUsage(usage) {
  return usage && usage.prompt_tokens === 3 && usage.completion_tokens === 5;
}

function validStream(raw) {
  const events = raw.trim().split(/\r?\n\r?\n/);
  return events.at(-1) === 'data: [DONE]'
    && events.some((event) => event.startsWith('data: {') && validUsage(JSON.parse(event.slice(6)).usage));
}

const keys = __ENV.LOAD_REQUEST_KEY.split(',');

export default function () {
  const key = keys[exec.scenario.iterationInTest % keys.length];
  const response = http.post(__ENV.LOAD_BASE_URL + '/v1/chat/completions', body, {
    headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + key },
    redirects: 0,
    timeout: '34s',
  });
  let ok = false;
  let denied = false;
  try {
    if (response.status === 200) ok = stream ? validStream(response.body) : validUsage(response.json().usage);
    if (tight && response.status === 402) denied = response.json().error?.code === expectedRejectionCode;
  } catch {
    // A malformed or truncated response is included in failed checks.
  }
  successful.add(ok ? 1 : 0);
  quotaRejected.add(denied ? 1 : 0);
  check(response, { 'valid completion or expected quota rejection': () => ok || denied });
}

export function handleSummary(data) {
  const metrics = data.metrics;
  return {
    [__ENV.LOAD_SUMMARY]: JSON.stringify({
      durationMs: data.state.testRunDurationMs,
      requests: metrics.http_reqs?.values.count ?? 0,
      successful: metrics.successful_completions?.values.count ?? 0,
      quotaRejected: metrics.quota_rejections?.values.count ?? 0,
      droppedIterations: metrics.dropped_iterations?.values.count ?? 0,
      httpFailureRate: metrics.http_req_failed?.values.rate ?? null,
      latencyMs: metrics.http_req_duration?.values ?? {},
    }, null, 2) + '\n',
  };
}
