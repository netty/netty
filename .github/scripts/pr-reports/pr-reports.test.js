// ----------------------------------------------------------------------------
// Copyright 2026 The Netty Project
//
// The Netty Project licenses this file to you under the Apache License,
// version 2.0 (the "License"); you may not use this file except in compliance
// with the License. You may obtain a copy of the License at:
//
//   https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
// WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
// License for the specific language governing permissions and limitations
// under the License.
// ----------------------------------------------------------------------------

// Requires Node.js 20.3+, Bash, shasum and Python 3. From this directory run npm ci --ignore-scripts && npm test.
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { promisify } from 'node:util';
import { test } from 'node:test';
import { parse } from 'yaml';
import { create as createGlob } from '@actions/glob';
import { data, Evaluator, Lexer, Parser } from '@actions/expressions';

function workflow(name) {
    return parse(readFileSync(new URL('../../workflows/' + name + '.yml', import.meta.url), 'utf8'));
}

function evaluate(expression, context, cancelled = false) {
    const status = { name: 'cancelled', minArgs: 0, maxArgs: 0, call: () => new data.BooleanData(cancelled) };
    const tokens = new Lexer(expression.replace(/^\$\{\{|\}\}$/g, '')).lex().tokens;
    const tree = new Parser(tokens, Object.keys(context), [status]).parse();
    const inputs = JSON.parse(JSON.stringify(context), data.reviver);
    const value = new Evaluator(tree, inputs, new Map([['cancelled', status]])).evaluate();
    return JSON.parse(JSON.stringify(value, data.replacer));
}

function render(template, context) {
    return template.replace(/\$\{\{([^}]+)\}\}/g, (_, expression) => evaluate(expression, context));
}

const build = workflow('ci-pr');
const reports = workflow('ci-pr-reports');
const find = reports.jobs.discover.steps.find(step => step.id === 'find');
const [recheck, download, extract, publish] = reports.jobs.tests.steps;
const AsyncFunction = (async () => {}).constructor;
const full = 'linux-x86_64-java11-boringssl';
const java25 = 'linux-x86_64-java25';
const start = '2026-01-01T10:00:00Z';
const earlier = '2026-01-01T09:00:00Z';

const clock = { now: () => Date.parse(start) };

function modules(waits) {
    const require = createRequire(import.meta.url);
    return name => name === 'node:timers/promises' ? { setTimeout: ms => waits.push(ms) } : require(name);
}

function requestHook() {
    let handler = send => send();
    return {
        wrap(name, wrapper) {
            assert.equal(name, 'request');
            handler = wrapper;
        },
        get(send, options) {
            // Like Octokit, bind the inner request to the original options.
            options.method = 'GET';
            return handler(() => send(options), options);
        }
    };
}

function job(setup, started_at = start, conclusion = 'success') {
    return { name: setup + ' build', started_at, conclusion };
}

function artifact(id, setup, attempt = 1) {
    return { id, name: 'test-results-' + attempt + '-' + setup, created_at: start };
}

function publishMatrix(result, { cancelled = false, failed = false } = {}) {
    const { discover, tests } = reports.jobs;
    assert.equal(tests.needs, 'discover');
    const steps = { [find.id]: { outputs: { result: JSON.stringify(result) } } };
    const outputs = { reports: evaluate(discover.outputs.reports, { steps }) };
    const needs = { discover: { outputs, result: failed ? 'failure' : 'success' } };
    if (!evaluate(tests.if, { needs }, cancelled)) {
        return [];
    }
    assert.ok(outputs.reports && outputs.reports !== '[]', 'cannot start a job with an empty matrix');
    return evaluate(tests.strategy.matrix.include, { needs });
}

