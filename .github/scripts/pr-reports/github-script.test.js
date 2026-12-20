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

// Run npm ci --ignore-scripts && npm run test:integration with Git and Node.js 24+.
// The test fetches the action commit from the workflow and runs the action with a fixture token against local servers.
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { promisify } from 'node:util';
import { parse } from 'yaml';

const execute = promisify(execFile);
const workflow = new URL('../../workflows/ci-pr-reports.yml', import.meta.url);
const { discover, tests } = parse(readFileSync(workflow, 'utf8')).jobs;
const [find] = discover.steps;
const [recheck, download] = tests.steps;

async function checkout(dir) {
    assert.equal(recheck.uses, find.uses);
    assert.equal(download.uses, find.uses);
    assert.match(find.uses, /^actions\/github-script@[0-9a-f]{40}$/);
    const sha = find.uses.split('@')[1];
    const git = (...args) => execute('git', args, { cwd: dir, timeout: 60000 });
    await git('init', '--quiet');
    await git('fetch', '--depth=1', '--no-tags', 'https://github.com/actions/github-script.git', sha);
    await git('checkout', '--detach', sha);
    return parse(readFileSync(join(dir, 'action.yml'), 'utf8'));
}

async function listen(t, handler) {
    const server = createServer(handler);
    await new Promise((resolve, reject) => server.on('error', reject).listen(0, '127.0.0.1', resolve));
    t.after(() => server.close());
    return 'http://127.0.0.1:' + server.address().port;
}

function truncated(res, seconds) {
    res.writeHead(429, {
        'Content-Type': 'application/json', 'Content-Length': 200, Connection: 'close', 'Retry-After': seconds
    });
    res.end('{"message":"cut');
}

