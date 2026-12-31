// Orchestrates the real-browser smoke test (docs/hosted-smoke-test.md). TEST-ONLY and local: a disposable PostgreSQL (started by the
// harness through Testcontainers), the integrated hosted backend and provider stub (HostedSmokeHarness), the built SPA behind nginx
// over local HTTPS, and one Chrome driven by playwright-core. No AWS, no real provider, synthetic data only.
import { spawn, spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, readFileSync, writeFileSync, rmSync, createWriteStream } from 'node:fs';
import http from 'node:http';
import https from 'node:https';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { runChecks } from './checks.mjs';
import { trustOnly } from './tls-trust.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const OUT = path.join(ROOT, '.local', 'smoke');                       // git-ignored: certificates, logs, report
const WIN = process.platform === 'win32';
const TRUSTED_CERT = path.join(OUT, 'certs', 'cert.pem');          // the throwaway certificate this run generates; the only one trusted
const NGINX = 'hrp-smoke-nginx';
const IMAGE = 'nginxinc/nginx-unprivileged:1.31.7-alpine3.24';
const browserPath = process.env.SMOKE_BROWSER ?? (WIN ? 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe' : '/usr/bin/google-chrome');

const run = (cmd, args, opts = {}) => spawnSync(cmd, args, { encoding: 'utf8', shell: WIN && ['npm', 'docker'].includes(cmd) ? false : false, ...opts });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const step = (m) => console.log(`\n== ${m}`);

function need(cond, message) { if (!cond) { console.error(`prerequisite missing: ${message}`); process.exit(2); } }

async function waitFor(fn, what, ms) {
  const end = Date.now() + ms;
  while (Date.now() < end) { try { const v = await fn(); if (v) return v; } catch { /* keep waiting */ } await sleep(700); }
  throw new Error(`timed out waiting for ${what}`);
}

function appGet(pathname) {                                              // health check without DNS: loopback with the right Host
  return new Promise((resolve, reject) => {
    const req = https.request({ host: '127.0.0.1', port: 8443, path: pathname, headers: { Host: 'app.localhost:8443' }, ...trustOnly(TRUSTED_CERT, 'app.localhost') }, (res) => { res.resume(); resolve(res.statusCode); });
    req.on('error', reject);
    req.end();
  });
}

/** The Sec-Fetch-Site the browser sent with each sign-in start, oldest first, from the proxy's own log line ("-" when it sent none). */
async function loginFetchSites() {
  const logs = run('docker', ['logs', NGINX], { maxBuffer: 64 * 1024 * 1024 });
  if (logs.status !== 0) throw new Error(`docker logs ${NGINX} failed`);
  return [...logs.stdout.matchAll(/^FETCHSITE sfs=(\S+)/gm)].map((m) => m[1]);
}

function controlCall(stubPort) {
  return (p) => new Promise((resolve, reject) => {
    http.get({ host: '127.0.0.1', port: stubPort, path: p }, (res) => {
      let body = '';
      res.on('data', (d) => (body += d));
      res.on('end', () => (res.statusCode === 200 ? resolve(body) : reject(new Error(`control ${p.split('?')[0]} -> ${res.statusCode} ${body}`))));
    }).on('error', reject);
  });
}

let harness = null;
async function stopAll() {
  run('docker', ['rm', '-f', NGINX]);
  if (harness) {
    writeFileSync(path.join(OUT, 'stop'), 'stop');
    const exited = await Promise.race([new Promise((r) => harness.on('exit', () => r(true))), sleep(90000).then(() => false)]);
    if (!exited) harness.kill();
  }
}

mkdirSync(OUT, { recursive: true });
rmSync(path.join(OUT, 'ready.json'), { force: true });
rmSync(path.join(OUT, 'stop'), { force: true });

need(existsSync(browserPath), `Chrome at ${browserPath} (set SMOKE_BROWSER)`);
need(run('docker', ['version', '--format', '{{.Server.Version}}']).status === 0, 'a running Docker daemon');
need(run('openssl', ['version']).status === 0, 'openssl on PATH (for the throwaway certificate)');

let exitCode = 1;
try {
  step('throwaway TLS certificate (app.localhost, 127.0.0.1)');
  const certDir = path.join(OUT, 'certs');
  mkdirSync(certDir, { recursive: true });
  {                                                                        // regenerated every run: it is only valid for two days anyway
    const r = run('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', path.join(certDir, 'key.pem'), '-out', path.join(certDir, 'cert.pem'),
      '-days', '2', '-subj', '/CN=app.localhost', '-addext', 'subjectAltName=DNS:app.localhost,IP:127.0.0.1']);
    need(r.status === 0, `openssl req failed: ${r.stderr}`);
  }

  step('build the SPA');
  const build = spawnSync(WIN ? 'npm.cmd' : 'npm', ['run', 'build'], { cwd: path.join(ROOT, 'frontend'), encoding: 'utf8', shell: WIN });
  need(build.status === 0, `frontend build failed:\n${build.stdout}\n${build.stderr}`);

  step('start the integrated hosted backend + provider stub + disposable PostgreSQL (HostedSmokeHarness)');
  const log = createWriteStream(path.join(OUT, 'harness.log'));
  harness = spawn(WIN ? path.join(ROOT, 'backend', 'mvnw.cmd') : './mvnw', ['-q', '-Dsmoke.harness=true', `-Dsmoke.dir=${OUT}`, '-Dtest=HostedSmokeHarness', '-Dsurefire.failIfNoSpecifiedTests=false', 'test'],
    { cwd: path.join(ROOT, 'backend'), shell: WIN });
  harness.stdout.pipe(log);
  harness.stderr.pipe(log);
  harness.on('exit', (code) => console.log(`(harness exited with ${code})`));
  const ready = await waitFor(() => (existsSync(path.join(OUT, 'ready.json')) ? JSON.parse(readFileSync(path.join(OUT, 'ready.json'), 'utf8')) : null), 'the harness (see .local/smoke/harness.log)', 8 * 60 * 1000);

  step('start nginx over local HTTPS');
  const conf = readFileSync(path.join(import.meta.dirname, 'nginx.conf.template'), 'utf8').replaceAll('__BACKEND_PORT__', String(ready.backendPort)).replaceAll('__STUB_PORT__', String(ready.stubPort));
  writeFileSync(path.join(OUT, 'nginx.conf'), conf);
  run('docker', ['rm', '-f', NGINX]);
  const up = run('docker', ['run', '-d', '--name', NGINX, '--add-host=host.docker.internal:host-gateway', '-p', '8443:8443', '-p', '9443:9443',
    '-v', `${path.join(OUT, 'nginx.conf')}:/etc/nginx/conf.d/default.conf:ro`, '-v', `${certDir}:/certs:ro`, '-v', `${path.join(ROOT, 'frontend', 'dist')}:/usr/share/nginx/html:ro`, IMAGE]);
  need(up.status === 0, `docker run nginx failed: ${up.stderr}`);
  await waitFor(async () => (await appGet('/api/auth/mode')) === 200, 'nginx -> backend /api/auth/mode', 60000);

  step('browser checks');
  const { meta, results } = await runChecks({ browserPath, control: controlCall(ready.stubPort), trustedCert: TRUSTED_CERT, loginFetchSites });
  const failed = results.filter((r) => !r.ok);
  writeFileSync(path.join(OUT, 'report.json'), JSON.stringify({ date: new Date().toISOString(), ...meta, results }, null, 2));
  console.log(`\n${results.length - failed.length}/${results.length} checks passed. Browser: ${meta.browser}. Report: .local/smoke/report.json`);
  exitCode = failed.length === 0 ? 0 : 1;
} catch (e) {
  console.error(`\nsmoke run aborted: ${e.message}`);
} finally {
  await stopAll();
}
process.exit(exitCode);