async function check({ artifacts = [], jobs = [job(full)], attempt = 1, run = {}, failed = false,
                       later = {}, retry, checks = [], failures = [], waits = [], transport, listChecks,
                       abortSignal = AbortSignal }) {
    const workflow_run = {
        id: 42, html_url: 'https://github.com/netty/netty/actions/runs/42', head_sha: 'a'.repeat(40),
        run_started_at: start, updated_at: start, conclusion: 'success', run_attempt: attempt, ...run
    };
    function attemptInfo(number) {
        const conclusion = number in later ? later[number] : 'success';
        return { data: {
            run_attempt: number,
            run_started_at: new Date(Date.parse(start) + (number - 1) * 3600000).toISOString(),
            status: conclusion === null ? 'in_progress' : 'completed',
            conclusion: conclusion ?? null
        } };
    }
    const actions = {
        listWorkflowRunArtifacts: artifacts,
        listJobsForWorkflowRunAttempt: jobs,
        async getWorkflowRunAttempt({ run_id, attempt_number }) {
            assert.equal(run_id, workflow_run.id);
            assert.ok(attempt_number > attempt);
            return attemptInfo(attempt_number);
        },
        async getWorkflowRun({ run_id }) {
            assert.equal(run_id, workflow_run.id);
            return attemptInfo(Math.max(...Object.keys(later).map(Number)));
        }
    };
    const hook = requestHook();
    const github = {
        hook,
        rest: { actions, checks: { listForRef: checks } },
        async paginate(items, options) {
            if (items === checks) {
                assert.equal(options.ref, workflow_run.head_sha);
                assert.equal(options.filter, 'all');
                assert.equal(options.status, 'completed');
                return hook.get(listChecks ?? (async () => {
                    if (failures.length) {
                        throw failures.shift();
                    }
                    return checks;
                }), { request: { fetch: transport } });
            }
            assert.equal(options.run_id, workflow_run.id);
            if (items === jobs) {
                assert.ok(!retry);
                assert.equal(options.attempt_number, attempt);
            }
            return items;
        }
    };
    const errors = [];
    const step = retry ? recheck : find;
    const execute = new AsyncFunction('context', 'github', 'core', 'process', 'require', 'Date', 'AbortSignal',
        step.with.script);
    const context = {
        github: { run_attempt: retry ? '2' : '1' }, matrix: retry, steps: { recheck: { outputs: {} } }
    };
    assert.equal(evaluate(recheck.if, context), Boolean(retry));
    const env = {};
    for (const [key, value] of Object.entries(step.env || {})) {
        env[key] = render(value, context);
    }
    const core = { setFailed: e => errors.push(e) };
    const result = await execute({ payload: { workflow_run } }, github, core, { env }, modules(waits), clock, abortSignal);
    assert.equal(errors.length, failed ? 1 : 0, JSON.stringify(errors));
    if (retry) {
        if (failed) {
            assert.match(errors[0], /Missing test results/);
        }
        context.steps.recheck.outputs.result = JSON.stringify(result);
    }
    const allowed = evaluate(download.if, context);
    assert.equal(evaluate(extract.if, context), allowed);
    assert.equal(evaluate(publish.if, context), allowed);
    if (retry) {
        return allowed;
    }
    assert.ok(allowed);
    return publishMatrix(result, { failed });
}

test('discovery and publish retries recover from transient API failures with a bounded delay', async () => {
    const artifacts = [artifact(1, full)];
    const [report] = await check({ artifacts });
    for (const retry of [undefined, report]) {
        const waits = [];
        const failures = [{ status: 503 }, { status: 502 }];
        assert.deepEqual(await check({ artifacts, retry, failures, waits }), retry ? true : [report]);
        assert.deepEqual(waits, [1000, 2000]);

        const busy = { status: 429, response: { headers: { 'retry-after': '5' } } };
        waits.length = 0;
        await check({ artifacts, retry, failures: [busy, { status: 429 }], waits });
        assert.deepEqual(waits, [5000, 60000]);
    }
});

