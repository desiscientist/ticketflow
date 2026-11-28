// Flash sale: a crowd arrives at once and fights over the same seats.
//
//   k6 run load-tests/flash-sale.js
//   k6 run -e PEAK_VUS=2000 -e USERS=2000 load-tests/flash-sale.js
//
// Each virtual user (VU) is a distinct logged-in user (rate limits are per user). An
// iteration = look at availability, then try to hold 1-2 seats, then "think" for ~1 s.
// 70% of attempts target the same HOT_SEATS front-row seats, so contention is extreme.
//
// Expected outcomes are NOT errors: 201 (got the seats), 409 (someone was faster),
// 429 (rate limited). Errors = 5xx, timeouts, connection failures.

import http from 'k6/http';
import { sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

const BASE = __ENV.BASE_URL || 'http://localhost:8080';
const EVENT_ID = Number(__ENV.EVENT_ID || 1);
const USERS = Number(__ENV.USERS || 1000);
const PEAK_VUS = Number(__ENV.PEAK_VUS || 1000);
const HOT_SEATS = Number(__ENV.HOT_SEATS || 200);
const HOLD_SECONDS = Number(__ENV.HOLD_SECONDS || 40);

const holdsCreated = new Counter('holds_created');
const holdsConflict = new Counter('holds_conflict');
const holdsRateLimited = new Counter('holds_rate_limited');
const holdLatency = new Trend('hold_latency', true);
const unexpectedErrors = new Rate('unexpected_errors');

http.setResponseCallback(http.expectedStatuses(200, 201, 409, 429));

export const options = {
    setupTimeout: '600s',
    scenarios: {
        flash_sale: {
            executor: 'ramping-vus',
            startVUs: 0,
            stages: [
                { duration: '10s', target: PEAK_VUS },           // doors open
                { duration: `${HOLD_SECONDS}s`, target: PEAK_VUS }, // sustained rush
                { duration: '10s', target: 0 },
            ],
            gracefulRampDown: '10s',
        },
    },
    thresholds: {
        unexpected_errors: ['rate<0.01'],
        hold_latency: ['p(99)<2000'],
    },
    summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
    const run = __ENV.RUN_ID || `${Date.now()}`;
    const tokens = [];
    for (let i = 0; i < USERS; i += 50) {
        const batch = [];
        for (let j = i; j < Math.min(i + 50, USERS); j++) {
            batch.push(['POST', `${BASE}/auth/register`,
                JSON.stringify({ username: `lt${run}-${j}`, password: 'load-test-pass' }),
                { headers: { 'Content-Type': 'application/json' }, tags: { name: 'setup' } }]);
        }
        for (const res of http.batch(batch)) {
            if (res.status === 201) {
                tokens.push(res.json('accessToken'));
            }
        }
    }
    if (tokens.length === 0) {
        throw new Error(`Could not register any users at ${BASE}`);
    }
    const seats = http.get(`${BASE}/api/events/${EVENT_ID}/seats`,
        { headers: { Authorization: `Bearer ${tokens[0]}` }, tags: { name: 'setup' } }).json('seats');
    return { tokens, seatIds: seats.map((s) => s.seatId) };
}

function pickSeats(seatIds) {
    const count = Math.random() < 0.7 ? 1 : 2;
    const hot = Math.random() < 0.7;
    const range = hot ? Math.min(HOT_SEATS, seatIds.length) : seatIds.length;
    const start = Math.floor(Math.random() * (range - count));
    return seatIds.slice(start, start + count);
}

export default function (data) {
    const token = data.tokens[(__VU - 1) % data.tokens.length];
    const params = { headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' } };

    const availability = http.get(`${BASE}/api/events/${EVENT_ID}/availability`,
        Object.assign({ tags: { name: 'availability' } }, params));
    unexpectedErrors.add(availability.status === 0 || availability.status >= 500);

    const hold = http.post(`${BASE}/api/bookings`,
        JSON.stringify({ eventId: EVENT_ID, seatIds: pickSeats(data.seatIds) }),
        Object.assign({ tags: { name: 'hold' } }, params));
    holdLatency.add(hold.timings.duration);
    if (hold.status === 201) holdsCreated.add(1);
    else if (hold.status === 409) holdsConflict.add(1);
    else if (hold.status === 429) holdsRateLimited.add(1);
    unexpectedErrors.add(![201, 409, 429].includes(hold.status));

    sleep(0.5 + Math.random()); // human think time
}

export function handleSummary(data) {
    const m = data.metrics;
    const v = (name, stat) => (m[name] && m[name].values[stat] !== undefined ? m[name].values[stat] : 0);
    const seconds = data.state.testRunDurationMs / 1000;
    const report = {
        test: 'flash-sale',
        peakConcurrentUsers: v('vus_max', 'max'),
        durationSeconds: Math.round(seconds),
        requests: v('http_reqs', 'count'),
        requestsPerSecond: Math.round(v('http_reqs', 'rate')),
        allRequestsLatencyMs: { p50: v('http_req_duration', 'med'), p95: v('http_req_duration', 'p(95)'), p99: v('http_req_duration', 'p(99)') },
        holdLatencyMs: { p50: v('hold_latency', 'med'), p95: v('hold_latency', 'p(95)'), p99: v('hold_latency', 'p(99)') },
        holdAttempts: v('holds_created', 'count') + v('holds_conflict', 'count') + v('holds_rate_limited', 'count'),
        holdsCreated: v('holds_created', 'count'),
        holdsRejectedSeatTaken: v('holds_conflict', 'count'),
        holdsRateLimited: v('holds_rate_limited', 'count'),
        errorRate: v('unexpected_errors', 'rate'),
    };
    const fmt = (x) => (typeof x === 'number' ? Math.round(x * 100) / 100 : x);
    const lines = [
        '',
        '=== TicketFlow flash sale ===',
        `peak concurrent users     ${report.peakConcurrentUsers}`,
        `requests                  ${report.requests} in ${report.durationSeconds}s = ${report.requestsPerSecond} req/s`,
        `latency (all)  p50/p95/p99 ${fmt(report.allRequestsLatencyMs.p50)} / ${fmt(report.allRequestsLatencyMs.p95)} / ${fmt(report.allRequestsLatencyMs.p99)} ms`,
        `latency (hold) p50/p95/p99 ${fmt(report.holdLatencyMs.p50)} / ${fmt(report.holdLatencyMs.p95)} / ${fmt(report.holdLatencyMs.p99)} ms`,
        `hold attempts             ${report.holdAttempts}: ${report.holdsCreated} held, ${report.holdsRejectedSeatTaken} seat taken (409), ${report.holdsRateLimited} rate limited (429)`,
        `error rate (5xx/timeouts) ${(report.errorRate * 100).toFixed(3)}%`,
        '',
    ];
    return {
        stdout: lines.join('\n'),
        'load-tests/results/flash-sale.json': JSON.stringify(report, null, 2),
    };
}
