// Read-heavy browsing at a fixed request rate, to measure what the Redis cache saves.
//
// Run it twice and compare db_statements_per_request:
//   1. normal (cache on):              k6 run -e LABEL=cached   load-tests/browse-cache.js
//   2. event-service with CACHE_TYPE=none:  k6 run -e LABEL=uncached load-tests/browse-cache.js
//
// "DB statements" = SQL statements event-service actually sent to Postgres, read from its
// Hibernate statistics (hibernate_statements_total{status="prepared"}) before and after.

import http from 'k6/http';
import { Counter, Rate } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const EVENT_SERVICE = __ENV.EVENT_SERVICE_URL || 'http://localhost:8081'; // for its /actuator/metrics
const RATE = Number(__ENV.RATE || 400);
const DURATION = __ENV.DURATION || '30s';
const LABEL = __ENV.LABEL || 'cached';

const dbStatements = new Counter('db_statements');
const cacheHits = new Counter('cache_hits');
const cacheMisses = new Counter('cache_misses');
const unexpectedErrors = new Rate('unexpected_errors');

export const options = {
    setupTimeout: '300s',
    scenarios: {
        browse: {
            executor: 'constant-arrival-rate',
            rate: RATE,
            timeUnit: '1s',
            duration: DURATION,
            preAllocatedVUs: 200,
            maxVUs: 1000,
        },
    },
    thresholds: { unexpected_errors: ['rate<0.01'] },
    summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
};

function metric(name, tags) {
    const query = tags.map((t) => `tag=${t}`).join('&');
    const res = http.get(`${EVENT_SERVICE}/actuator/metrics/${name}${query ? '?' + query : ''}`, { tags: { name: 'metrics' } });
    return res.status === 200 ? res.json('measurements.0.value') : 0;
}

function snapshot() {
    return {
        statements: metric('hibernate.statements', ['status:prepared']),
        hits: metric('cache.gets', ['result:hit']),
        misses: metric('cache.gets', ['result:miss']),
    };
}

export function setup() {
    const run = __ENV.RUN_ID || `${Date.now()}`;
    const tokens = [];
    const batch = [];
    for (let j = 0; j < 100; j++) {
        batch.push(['POST', `${BASE}/auth/register`,
            JSON.stringify({ username: `br${run}-${j}`, password: 'load-test-pass' }),
            { headers: { 'Content-Type': 'application/json' }, tags: { name: 'setup' } }]);
    }
    for (const res of http.batch(batch)) {
        if (res.status === 201) tokens.push(res.json('accessToken'));
    }
    return { tokens, before: snapshot() };
}

export default function (data) {
    const token = data.tokens[Math.floor(Math.random() * data.tokens.length)];
    const params = { headers: { Authorization: `Bearer ${token}` } };
    const eventId = 1 + Math.floor(Math.random() * 3);
    const r = Math.random();
    let res;
    if (r < 0.35) {
        res = http.get(`${BASE}/api/events?size=20`, Object.assign({ tags: { name: 'list' } }, params));
    } else if (r < 0.65) {
        res = http.get(`${BASE}/api/events/${eventId}`, Object.assign({ tags: { name: 'details' } }, params));
    } else if (r < 0.95) {
        res = http.get(`${BASE}/api/events/${eventId}/availability`, Object.assign({ tags: { name: 'availability' } }, params));
    } else {
        res = http.get(`${BASE}/api/events/${eventId}/seats?section=A`, Object.assign({ tags: { name: 'seatmap' } }, params));
    }
    unexpectedErrors.add(res.status !== 200);
}

export function teardown(data) {
    const after = snapshot();
    dbStatements.add(after.statements - data.before.statements);
    cacheHits.add(after.hits - data.before.hits);
    cacheMisses.add(after.misses - data.before.misses);
}

export function handleSummary(data) {
    const m = data.metrics;
    const v = (name, stat) => (m[name] && m[name].values[stat] !== undefined ? m[name].values[stat] : 0);
    // http_reqs includes setup/teardown calls; count only the browse requests.
    const browseRequests = v('unexpected_errors', 'passes') + v('unexpected_errors', 'fails');
    const statements = v('db_statements', 'count');
    const hits = v('cache_hits', 'count');
    const misses = v('cache_misses', 'count');
    const report = {
        test: 'browse-cache',
        label: LABEL,
        targetRate: RATE,
        browseRequests,
        requestsPerSecond: Math.round(v('http_reqs', 'rate')),
        latencyMs: { p50: v('http_req_duration', 'med'), p95: v('http_req_duration', 'p(95)'), p99: v('http_req_duration', 'p(99)') },
        dbStatements: statements,
        dbStatementsPerRequest: browseRequests ? statements / browseRequests : 0,
        cacheHitRatio: hits + misses ? hits / (hits + misses) : 0,
        errorRate: v('unexpected_errors', 'rate'),
    };
    const text = [
        '',
        `=== TicketFlow browse (${LABEL}) ===`,
        `requests            ${browseRequests} (~${report.requestsPerSecond} req/s)`,
        `latency p50/p95/p99 ${report.latencyMs.p50.toFixed(2)} / ${report.latencyMs.p95.toFixed(2)} / ${report.latencyMs.p99.toFixed(2)} ms`,
        `DB statements       ${statements} (${report.dbStatementsPerRequest.toFixed(3)} per request)`,
        `cache hit ratio     ${(report.cacheHitRatio * 100).toFixed(1)}%`,
        `error rate          ${(report.errorRate * 100).toFixed(3)}%`,
        '',
    ].join('\n');
    return { stdout: text, [`load-tests/results/browse-${LABEL}.json`]: JSON.stringify(report, null, 2) };
}