test('discovery and publish retries give each API request a fresh deadline', async () => {
    const artifacts = [artifact(1, full)];
    const [report] = await check({ artifacts });
    for (const retry of [undefined, report]) {
        const waits = [];
        const deadlines = [];
        let controller;
        const abortSignal = {
            timeout(ms) {
                deadlines.push(ms);
                controller = new AbortController();
                return controller.signal;
            }
        };
        async function listChecks({ request }) {
            assert.ok(request.signal);
            assert.equal(request.signal, controller.signal);
            assert.equal(request.signal.aborted, false);
            if (deadlines.length < 3) {
                controller.abort(new DOMException('Timed out', 'TimeoutError'));
                request.signal.throwIfAborted();
            }
            return [];
        }
        const result = await check({ artifacts, retry, waits, abortSignal, listChecks });
        assert.deepEqual(result, retry ? true : [report]);
        assert.deepEqual(deadlines, [30000, 30000, 30000]);
        assert.deepEqual(waits, [1000, 2000]);
    }
});

test('rate limits use the later of Retry-After and the primary reset time', async () => {
    const artifacts = [artifact(1, full)];
    const [report] = await check({ artifacts });
    const now = clock.now() / 1000;
    for (const retry of [undefined, report]) {
        for (const status of [403, 429]) {
            const busy = headers => ({ status, response: { headers } });
            const exhausted = { 'x-ratelimit-remaining': '0', 'x-ratelimit-reset': String(now + 12) };
            const waits = [];
            await check({ artifacts, retry, waits, failures: [busy(exhausted)] });
            await check({ artifacts, retry, waits, failures: [busy({ ...exhausted, 'retry-after': '5' })] });
            await check({ artifacts, retry, waits, failures: [busy({ ...exhausted, 'retry-after': '20' })] });
            await check({ artifacts, retry, waits, failures: [busy({ 'retry-after': '3' }), busy({ 'retry-after': '3' })] });
            assert.deepEqual(waits, [12000, 12000, 20000, 3000, 6000]);

            for (const headers of [
                { ...exhausted, 'x-ratelimit-reset': String(now + 900), 'retry-after': '1' },
                { ...exhausted, 'x-ratelimit-reset': 'unknown' },
                { 'x-ratelimit-remaining': '0' }, { 'retry-after': '' }, { 'retry-after': '-1' }
            ]) {
                await assert.rejects(check({ artifacts, retry, failures: [busy(headers)] }), { status });
            }
        }
    }
});

test('secondary limits without timing hints wait one minute and stop on a repeated limit', async () => {
    for (const error of [{ status: 429 }, {
        status: 403, response: { data: { message: 'You have exceeded a secondary rate limit.' } }
    }]) {
        const waits = [];
        const failures = [error, error, error];
        await assert.rejects(check({ artifacts: [artifact(1, full)], failures, waits }), { status: error.status });
        assert.deepEqual(waits, [60000]);
        assert.equal(failures.length, 1);
    }
});

test('API errors stop discovery and publish retries on denial or exhaustion', async () => {
    const artifacts = [artifact(1, full)];
    const [report] = await check({ artifacts });
    for (const retry of [undefined, report]) {
        const slow = { status: 503, response: { headers: { 'retry-after': '61' } } };
        await assert.rejects(check({ artifacts, retry, failures: [slow] }), { status: 503 });
        for (const status of [403, 404, 503]) {
            const failures = Array(4).fill({ status });
            await assert.rejects(check({ artifacts, retry, failures }), { status });
            assert.equal(failures.length, status === 503 ? 1 : 3);
        }
    }
});

test('the publish job skips cancellation and empty results but accepts partial output after failure', async () => {
    const github = { event: { workflow_run: { conclusion: 'cancelled' } } };
    assert.equal(evaluate(reports.jobs.discover.if, { github }), false);
    github.event.workflow_run.conclusion = 'failure';
    assert.equal(evaluate(reports.jobs.discover.if, { github }), true);
    assert.deepEqual(publishMatrix(undefined), []);
    assert.deepEqual(publishMatrix([]), []);
    assert.deepEqual(publishMatrix([{ setup: full, id: 1 }], { cancelled: true }), []);
    assert.deepEqual(await check({ artifacts: [artifact(2, java25)], failed: true }), [{ setup: java25, id: 2 }]);
});