test('PR Reports with the pinned github-script action', async t => {
    const dir = mkdtempSync(join(tmpdir(), 'pr-github-script-'));
    t.after(() => rmSync(dir, { recursive: true, force: true }));
    const { runs, inputs } = await checkout(dir);
    t.diagnostic(find.uses);
    assert.ok(Number(process.versions.node.split('.')[0]) >= Number(runs.using.replace('node', '')),
        'Use at least the Node.js version declared by github-script');
    const event = join(dir, 'event.json');
    const runUrl = 'https://github.com/netty/netty/actions/runs/42';
    const sha = 'a'.repeat(40);
    const start = '2026-01-01T10:00:00Z';
    const workflow_run = {
        id: 42, run_attempt: 1, html_url: runUrl, head_sha: sha, run_started_at: start,
        updated_at: '2026-01-01T10:30:00Z', conclusion: 'success'
    };
    writeFileSync(event, JSON.stringify({ workflow_run }));
    const build = '/repos/netty/netty/actions/runs/42';
    const artifacts = build + '/artifacts';
    const zip = '/repos/netty/netty/actions/artifacts/123/zip';

    async function run(step, env, api, timeout = 20000) {
        const input = {
            ...Object.fromEntries(Object.entries(inputs).map(([key, value]) => [key, value.default ?? ''])),
            'github-token': 'fixture', debug: 'false', ...step.with
        };
        return execute(process.execPath, [join(dir, runs.main)], {
            cwd: dir, timeout,
            env: {
                GITHUB_API_URL: api, GITHUB_REPOSITORY: 'netty/netty', GITHUB_EVENT_PATH: event, RUNNER_TEMP: dir,
                ...Object.fromEntries(Object.entries(input).map(([key, value]) => ['INPUT_' + key.toUpperCase(), value])),
                ...env
            }
        });
    }

    const setup = 'linux-x86_64-java11-boringssl';
    const checks = '/repos/netty/netty/commits/' + sha + '/check-runs';
    const listing = JSON.stringify({
        total_count: 1, artifacts: [{ id: 123, name: 'test-results-' + setup, created_at: start }]
    });

    async function select(api, step, env = {}, timeout) {
        const output = join(dir, 'output');
        writeFileSync(output, '');
        await run(step, { ...env, GITHUB_OUTPUT: output }, api, timeout);
        const result = readFileSync(output, 'utf8').match(/^result<<([^\r\n]+)\r?\n(.+)\r?\n\1$/m);
        assert.ok(result);
        return JSON.parse(result[2]);
    }

    await t.test('a stalled artifact response times out and the publish retry recovers', async t => {
        const calls = [];
        const api = await listen(t, (req, res) => {
            const path = req.url.split('?')[0];
            calls.push(path);
            res.setHeader('Content-Type', 'application/json');
            if (path === artifacts) {
                if (calls.length === 1) {
                    res.once('close', () => calls.push('closed'));
                    res.write('{"total_count":1,"artifacts":[');
                    return;
                }
                return res.end(listing);
            }
            res.end(JSON.stringify({ total_count: 0, check_runs: [] }));
        });
        const env = { RECHECK_REPORT: JSON.stringify({ setup, id: 123, required: true }) };
        // Allow the real 30-second API deadline and the subsequent retry to finish.
        assert.equal(await select(api, recheck, env, 60000), true);
        assert.deepEqual(calls, [artifacts, 'closed', artifacts, checks]);
    });

    await t.test('a check on page two still supersedes an older report after ZIP deletion', async t => {
        const pages = [];
        let superseded = false;
        const api = await listen(t, (req, res) => {
            const url = new URL(req.url, api);
            res.setHeader('Content-Type', 'application/json');
            if (url.pathname === artifacts) {
                return res.end(listing);
            }
            if (url.pathname === build + '/attempts/1/jobs') {
                const job = { name: setup + ' build', conclusion: 'success', started_at: start };
                return res.end(JSON.stringify({ total_count: 1, jobs: [job] }));
            }
            if (url.pathname !== checks) {
                return res.writeHead(404).end('{}');
            }
            if (!superseded) {
                return res.end(JSON.stringify({ total_count: 0, check_runs: [] }));
            }
            const page = Number(url.searchParams.get('page') ?? 1);
            pages.push(page);
            if (page === 1) {
                url.searchParams.set('page', '2');
                res.setHeader('Link', '<' + url + '>; rel="next"');
                return res.end(JSON.stringify({ total_count: 101, check_runs: Array(100).fill({ name: 'other' }) }));
            }
            if (pages.length === 2) {
                return res.writeHead(503).end('{"message":"temporarily unavailable"}');
            }
            const newer = {
                name: setup + ' test reports', status: 'completed', conclusion: 'failure',
                output: { summary: 'Build PR 42, [attempt 2](' + runUrl + '/attempts/2)' }
            };
            res.end(JSON.stringify({ total_count: 101, check_runs: [newer] }));
        });
        const [report] = await select(api, find);
        assert.deepEqual(report, { setup, id: 123, required: true });
        superseded = true;
        assert.deepEqual(await select(api, find), []);
        assert.deepEqual(pages, [1, 2, 2]);
        pages.length = 0;
        assert.equal(await select(api, recheck, { RECHECK_REPORT: JSON.stringify(report) }), false);
        assert.deepEqual(pages, [1, 2, 2]);
    });

    for (const [name, step, env, expected] of [
        ['discovery', find, {}, [artifacts]],
        ['publish retry', recheck, { RECHECK_REPORT: '{"id":123}' }, [artifacts]],
        ['ZIP API', download, { ARTIFACT_ID: '123' }, [zip]],
        ['ZIP redirect', download, { ARTIFACT_ID: '123' }, [zip, '/zip']]
    ]) {
        await t.test(name + ' stops after one 429 with Retry-After 120', async t => {
            const calls = [];
            const store = expected.length === 2 && await listen(t, (req, res) => {
                calls.push(req.url);
                truncated(res, 120);
            });
            const api = await listen(t, (req, res) => {
                calls.push(req.url.split('?')[0]);
                if (store) {
                    res.writeHead(302, { Location: store + '/zip' }).end();
                } else {
                    truncated(res, 120);
                }
            });
            await assert.rejects(run(step, env, api), error => {
                assert.deepEqual(calls, expected);
                assert.equal(error.code, 1);
                assert.match(error.stdout + error.stderr, /\b429\b/);
                return true;
            });
        });
    }

    await t.test('a short limit at each origin allows a retry with a fresh URL', async t => {
        const calls = [];
        const store = await listen(t, (req, res) => {
            calls.push([req.url, Boolean(req.headers.authorization)]);
            if (req.url === '/zip/1') {
                truncated(res, 1);
            } else {
                res.end('complete');
            }
        });
        let requests = 0;
        const api = await listen(t, (req, res) => {
            calls.push([req.url, Boolean(req.headers.authorization)]);
            if (++requests === 1) {
                truncated(res, 1);
            } else {
                res.writeHead(302, { Location: store + '/zip/' + (requests - 1) }).end();
            }
        });
        await run(download, { ARTIFACT_ID: '123' }, api);
        assert.deepEqual(calls, [
            [zip, true], [zip, true], ['/zip/1', false],
            [zip, true], ['/zip/2', false]
        ]);
        assert.equal(readFileSync(join(dir, 'results.zip'), 'utf8'), 'complete');
    });
});
