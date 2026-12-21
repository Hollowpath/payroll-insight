// Orchestrates the Cognito confidential-client spike (R-12 and BT-1): docs/hosted-cognito-spike.md. TEST-ONLY, local, disposable.
// Creates the pool and everything it needs, runs the hosted harness + nginx (local HTTPS) + Chrome against REAL Cognito, and ALWAYS
// tears everything down in the same session and verifies removal, whatever happens in between.
import { spawn, spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, readFileSync, writeFileSync, rmSync, createWriteStream } from 'node:fs';
import path from 'node:path';
import https from 'node:https';
import http from 'node:http';
import { fileURLToPath } from 'node:url';
import { Spike, aws, REGION } from './cognito-aws.mjs';
import { runSpike } from './cognito-checks.mjs';
import { trustOnly } from './tls-trust.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const OUT = path.join(ROOT, '.local', 'spike');                         // git-ignored
const TRUSTED_CERT = path.join(OUT, 'certs', 'cert.pem');                // the generated throwaway certificate: the only one trusted (the browser also talks to real Cognito)
const WIN = process.platform === 'win32';
const APP = 'https://app.localhost:8443';
const NGINX = 'hrp-spike-nginx';
const IMAGE = 'nginxinc/nginx-unprivileged:1.31.7-alpine3.24';
const browserPath = process.env.SMOKE_BROWSER ?? (WIN ? 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe' : '/usr/bin/google-chrome');
const run = (cmd, args, opts = {}) => spawnSync(cmd, args, { encoding: 'utf8', ...opts });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const step = (m) => console.log(`\n== ${m}`);

async function waitFor(fn, what, ms) {
  const end = Date.now() + ms;
  while (Date.now() < end) { try { const v = await fn(); if (v) return v; } catch { /* keep waiting */ } await sleep(700); }
  throw new Error(`timed out waiting for ${what}`);
}
const appStatus = (p) => new Promise((resolve, reject) => {
  const req = https.request({ host: '127.0.0.1', port: 8443, path: p, headers: { Host: 'app.localhost:8443' }, ...trustOnly(TRUSTED_CERT, 'app.localhost') }, (res) => { res.resume(); resolve(res.statusCode); });
  req.on('error', reject); req.end();
});
const controlCall = (port) => (p) => new Promise((resolve, reject) => {
  http.get({ host: '127.0.0.1', port, path: p }, (res) => {
    let body = '';
    res.on('data', (d) => (body += d));
    res.on('end', () => (res.statusCode === 200 ? resolve(body) : reject(new Error(`control ${p.split('?')[0]} -> ${res.statusCode} ${body.slice(0, 80)}`))));
  }).on('error', reject);
});

mkdirSync(OUT, { recursive: true });
const spike = new Spike(OUT, APP);
let harness = null;
let tornDown = false;
const report = { date: new Date().toISOString(), cleanup: null, removal: null };

async function cleanup() {
  if (tornDown) return;
  tornDown = true;
  step('teardown (always, same session)');
  run('docker', ['rm', '-f', NGINX]);
  if (harness) {
    writeFileSync(path.join(OUT, 'stop'), 'stop');
    const exited = await Promise.race([new Promise((r) => harness.on('exit', () => r(true))), sleep(60000).then(() => false)]);
    if (!exited) harness.kill();
  }
  report.cleanup = spike.teardown();
  for (const c of report.cleanup) console.log(`   ${c.ok ? 'ok  ' : 'FAIL'} ${c.step}${c.error ? ' -- ' + c.error : ''}`);
  step('verify removal');
  report.removal = await spike.verifyRemoval();
  for (const c of report.removal.checks) console.log(`   ${c.ok ? 'ok  ' : 'FAIL'} ${c.name}`);
}
process.on('SIGINT', async () => { await cleanup(); process.exit(130); });

let exitCode = 1;
try {
  if (!existsSync(browserPath)) throw new Error(`Chrome not found at ${browserPath} (set SMOKE_BROWSER)`);
  if (run('docker', ['version', '--format', '{{.Server.Version}}']).status !== 0) throw new Error('a running Docker daemon is required');
  if (run('openssl', ['version']).status !== 0) throw new Error('openssl is required for the throwaway certificate');

  step('leftovers from an earlier aborted run');
  if (existsSync(spike.manifestPath)) {
    const old = JSON.parse(readFileSync(spike.manifestPath, 'utf8'));
    if (old.created?.length) { console.log(`   tearing down ${old.created.length} leftover resource(s) first`); spike.teardown(); }
  }
  rmSync(path.join(OUT, 'ready.json'), { force: true });
  rmSync(path.join(OUT, 'stop'), { force: true });

  step('preflight (read-only): account, region, pre-existing pools');
  const pre = spike.preflight();
  report.preflight = pre;
  console.log(`   account ${pre.account}, region ${pre.region}, pre-existing pools: ${pre.preexisting.map((p) => `${p.id} (${p.tier}, ${p.users} users)`).join('; ')}`);

  step('throwaway TLS certificate for app.localhost');
  const certDir = path.join(OUT, 'certs');
  mkdirSync(certDir, { recursive: true });
  const cert = run('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', path.join(certDir, 'key.pem'), '-out', path.join(certDir, 'cert.pem'),
    '-days', '2', '-subj', '/CN=app.localhost', '-addext', 'subjectAltName=DNS:app.localhost,IP:127.0.0.1']);
  if (cert.status !== 0) throw new Error('openssl req failed');

  step('build the SPA');
  const build = spawnSync(WIN ? 'npm.cmd' : 'npm', ['run', 'build'], { cwd: path.join(ROOT, 'frontend'), encoding: 'utf8', shell: WIN });
  if (build.status !== 0) throw new Error(`frontend build failed:\n${build.stdout}\n${build.stderr}`);

  step('create the disposable Cognito resources (each recorded by ID)');
  const made = spike.create();
  const creds = { username: made.username, password: made.password, sub: made.sub };
  const cfg = { region: REGION, issuer: made.issuer, domainHost: made.domainHost, clientId: made.clientId, clientSecret: made.clientSecret };

  step('start the hosted backend harness (real Cognito, disposable PostgreSQL)');
  const log = createWriteStream(path.join(OUT, 'harness.log'));
  harness = spawn(WIN ? path.join(ROOT, 'backend', 'mvnw.cmd') : './mvnw',
    ['-q', '-Dspike.harness=true', '-Dtest=HostedCognitoSpikeHarness', '-Dsurefire.failIfNoSpecifiedTests=false', 'test'],
    { cwd: path.join(ROOT, 'backend'), shell: WIN, env: { ...process.env, SPIKE_ISSUER: made.issuer, SPIKE_DOMAIN_HOST: made.domainHost, SPIKE_CLIENT_ID: made.clientId, SPIKE_SECRET_FILE: made.secretFile, SPIKE_DIR: OUT } });
  harness.stdout.pipe(log);
  harness.stderr.pipe(log);
  const ready = await waitFor(() => (existsSync(path.join(OUT, 'ready.json')) ? JSON.parse(readFileSync(path.join(OUT, 'ready.json'), 'utf8')) : null), 'the harness (see .local/spike/harness.log)', 8 * 60 * 1000);

  step('start nginx over local HTTPS (app origin only)');
  const template = readFileSync(path.join(import.meta.dirname, 'nginx.conf.template'), 'utf8').replaceAll('__BACKEND_PORT__', String(ready.backendPort));
  writeFileSync(path.join(OUT, 'nginx.conf'), template.split(/\nserver \{\n    listen 9443/)[0] + '\n');
  run('docker', ['rm', '-f', NGINX]);
  const up = run('docker', ['run', '-d', '--name', NGINX, '--add-host=host.docker.internal:host-gateway', '-p', '8443:8443',
    '-v', `${path.join(OUT, 'nginx.conf')}:/etc/nginx/conf.d/default.conf:ro`, '-v', `${certDir}:/certs:ro`, '-v', `${path.join(ROOT, 'frontend', 'dist')}:/usr/share/nginx/html:ro`, IMAGE]);
  if (up.status !== 0) throw new Error(`docker run nginx failed: ${up.stderr}`);
  await waitFor(async () => (await appStatus('/api/auth/mode')) === 200, 'nginx -> backend /api/auth/mode', 60000);

  step('R-12 and BT-1 in Chrome against real Cognito');
  const out = await runSpike({ browserPath, control: controlCall(ready.controlPort), creds, cfg, trustedCert: TRUSTED_CERT });
  report.meta = out.meta;
  report.results = out.results;
  const failedChecks = out.results.filter((r) => !r.ok);
  console.log(`\n${out.results.length - failedChecks.length}/${out.results.length} checks passed. Browser: ${out.meta.browser}`);
  exitCode = failedChecks.length === 0 ? 0 : 1;
} catch (e) {
  console.error(`\nspike run aborted: ${String(e.message).split('\n').slice(0, 3).join(' | ').slice(0, 400)}`);
  report.aborted = String(e.message).split('\n')[0].slice(0, 300);
} finally {
  await cleanup();
  // The harness log is kept only if it holds none of the run's secrets.
  try {
    const logPath = path.join(OUT, 'harness.log');
    if (existsSync(logPath)) {
      const text = readFileSync(logPath, 'utf8');
      const m = existsSync(spike.manifestPath) ? JSON.parse(readFileSync(spike.manifestPath, 'utf8')) : {};
      const leaked = /eyJ[A-Za-z0-9_-]{10,}\./.test(text) || /[?&](code|state)=/.test(text) || (m.clientId && text.includes('client_secret'));
      if (leaked) { rmSync(logPath, { force: true }); report.harnessLog = 'deleted (matched a secret pattern)'; } else report.harnessLog = 'scanned: no token, code, state or secret pattern';
    }
  } catch { /* best effort */ }
  rmSync(path.join(OUT, 'certs'), { recursive: true, force: true });
  report.manifest = JSON.parse(readFileSync(spike.manifestPath, 'utf8'));
  delete report.manifest.secretFile;
  writeFileSync(path.join(OUT, 'report.json'), JSON.stringify(report, null, 2));
  if (!report.removal?.allOk) exitCode = 1;
  console.log(`\nReport: .local/spike/report.json (removal verified: ${report.removal?.allOk === true})`);
}
process.exit(exitCode);