test('discovery selects the actual upload from every Build PR setup on each attempt', async () => {
    const artifacts = [];
    for (const attempt of [1, 2]) {
        const expected = [];
        const started = attempt === 1 ? earlier : start;
        const jobs = [];
        for (const name of ['build-pr', 'build-pr-windows', 'build-pr-macos']) {
            const producer = build.jobs[name];
            const upload = producer.steps.find(step => step.name === 'Upload Test Results');
            for (const matrix of producer.strategy?.matrix.include ?? [{}]) {
                const setup = matrix.setup ?? producer.name;
                jobs.push({ name: render(producer.name, { matrix }), started_at: started, conclusion: 'success' });
                const id = artifacts.length + 1;
                const label = render(upload.with.name, { github: { run_attempt: String(attempt) }, matrix });
                assert.equal(label, 'test-results-' + setup);
                artifacts.push({ id, name: label, created_at: started });
                expected.push({ setup, id });
            }
        }
        const reports = await check({ artifacts, attempt, jobs, run: { run_started_at: started } });
        assert.deepEqual(reports.filter(r => r.required).map(r => r.setup), [full]);
        assert.deepEqual(reports.map(({ setup, id }) => ({ setup, id })), expected);
    }
});

test('a later upload supersedes only its own setup', async () => {
    const artifacts = [artifact(1, full), artifact(2, java25)];
    const original = await check({ artifacts });
    artifacts.push(artifact(3, java25, 2));
    assert.deepEqual(original, [{ setup: full, id: 1, required: true }, { setup: java25, id: 2 }]);
    assert.deepEqual(await check({ artifacts }), [{ setup: full, id: 1, required: true }]);
    const jobs = [job(full, earlier), job(java25)];
    assert.deepEqual(await check({ artifacts, jobs, attempt: 2 }), [{ setup: java25, id: 3 }]);
    assert.deepEqual(await check({ artifacts, jobs: [job('verify-pr')], attempt: 3 }), []);
});

test('distinct Build PR runs on the same commit keep independent queues and identify their source', () => {
    function source(id, run_attempt) {
        const workflow_run = {
            id, run_attempt, head_sha: 'a'.repeat(40), html_url: 'https://github.com/netty/netty/actions/runs/' + id
        };
        const github = { workflow: reports.name, event: { workflow_run } };
        const context = { github, matrix: { setup: full } };
        assert.equal(evaluate(publish.with.commit, context), workflow_run.head_sha);
        assert.equal(render(publish.with.check_name, context), full + ' test reports');
        assert.ok(render(publish.with.custom_summary, context)
            .includes('https://github.com/netty/netty/actions/runs/' + id + '/attempts/' + run_attempt));
        return render(reports.concurrency.group, context);
    }

    assert.equal(reports.concurrency.queue, 'max');
    assert.equal(source(42, 1), source(42, 2));
    assert.notEqual(source(42, 1), source(43, 1));
});

test('a successful full rerun needs its own live report, even when another job fails', async () => {
    const artifacts = [
        artifact(1, full), { ...artifact(2, full, 2), expired: true }, artifact(3, full, 3), artifact(4, java25, 2)
    ];
    const run = { conclusion: 'failure' };
    assert.deepEqual(await check({ artifacts, attempt: 2, run, failed: true }), [{ setup: java25, id: 4 }]);
    assert.deepEqual(await check({ jobs: [job(full, start, 'failure')], run }), []);
});

test('optional Java 25 results cannot replace a missing or renamed full job on 4.x', async () => {
    for (const jobs of [[job(java25)], [job('renamed'), job(java25)], [job(full), job(java25)]]) {
        for (const upload of [artifact(1, java25), { id: 1, name: 'test-results-' + java25, created_at: start }]) {
            const result = await check({ artifacts: [upload], jobs, failed: true });
            assert.deepEqual(result, [{ setup: java25, id: 1 }]);
        }
    }
});

