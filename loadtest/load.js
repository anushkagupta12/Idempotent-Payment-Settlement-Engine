// k6 load test. Each iteration sends one payment with a unique key, then (if it succeeded) replays the
// same key and asserts it is a replay of the SAME transaction. Alice owns ACC-123, bob owns ACC-456,
// so traffic flows in both directions at once.
//
//   docker run --rm --network payment-engine-spring_default -v "${PWD}/loadtest:/scripts" \
//     -e VUS=40 -e DURATION=30s grafana/k6 run /scripts/load.js
import http from 'k6/http';
import encoding from 'k6/encoding';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const BASE = __ENV.BASE || 'http://app:8080';
const PREFIX = __ENV.PREFIX || 'load';
const VUS = parseInt(__ENV.VUS || '40');
const DURATION = __ENV.DURATION || '30s';

export const options = {
  scenarios: { load: { executor: 'constant-vus', vus: VUS, duration: DURATION } },
  thresholds: {
    'replay_mismatch': ['count==0'],     // a replay must never return a different transaction
    'http_5xx_unexpected': ['count==0'], // only 503 (retryable) is an acceptable server-side error
  },
};

const created = new Counter('r_201_created');
const replayed = new Counter('r_200_replay');
const failed = new Counter('r_422_failed');
const retryable = new Counter('r_503_retryable');
const inProgress = new Counter('r_409_in_progress');
const connErr = new Counter('r_conn_error');
const other = new Counter('r_other');
const replayMismatch = new Counter('replay_mismatch');
const unexpected5xx = new Counter('http_5xx_unexpected');

const auth = (u, p) => ({
  Authorization: 'Basic ' + encoding.b64encode(`${u}:${p}`),
  'Content-Type': 'application/json',
});

function tally(res) {
  switch (res.status) {
    case 201: created.add(1); break;
    case 200: replayed.add(1); break;
    case 422: failed.add(1); break;
    case 503: retryable.add(1); break;
    case 409: inProgress.add(1); break;
    case 0: connErr.add(1); break;
    default:
      other.add(1);
      if (res.status >= 500) unexpected5xx.add(1);
  }
}

export default function () {
  const aliceToBob = (__VU + __ITER) % 2 === 0;
  const user = aliceToBob ? ['alice', 'alice-dev'] : ['bob', 'bob-dev'];
  const body = JSON.stringify({
    sourceAccountId: aliceToBob ? 'ACC-123' : 'ACC-456',
    targetAccountId: aliceToBob ? 'ACC-456' : 'ACC-123',
    amountCents: 10 + ((__VU * 7 + __ITER) % 90),
  });
  const key = `${PREFIX}-${__VU}-${__ITER}`;
  const headers = Object.assign({ 'Idempotency-Key': key }, auth(user[0], user[1]));

  const res = http.post(`${BASE}/api/v1/payments`, body, { headers });
  tally(res);

  if (res.status === 201) {
    const again = http.post(`${BASE}/api/v1/payments`, body, { headers });
    tally(again);
    const ok = check(again, {
      'replay is 200': (r) => r.status === 200,
      'replay has same transactionId': (r) => r.json('transactionId') === res.json('transactionId'),
    });
    if (!ok) replayMismatch.add(1);
  }
}
