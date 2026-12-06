import http from 'k6/http';
import { randomSeed, sleep } from 'k6';
import exec from 'k6/execution';
import { Counter, Rate } from 'k6/metrics';
import { makeEvent, isAccepted } from '../performance/event.js';

const accepted = new Counter('pulseflow_accepted');
const apiFailures = new Rate('pulseflow_api_failures');
const abort = { threshold: 'rate<0.05', abortOnFail: true, delayAbortEval: '10s' };

export const options = {
  scenarios: {
    plateau: {
      executor: 'per-vu-iterations',
      vus: Number(__ENV.VUS),
      iterations: Number(__ENV.ITERATIONS),
      maxDuration: '2m',
      gracefulStop: '12s',
    },
  },
  maxRedirects: 0,
  thresholds: { http_req_failed: [abort], pulseflow_api_failures: [abort] },
};

export default function () {
  const vu = exec.vu.idInTest;
  const iteration = exec.vu.iterationInScenario;
  if (iteration === 0) randomSeed(Number(__ENV.SEED) + vu);
  const event = makeEvent(iteration);
  event.eventId = `k6-${__ENV.RUN_ID}-${vu}-${iteration}`;
  event.userId = Number(__ENV.USER_BASE) + (((vu - 1) * 131 + Math.floor(iteration / 8)) % 8192);
  const response = http.post('http://127.0.0.1:28080/api/events', JSON.stringify(event), {
    headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
    timeout: '12s',
  });
  const ok = isAccepted(response);
  accepted.add(ok ? 1 : 0);
  apiFailures.add(!ok);
  if (!ok) console.warn(`event=${event.eventId} status=${response.status} error=${response.error_code}`);
  sleep(0.05);
}