test('5.0 requires Java 25 even for a fork without a base ref', async () => {
    const jobs = [job(java25), job(java25 + '-unsafe-buffer')];
    await check({ jobs, failed: true });
    const artifacts = [{ id: 1, name: 'test-results-' + java25, created_at: start }];
    assert.deepEqual(await check({ jobs, artifacts }), [{ setup: java25, id: 1, required: true }]);
    const run = { pull_requests: [{ base: { ref: '5.0' } }] };
    await check({ jobs: [job(java25)], attempt: 2, run, failed: true });
});

test('legacy timestamps are only used for builds without numbered uploads', async () => {
    const legacy = { name: 'test-results-' + full, created_at: start, id: 1 };
    const stale = { ...legacy, id: 2, created_at: earlier };
    assert.deepEqual(await check({ artifacts: [legacy, stale] }), [{ setup: full, id: 1, required: true }]);
    const artifacts = [legacy, artifact(3, java25)];
    assert.deepEqual(await check({ artifacts, failed: true }), [{ setup: java25, id: 3 }]);
});

test('a later report never satisfies a missing upload in a delayed first attempt', async () => {
    const artifacts = [artifact(1, full, 2), artifact(2, java25), artifact(3, java25, 2)];
    assert.deepEqual(await check({ artifacts, failed: true }), []);
});

test('retrying one publish job rechecks the cached ID without rerunning discovery', async () => {
    const artifacts = [artifact(1, full), artifact(2, java25)];
    const [unchanged, retry] = await check({ artifacts });
    artifacts.push(artifact(3, java25, 2));
    const later = { 2: 'failure' };
    assert.equal(await check({ artifacts, later, retry }), false);
    assert.equal(await check({ artifacts, later, retry: unchanged }), true);
    assert.equal(await check({ artifacts: [], retry }), false);
});

test('deleting a later ZIP cannot revive an earlier check on discovery or a single retry', async () => {
    function published(setup, id, run_attempt) {
        const workflow_run = { id, run_attempt, html_url: 'https://github.com/netty/netty/actions/runs/' + id };
        const context = { github: { event: { workflow_run } }, matrix: { setup } };
        return {
            name: render(publish.with.check_name, context), status: 'completed', conclusion: 'failure',
            output: { summary: render(publish.with.custom_summary, context) }
        };
    }
    assert.equal(reports.permissions.checks, 'read');
    const artifacts = [artifact(1, full), artifact(2, java25)];
    const [required, optional] = await check({ artifacts });
    const checks = [published(full, 43, 3), published(full, 42, 1), published(java25, 42, 2)];
    assert.deepEqual(await check({ artifacts, checks }), [required]);
    assert.equal(await check({ artifacts, checks, retry: optional }), false);
    assert.equal(await check({ artifacts, checks, retry: required }), true);
    checks.push(published(full, 42, 10));
    assert.deepEqual(await check({ artifacts, checks }), []);
    assert.equal(await check({ artifacts, checks, retry: required }), false);
    assert.equal(await check({ artifacts: [], checks, retry: required }), false);
});

test('a single retry fails for a lost required report unless a completed attempt replaced it', async () => {
    for (const setup of [full, java25]) {
        const run = { pull_requests: [{ base: { ref: setup === full ? '4.2' : '5.0' } }] };
        const original = artifact(1, setup);
        const [retry] = await check({ artifacts: [original], jobs: [job(setup)], run });
        const next = artifact(2, setup, 2);
        for (const artifacts of [[], [{ ...original, expired: true }], [artifact(3, 'linux-x86_64-java17')]]) {
            assert.equal(await check({ artifacts, run, retry, failed: true }), false);
        }
        // A completed run without a conclusion is not evidence of a replacement.
        for (const conclusion of [null, undefined, 'cancelled', 'failure', 'success']) {
            const failed = !conclusion || conclusion === 'cancelled';
            assert.equal(await check({ artifacts: [next], run, retry, later: { 2: conclusion }, failed }), false);
        }
    }
});

