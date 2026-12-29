import http from 'k6/http';
import { Trend, Counter } from 'k6/metrics';

const queries = JSON.parse(open('./queries.json'));
const duration = new Trend('sf_original_duration', true);
const result = new Counter('sf_original_result');
const failures = new Counter('sf_original_failure');
const retries = new Counter('sf_retry');
const mode = __ENV.SF_PERF_MODE;
const base = __ENV.SF_PERF_BASE_URL;
const institution = __ENV.SF_PERF_INSTITUTION_ID;

if (!['warmup', 'search', 'statistics'].includes(mode)
    || !/^http:\/\/(127\.0\.0\.1|host\.docker\.internal):\d+$/.test(base)) {
  throw new Error('Invalid isolated performance target');
}

export const options = {
  scenarios: {
    requests: mode === 'warmup'
      ? { executor: 'constant-vus', vus: 10, duration: '30s', gracefulStop: '0s' }
      : { executor: 'shared-iterations', vus: 10, iterations: 200, maxDuration: '20m', gracefulStop: '0s' },
  },
  thresholds: {},
};

function valid(response, group) {
  if (response.status !== 200) return false;
  try {
    const body = response.json();
    if (group === 'search') {
      return Number.isInteger(body.total) && body.total >= 0 && Array.isArray(body.items)
        && Number.isInteger(body.page) && body.page === 1
        && body.items.length <= body.page_size;
    }
    return Number.isInteger(body.sample_count) && body.sample_count >= 0
      && Array.isArray(body.groups) && body.query?.metric === 'achievement_count';
  } catch (_) {
    return false;
  }
}

export default function () {
  const group = mode === 'warmup' ? ((__VU + __ITER) % 2 ? 'search' : 'statistics') : mode;
  const cases = queries[group];
  const index = (__VU + __ITER) % cases.length;
  const selected = cases[index];
  const params = selected.params.replaceAll('{institution_id}', encodeURIComponent(institution));
  const url = `${base}/api/v1/${group === 'search' ? 'search' : 'statistics'}?${params}`;
  const tags = { group, query_id: selected.id, phase: mode };
  const response = http.get(url, { tags, timeout: '15s', responseType: 'text' });
  const good = valid(response, group);
  duration.add(response.timings.duration, tags);
  result.add(1, { ...tags, success: String(good) });
  if (!good) {
    failures.add(1, { ...tags, failure: response.status === 0 ? 'connection' : String(response.status) });
    if (mode !== 'warmup') {
      const retry = http.get(url, { tags: { ...tags, phase: 'retry' }, timeout: '15s', responseType: 'text' });
      retries.add(1, { ...tags, success: String(valid(retry, group)) });
    }
  }
}