test('running and cancelled uploads preserve the last report in discovery and on retry', async () => {
    const artifacts = [artifact(1, full), artifact(2, full, 2)];
    const retry = { setup: full, id: 1, required: true };
    for (const conclusion of [null, 'cancelled']) {
        const later = { 2: conclusion };
        assert.deepEqual(await check({ artifacts, later }), [retry]);
        assert.equal(await check({ artifacts, later, retry }), true);
    }
});

test('a cancelled third attempt does not hide a completed second attempt', async () => {
    const artifacts = [artifact(3, full, 3), artifact(2, full, 2), artifact(1, full)];
    const later = { 2: 'failure', 3: 'cancelled' };
    assert.deepEqual(await check({ artifacts, later }), []);
    assert.equal(await check({ artifacts, later, retry: { setup: full, id: 1, required: true } }), false);
    assert.deepEqual(await check({ artifacts, later, attempt: 2 }), [{ setup: full, id: 2, required: true }]);
});

test('legacy uploads are matched to the attempt that started before each upload', async () => {
    const name = 'test-results-' + full;
    const artifacts = [
        { id: 1, name, created_at: start },
        { id: 2, name, created_at: '2026-01-01T11:10:00Z' },
        { id: 3, name, created_at: '2026-01-01T12:10:00Z' }
    ];
    const retry = { setup: full, id: 1, required: true };
    const later = { 2: 'cancelled', 3: null };
    assert.deepEqual(await check({ artifacts, later }), [retry]);
    assert.equal(await check({ artifacts, later, retry }), true);
    later[2] = 'failure';
    assert.deepEqual(await check({ artifacts, later }), []);
    assert.equal(await check({ artifacts, later, retry }), false);
});

test('all producers preserve the module and Surefire directory in the archive', async t => {
    const dir = mkdtempSync(join(tmpdir(), 'pr-uploads-'));
    t.after(() => rmSync(dir, { recursive: true, force: true }));
    const checkout = join(dir, 'netty');
    const reports = join(checkout, 'common', 'target', 'surefire-reports');
    mkdirSync(reports, { recursive: true });
    const file = join(reports, 'TEST-sample.xml');
    writeFileSync(file, '<testsuite/>');
    writeFileSync(join(reports, 'other.xml'), '<testsuite/>');
    for (const name of ['build-pr', 'build-pr-windows', 'build-pr-macos']) {
        const upload = build.jobs[name].steps.find(step => step.name === 'Upload Test Results');
        const workspace = name === 'build-pr' ? dir : checkout;
        const glob = await createGlob(join(workspace, upload.with.path));
        assert.deepEqual(await glob.glob(), [file]);
        assert.deepEqual(glob.getSearchPaths(), [checkout]);
    }
});

async function downloadReport(dir, matrix, downloadArtifact, { waits = [], timers = globalThis, transport = fetch } = {}) {
    const execute = new AsyncFunction('context', 'github', 'core', 'process', 'require', 'Date',
        'setTimeout', 'clearTimeout', 'AbortSignal', download.with.script);
    const env = { RUNNER_TEMP: dir, ARTIFACT_ID: render(download.env.ARTIFACT_ID, { matrix }) };
    const hook = requestHook();
    const github = {
        hook,
        rest: { actions: {
            downloadArtifact: options => hook.get(downloadArtifact, {
                ...options, request: { ...options.request, fetch: transport }
            })
        } }
    };
    const core = { setFailed: message => assert.fail(message) };
    await execute({ repo: { owner: 'netty', repo: 'netty' } }, github, core, { env }, modules(waits), clock,
        timers.setTimeout, timers.clearTimeout, timers.AbortSignal);
}

test('a broken error body cannot turn a rate limit or permission denial into a fast retry', async () => {
    const artifacts = [artifact(1, full)];
    const [report] = await check({ artifacts });
    for (const [status, headers, expected] of [
        [429, { 'retry-after': '120' }, []],
        [429, { 'retry-after': '4' }, [4000, 8000]],
        [403, { 'x-ratelimit-remaining': '0', 'x-ratelimit-reset': String(clock.now() / 1000 + 5) }, [5000, 10000]],
        [403, {}, []],
        [404, {}, []]
    ]) {
        for (const step of [find, recheck, download]) {
            const waits = [];
            let calls = 0;
            const send = async () => {
                calls++;
                return new Response('{"message":', { status, headers: { 'content-type': 'application/json', ...headers } });
            };
            // The pinned Octokit turns a JSON parse failure into a 500 without response headers.
            async function broken({ request }) {
                const response = await request.fetch('https://example.invalid');
                await response.json().catch(() => { throw { status: 500 }; });
            }
            if (step === download) {
                await assert.rejects(downloadReport(tmpdir(), report, broken, { waits, transport: send }),
                    { message: 'Download of artifact 1 failed (' + status + ')' });
            } else {
                await assert.rejects(check({ artifacts, retry: step === recheck ? report : undefined,
                    waits, transport: send, listChecks: broken }), { status });
            }
            assert.deepEqual(waits, expected);
            assert.equal(calls, expected.length + 1);
        }
    }
});

test('each ZIP retry has fresh deadlines for headers and the full transfer', async t => {
    const dir = mkdtempSync(join(tmpdir(), 'pr-timeouts-'));
    t.after(() => rmSync(dir, { recursive: true, force: true }));
    const deadlines = [];
    let headerTimer, transfer;
    const timers = {
        setTimeout(abort, ms) {
            deadlines.push(ms);
            headerTimer = abort;
            return abort;
        },
        clearTimeout(timer) {
            assert.equal(timer, headerTimer);
            headerTimer = undefined;
        },
        AbortSignal: {
            any: AbortSignal.any,
            timeout(ms) {
                deadlines.push(ms);
                transfer = new AbortController();
                return transfer.signal;
            }
        }
    };
    const waits = [];
    const signals = [];
    await downloadReport(dir, { id: 123 }, async ({ request: { signal } }) => {
        signals.push(signal);
        assert.equal(signal.aborted, false);
        if (signals.length === 1) {
            headerTimer();
            signal.throwIfAborted();
        }
        if (signals.length === 2) {
            return { data: new ReadableStream({
                pull(controller) {
                    assert.equal(headerTimer, undefined);
                    transfer.abort();
                    controller.close();
                }
            }, { highWaterMark: 0 }) };
        }
        return { data: new Response('complete').body };
    }, { waits, timers });
    assert.equal(headerTimer, undefined);
    assert.deepEqual(deadlines, [15000, 90000, 15000, 90000, 15000, 90000]);
    assert.deepEqual(signals.map(signal => signal.aborted), [true, true, false]);
    assert.deepEqual(waits, [1000, 2000]);
    assert.equal(readFileSync(join(dir, 'results.zip'), 'utf8'), 'complete');
});

test('ZIP requests respect rate limits and do not retry permanent failures or expose redirect URLs', async () => {
    assert.equal(download.uses, find.uses);
    assert.equal(download['timeout-minutes'], 7);
    for (const [status, headers, expected] of [
        [403, {}, []],
        [403, { 'x-ratelimit-remaining': '1', 'x-ratelimit-reset': String(clock.now() / 1000 + 5) }, []],
        [404, {}, []],
        [429, {}, [60000]],
        [429, { 'x-ratelimit-remaining': '0', 'x-ratelimit-reset': String(clock.now() / 1000 + 900) }, []],
        [403, { 'retry-after': '5' }, [5000, 10000]],
        [503, {}, [1000, 2000]]
    ]) {
        const waits = [];
        let calls = 0;
        await assert.rejects(downloadReport(tmpdir(), { id: 123 }, async () => {
            calls++;
            throw { status, response: { headers, url: 'https://example.com/signed' } };
        }, { waits }), { message: 'Download of artifact 123 failed (' + status + ')' });
        assert.deepEqual(waits, expected);
        assert.equal(calls, expected.length + 1);
    }
});

test('the publisher finds the selected Surefire XML after a later upload with the same name', async t => {
    const dir = mkdtempSync(join(tmpdir(), 'pr-reports-'));
    t.after(() => rmSync(dir, { recursive: true, force: true }));
    const execute = promisify(execFile);
    const reportDir = join(dir, 'common', 'target', 'surefire-reports');
    mkdirSync(reportDir, { recursive: true });
    const file = join(reportDir, 'TEST-sample.xml');
    const xml = '<testsuite name="first"><testcase classname="Sample" name="test"/></testsuite>';
    writeFileSync(file, xml);
    await execute('python3', ['-m', 'zipfile', '-c', 'first.zip', 'common'], { cwd: dir });
    rmSync(join(dir, 'common'), { recursive: true });

    const requests = [];
    const store = createServer((req, res) => {
        requests.push([req.url, req.headers.authorization]);
        if (req.url === '/first.zip?attempt=1') {
            // End the first transfer early. Reopen the artifact ID and overwrite the partial ZIP.
            res.writeHead(200, { 'Content-Length': 1024, Connection: 'close' });
            res.end('partial');
        } else if (req.url === '/first.zip?attempt=2') {
            res.end(readFileSync(join(dir, 'first.zip')));
        } else {
            res.writeHead(404).end();
        }
    });
    let redirects = 0;
    const server = createServer((req, res) => {
        requests.push([req.url, req.headers.authorization]);
        const location = 'http://127.0.0.1:' + store.address().port + '/first.zip?attempt=' + ++redirects;
        res.writeHead(302, { Location: location }).end();
    });
    for (const listener of [store, server]) {
        await new Promise(resolve => listener.listen(0, '127.0.0.1', resolve));
        t.after(() => listener.close());
    }
    const name = 'test-results-' + full;
    const digest = 'sha256:' + createHash('sha256').update(readFileSync(join(dir, 'first.zip'))).digest('hex');
    const artifacts = [
        { id: 123, name, created_at: start, digest },
        { id: 456, name, created_at: '2026-01-01T11:10:00Z' }
    ];
    const [matrix] = await check({ artifacts, later: { 2: 'cancelled' } });
    assert.equal(matrix.digest, digest);
    const waits = [];
    await downloadReport(dir, matrix, async ({ owner, repo, artifact_id, archive_format, request }) => {
        assert.equal(request.parseSuccessResponseBody, false);
        assert.ok(request.signal instanceof AbortSignal);
        const path = '/repos/' + owner + '/' + repo + '/actions/artifacts/' + artifact_id + '/' + archive_format;
        const response = await request.fetch('http://127.0.0.1:' + server.address().port + path, {
            signal: request.signal, headers: { authorization: 'Bearer fixture' }
        });
        return { data: response.body };
    }, { waits });
    const path = '/repos/netty/netty/actions/artifacts/123/zip';
    assert.deepEqual(requests, [
        [path, 'Bearer fixture'], ['/first.zip?attempt=1', undefined],
        [path, 'Bearer fixture'], ['/first.zip?attempt=2', undefined]
    ]);
    assert.deepEqual(waits, [1000]);
    const env = { PATH: process.env.PATH, RUNNER_TEMP: dir, DIGEST: evaluate(extract.env.DIGEST, { matrix }) };
    await execute('bash', ['-e', '-c', extract.run], { cwd: dir, env });
    writeFileSync(join(dir, 'TEST-outside.xml'), '<testsuite/>');
    writeFileSync(join(reportDir, 'other.xml'), '<testsuite/>');
    const glob = await createGlob(join(dir, publish.with.report_paths), { followSymbolicLinks: false });
    assert.deepEqual(await glob.glob(), [file]);
    assert.equal(readFileSync(file, 'utf8'), xml);
    rmSync(file);
    env.DIGEST = 'sha256:' + '0'.repeat(64);
    await assert.rejects(execute('bash', ['-e', '-c', extract.run], { cwd: dir, env }));
    assert.throws(() => readFileSync(file), { code: 'ENOENT' });
});
