// Packaged startup and restart of the ISOLATED SYNTHETIC REHEARSAL CLOCK, locally (docs/hosted-demo-runbook.md, section 20). TEST-ONLY, synthetic data, no AWS.
// It runs the REAL hosted backend image with the profiles hosted,rehearsal against a disposable PostgreSQL, from the SHIPPED Compose files
// (docker-compose.hosted.yml + docker-compose.hosted-rehearsal.yml [the existing local test overlay] + docker-compose.hosted-demo.yml [carries the rehearsal settings])
// and drives the REAL host-stage code (ops/hosted-demo/host-stages.sh: rehearsal_offset, rehearsal_set_target, stage_rehearsal_clock) so the backend is
// recreated with a new clock. Stand-ins are listed in the final report. Usage: node hosted-rehearsal-clock.mjs [--keep]
// Everything generated lives under .local/hosted-rehearsal/ (git-ignored; the overlay hard-codes that path). The report holds names, flags, counts and instants only.
import { spawn, spawnSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { chromium } from 'playwright-core';
import { chmodSync, copyFileSync, createWriteStream, existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import http from 'node:http';
import https from 'node:https';
import { chromeTrustArg, trustOnly } from './tls-trust.mjs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const OUT = path.join(ROOT, '.local', 'hosted-rehearsal');
const HOST_DIR = path.join(OUT, 'clock-host');            // stands in for /run/hrp (H) and /etc/hrp (E) on the demo host
const STACK_ENV = path.join(HOST_DIR, 'E', 'stack.env');
const WIN = process.platform === 'win32';
const KEEP = process.argv.includes('--keep');
const PROJECT = 'hrpayroll-rehearsal-clock';
const APP_HOST = 'app.rehearsal.test';                    // a reserved name: the rehearsal clock's origin gate
const IDP_HOST = 'idp.rehearsal.test';
const TRUSTED_CERT = path.join(OUT, 'trust', 'cert.pem');                 // the generated throwaway certificate (app and provider stub names): the only one trusted
const APP = `https://${APP_HOST}:8443`;
const IDP = `https://${IDP_HOST}:8443`;
const RUN_ID = `rehearsal-pkg-${randomBytes(3).toString('hex')}`;
const JAN = '2026-01-30T19:00:00+08:00';
const FEB = '2026-02-27T19:00:00+08:00';
const JAN_MS = Date.parse(JAN);
const FEB_MS = Date.parse(FEB);
const browserPath = process.env.SMOKE_BROWSER ?? (WIN ? 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe' : '/usr/bin/google-chrome');
const posix = (p) => p.replaceAll('\\', '/');
const hex = (n = 24) => randomBytes(n).toString('hex');
const secrets = {
  REHEARSAL_ADMIN_PASSWORD: hex(), HOSTED_MIGRATION_PASSWORD: hex(), APP_DB_PASSWORD: hex(), MAINT_DB_PASSWORD: hex(),
  APP_HOSTED_CLIENT_SECRET: hex(), APP_HOSTED_PKCE_KEY: randomBytes(32).toString('base64'), APP_HOSTED_CSRF_KEY: randomBytes(32).toString('base64'),
};
const redact = (text) => Object.values(secrets).reduce((t, s) => t.replaceAll(s, '[redacted]'), String(text ?? ''));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const step = (m) => console.log(`\n== ${m}`);
const results = [];
const captured = [];                                   // failing requests, with the backend log around them
const record = (name, ok, detail = '') => { results.push({ name, ok, detail }); console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  -- ' + detail : ''}`); };
const check = async (name, fn) => {
  try { const d = await fn(); record(name, true, typeof d === 'string' ? d : ''); } catch (e) { record(name, false, redact(String(e.message ?? e).split('\n')[0]).slice(0, 400)); }
};
const expect = (cond, message) => { if (!cond) throw new Error(message); };
const need = (c, m) => { if (!c) { console.error(`prerequisite missing: ${m}`); process.exit(2); } };

const FILES = ['docker-compose.hosted.yml', 'docker-compose.hosted-rehearsal.yml', 'docker-compose.hosted-demo.yml', path.join('.local', 'hosted-rehearsal', 'clock-override.yml')];
const composeArgs = (args) => ['compose', '-p', PROJECT, ...FILES.flatMap((f) => ['-f', f]), '--env-file', STACK_ENV, '--profile', 'setup', '--profile', 'ops', ...args];
const compose = (args, { env = {}, input, allowFail = false, timeout } = {}) => {
  const r = spawnSync('docker', composeArgs(args), { cwd: ROOT, encoding: 'utf8', input, env: { ...process.env, ...env }, maxBuffer: 64 * 1024 * 1024, timeout });
  if (r.status !== 0 && !allowFail) throw new Error(`docker compose ${args.slice(0, 3).join(' ')} failed (${r.status}): ${redact(r.stderr || r.stdout).slice(-700)}`);
  return { status: r.status, out: redact(r.stdout), err: redact(r.stderr), raw: `${r.stdout}\n${r.stderr}` };
};
const docker = (args, opts = {}) => spawnSync('docker', args, { encoding: 'utf8', ...opts });
const stubCall = (stubPort) => (p) => new Promise((resolve, reject) => {
  http.get({ host: '127.0.0.1', port: stubPort, path: p }, (res) => {
    let body = '';
    res.on('data', (d) => (body += d));
    res.on('end', () => (res.statusCode === 200 ? resolve(body) : reject(new Error(`stub ${p.split('?')[0]} -> ${res.statusCode}`))));
  }).on('error', reject);
});
const appGet = (pathname) => new Promise((resolve, reject) => {
  const req = https.request({ host: '127.0.0.1', port: 8443, path: pathname, headers: { Host: `${APP_HOST}:8443` }, ...trustOnly(TRUSTED_CERT, APP_HOST) }, (res) => {
    let body = '';
    res.on('data', (d) => (body += d));
    res.on('end', () => resolve({ status: res.statusCode, body }));
  });
  req.on('error', reject);
  req.end();
});
async function waitFor(fn, what, ms) {
  const end = Date.now() + ms;
  while (Date.now() < end) { try { const v = await fn(); if (v) return v; } catch { /* keep waiting */ } await sleep(1000); }
  throw new Error(`timed out waiting for ${what}`);
}
// psql inside the disposable PostgreSQL container (local socket): as the migration role (owner) or the bootstrap superuser (test fixtures only).
const psql = (role, sql, vars = {}, { input } = {}) => compose(['exec', '-T', 'postgres', 'psql', '-U', role, '-d', 'hrpayroll_hosted', '-At', '-v', 'ON_ERROR_STOP=1', '-q',
  ...Object.entries(vars).flatMap(([k, v]) => ['-v', `${k}=${v}`]), ...(input ? ['-f', '-'] : ['-c', sql])], { input });
const q = (sql) => psql('rehearsal_admin', sql).out.trim();

// ---- the REAL host-stage code, run from a generated bash script with only the edges stubbed (aws no-ops; dc = the same Compose files as above) ----
const HS = path.join(ROOT, 'ops', 'hosted-demo', 'host-stages.sh');
function runHostCode(stage, { target, extra = '' }) {
  const H = path.join(HOST_DIR, 'H');
  mkdirSync(path.join(H, 'out'), { recursive: true });
  rmSync(path.join(H, `report-${stage}.txt`), { force: true });
  const script = [
    'set -u', 'export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL="*"',
    `H='${posix(H)}'; E='${posix(path.join(HOST_DIR, 'E'))}'; OPT=/nonexistent; DOCS=/nonexistent; BUCKET=b; REGION=ap-southeast-1; STAGE='${stage}'`,
    `REHEARSAL=yes; REHEARSAL_RUN_ID='${RUN_ID}'; REHEARSAL_TARGET='${target ?? ''}'; DB_HOST=db.rehearsal.test; DEMO_HOST='${APP_HOST}'; CADIR=/nonexistent`,
    `. <(awk '/^MIGIMG=/{f=1} /^install_cert\\(\\)/{f=0} f' '${posix(HS)}')`,                  // pass/fail/info/note/mkenv/finish ... exactly as host-stages.sh defines them
    `. <(awk '/^rehearsal_offset\\(\\) \\{/{f=1} f{print} f&&/^}/{exit}' '${posix(HS)}')`,
    `. <(awk '/^rehearsal_set_target\\(\\) \\{/{f=1} f{print} f&&/^}/{exit}' '${posix(HS)}')`,
    `. <(awk '/^stage_rehearsal_clock\\(\\) \\{/{f=1} f{print} f&&/^}/{exit}' '${posix(HS)}')`,
    'aws() { return 0; }',                                                                          // STAND-IN: the report upload in finish()
    `dc() { docker compose -p ${PROJECT} ${FILES.map((f) => `-f '${posix(f)}'`).join(' ')} --profile setup --profile ops "$@"; }`,   // STAND-IN: the host's own compose file paths
    extra || (stage === 'rehearsal-clock' ? 'stage_rehearsal_clock' : 'true'),
    'finish',                                                                                         // as the tail of host-stages.sh does: the exit code is the FAILED flag
  ].join('\n');
  const file = path.join(HOST_DIR, `run-${stage}.sh`);
  writeFileSync(file, script);
  const r = spawnSync('bash', [file], { cwd: ROOT, encoding: 'utf8', timeout: 600000 });
  const report = existsSync(path.join(H, `report-${stage}.txt`)) ? readFileSync(path.join(H, `report-${stage}.txt`), 'utf8') : '';
  return { rc: r.status, report: redact(report), out: redact(`${r.stdout}\n${r.stderr}`) };
}

// the REAL pure functions of host-stages.sh (documents_worker_kv, explanation_kv): stdout of one call, with the variables the host's run.env would provide
function hostFn(cmd, vars = {}) {
  const script = ['set -u', 'export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL="*"',
    `H='${posix(path.join(HOST_DIR, 'H'))}'; E='${posix(path.join(HOST_DIR, 'E'))}'; OPT=/x; DOCS=/x; BUCKET=b; REGION=ap-southeast-1; STAGE=fn; CADIR=/x; DB_HOST=x`,
    ...Object.entries(vars).map(([k, v]) => `${k}='${v}'`),
    `. <(awk '/^MIGIMG=/{f=1} /^install_cert\\(\\)/{f=0} f' '${posix(HS)}')`, cmd].join('\n');
  const file = path.join(HOST_DIR, 'run-fn.sh');
  writeFileSync(file, script);
  const r = spawnSync('bash', [file], { cwd: ROOT, encoding: 'utf8' });
  if (r.status !== 0) throw new Error(`host function ${cmd} failed (${r.status}): ${r.stderr.slice(0, 200)}`);
  return r.stdout;
}

let stubProc = null;
let browser = null;
let stubControl;
async function teardown() {
  try { await browser?.close(); } catch { /* best effort */ }
  if (KEEP) console.log(`\n--keep: the stack is still running (project ${PROJECT}).`);
  else { try { compose(['down', '-v', '--remove-orphans'], { allowFail: true }); } catch { /* best effort */ } }
  if (stubProc) {
    writeFileSync(path.join(OUT, 'stub-stop'), 'stop');
    const exited = await Promise.race([new Promise((r) => stubProc.on('exit', () => r(true))), sleep(60000).then(() => false)]);
    if (!exited) stubProc.kill();
  }
}

mkdirSync(path.join(HOST_DIR, 'E'), { recursive: true });
mkdirSync(path.join(HOST_DIR, 'H', 'out'), { recursive: true });
for (const f of ['stub-ready.json', 'stub-stop']) rmSync(path.join(OUT, f), { force: true });
need(existsSync(browserPath), `Chrome at ${browserPath} (set SMOKE_BROWSER)`);
need(docker(['compose', 'version']).status === 0, 'Docker with the compose plugin');
need(spawnSync('openssl', ['version']).status === 0, 'openssl on PATH');
need(existsSync(path.join(ROOT, 'node_modules')) || existsSync(path.join(ROOT, 'smoke', 'node_modules')), 'smoke/node_modules (npm install in smoke/)');

let exitCode = 1;
try {
  step('synthetic secrets, throwaway certificate, database TLS, the environment file and the Compose override');
  const tls = path.join(OUT, 'tls'), trust = path.join(OUT, 'trust'), dbtls = path.join(OUT, 'dbtls'), dbca = path.join(OUT, 'dbca');
  for (const d of [tls, trust, dbtls, dbca]) mkdirSync(d, { recursive: true });
  const ssl = (args) => { const r = spawnSync('openssl', args, { encoding: 'utf8' }); need(r.status === 0, `openssl ${args[0]} failed: ${r.stderr}`); };
  ssl(['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', path.join(tls, 'privkey.pem'), '-out', path.join(tls, 'fullchain.pem'), '-days', '2', '-subj', `/CN=${APP_HOST}`,
    '-addext', `subjectAltName=DNS:${APP_HOST},DNS:${IDP_HOST}`]);
  chmodSync(path.join(tls, 'privkey.pem'), 0o644);
  copyFileSync(path.join(tls, 'fullchain.pem'), path.join(trust, 'cert.pem'));
  ssl(['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', path.join(OUT, 'rehearsal-db-ca.key'), '-out', path.join(dbca, 'ca.pem'), '-days', '2', '-subj', '/CN=rehearsal-db-ca',
    '-addext', 'basicConstraints=critical,CA:TRUE', '-addext', 'keyUsage=critical,keyCertSign,cRLSign']);
  ssl(['req', '-newkey', 'rsa:2048', '-nodes', '-keyout', path.join(dbtls, 'server.key'), '-out', path.join(OUT, 'server.csr'), '-subj', '/CN=db.rehearsal.test']);
  writeFileSync(path.join(OUT, 'server.ext'), ['subjectAltName=DNS:db.rehearsal.test', 'basicConstraints=CA:FALSE', 'extendedKeyUsage=serverAuth', ''].join('\n'));
  ssl(['x509', '-req', '-in', path.join(OUT, 'server.csr'), '-CA', path.join(dbca, 'ca.pem'), '-CAkey', path.join(OUT, 'rehearsal-db-ca.key'), '-CAcreateserial', '-out', path.join(dbtls, 'server.crt'),
    '-days', '2', '-extfile', path.join(OUT, 'server.ext')]);
  for (const d of [dbtls, dbca]) for (const f of ['server.key', 'server.crt', 'ca.pem']) if (existsSync(path.join(d, f))) chmodSync(path.join(d, f), 0o644);
  const envLines = {
    HOSTED_DB_HOST: 'db.rehearsal.test', HOSTED_DB_CA_DIR: posix(dbca), HOSTED_DB_NAME: 'hrpayroll_hosted', HOSTED_MIGRATION_USER: 'hrpayroll_migrator', HOSTED_TLS_DIR: posix(tls), ...secrets,
    APP_HOSTED_ISSUER: `${IDP}/pool-1`, APP_HOSTED_CLIENT_ID: 'rehearsal-client-id', APP_HOSTED_APP_ORIGIN: APP, APP_HOSTED_REDIRECT_URI: `${APP}/api/auth/hosted/callback`,
    APP_HOSTED_AUTHORIZE_ENDPOINT: `${IDP}/authorize`, APP_HOSTED_TOKEN_ENDPOINT: `${IDP}/token`, APP_HOSTED_REVOCATION_ENDPOINT: `${IDP}/revoke`, APP_HOSTED_LOGOUT_ENDPOINT: `${IDP}/logout`,
    APP_HOSTED_SIGNED_OUT_URI: `${APP}/login`, APP_HOSTED_DISCOVERY_URI: `${IDP}/pool-1/.well-known/openid-configuration`, APP_HOSTED_JWKS_URI: `${IDP}/pool-1/jwks`,
    // exactly what the provision stage writes for a REHEARSAL=yes run (host-stages.sh), placeholder offset included: it is replaced BEFORE the first boot
    HOSTED_PROFILES: 'hosted,rehearsal', APP_REHEARSAL_RUN_ID: RUN_ID, APP_REHEARSAL_TIME_ENABLED: 'true', APP_REHEARSAL_TIME_OFFSET: 'PT0S',
  };
  writeFileSync(STACK_ENV, Object.entries(envLines).map(([k, v]) => `${k}=${v}`).join('\n') + '\n');
  // the PDF worker, enabled the way a launch with DOCUMENTS_WORKER=yes does (the real documents_worker_kv)
  writeFileSync(STACK_ENV, readFileSync(STACK_ENV, 'utf8') + hostFn('documents_worker_kv', { DOCUMENTS_WORKER: 'yes' }));
  // STAND-IN (local only): the demo host's payslip volume is a bind to /srv/hrp/documents; here it is an ordinary named volume. Nothing else is overridden.
  writeFileSync(path.join(OUT, 'clock-override.yml'), 'volumes:\n  documents:\n    driver_opts: !reset null\n');

  step('build the images from the shipped Dockerfiles (backend with the new clock, migrate with V22, frontend)');
  compose(['build', 'backend', 'migrate', 'provision-maintenance', 'operator', 'cleanup', 'frontend']);
  rmSync(path.join(trust, 'truststore.jks'), { force: true });
  {
    const r = docker(['run', '--rm', '--user', '0:0', '--entrypoint', 'keytool', '-v', `${posix(trust)}:/trust`, 'hrpayroll-hosted-backend:local', '-importcert', '-noprompt', '-alias', 'rehearsal',
      '-file', '/trust/cert.pem', '-keystore', '/trust/truststore.jks', '-storepass', 'changeit']);
    need(r.status === 0, `keytool failed: ${r.stderr}`);
  }

  step('the provider stub (HostedRehearsalStub, test code on the host): the external identity provider stand-in');
  stubProc = spawn(WIN ? path.join(ROOT, 'backend', 'mvnw.cmd') : './mvnw', ['-q', '-Drehearsal.stub=true', '-Dtest=HostedRehearsalStub', '-Dsurefire.failIfNoSpecifiedTests=false', 'test'], {
    cwd: path.join(ROOT, 'backend'), shell: WIN,
    env: { ...process.env, REHEARSAL_APP_ORIGIN: APP, REHEARSAL_IDP_ORIGIN: IDP, REHEARSAL_CLIENT_ID: 'rehearsal-client-id', REHEARSAL_CLIENT_SECRET: secrets.APP_HOSTED_CLIENT_SECRET, REHEARSAL_DIR: OUT },
  });
  const stubLog = createWriteStream(path.join(OUT, 'stub.log'));
  stubProc.stdout.pipe(stubLog);
  stubProc.stderr.pipe(stubLog);
  const { stubPort } = await waitFor(() => (existsSync(path.join(OUT, 'stub-ready.json')) ? JSON.parse(readFileSync(path.join(OUT, 'stub-ready.json'), 'utf8')) : null), 'the stub (see .local/hosted-rehearsal/stub.log)', 8 * 60 * 1000);
  stubControl = stubCall(stubPort);
  writeFileSync(path.join(OUT, 'idp.conf'), readFileSync(path.join(ROOT, 'hosted', 'rehearsal', 'idp.conf.template'), 'utf8').replaceAll('__STUB_PORT__', String(stubPort)));

  step('disposable PostgreSQL, then the real one-shot setup commands (migrate applies V22), the first Admin, and the marker');
  compose(['up', '-d', '--wait', 'postgres']);
  await check('migrate (real one-shot) creates the rehearsal_marker table and the runtime role can only read it', async () => {
    const r = compose(['run', '--rm', '-T', 'migrate']);
    expect(r.out.includes('migrate: done'), 'migrate did not finish');
    expect(compose(['run', '--rm', '-T', 'provision-maintenance']).out.includes('hrpayroll_maint role is provisioned'), 'maintenance role');
    const grants = q("select has_table_privilege('hrpayroll_app','rehearsal_marker','SELECT')::text || ',' || has_table_privilege('hrpayroll_app','rehearsal_marker','INSERT')::text || ',' || has_table_privilege('hrpayroll_app','rehearsal_marker','UPDATE')::text || ',' || has_table_privilege('hrpayroll_app','rehearsal_marker','DELETE')::text");
    expect(grants === 'true,false,false,false', `grants=${grants}`);
    expect(q('select count(*) from rehearsal_marker') === '0', 'the marker table must start empty');
    return 'V22 applied by the real migrate image; hrpayroll_app: SELECT only; table empty';
  });
  await check('the real operator one-shot provisions the first Admin', async () => {
    const subject = (await stubControl('/control/subject?role=admin')).trim();
    const r = compose(['run', '--rm', '-T', 'operator'], { env: {
      APP_HOSTED_OPERATOR_COMMAND: 'provision-admin', APP_HOSTED_OPERATOR_EVIDENCE_CODES: 'EVD_SMOKE', APP_HOSTED_OPERATOR_LABEL: 'smoke-operator', APP_HOSTED_OPERATOR_EVIDENCE_CODE: 'EVD_SMOKE',
      APP_HOSTED_OPERATOR_ATTESTATION_REFERENCE: 'SMOKE-RUN', APP_HOSTED_OPERATOR_CONFIRMED: 'true', APP_HOSTED_OPERATOR_ADMIN_EMAIL: 'admin@example.invalid',
      APP_HOSTED_OPERATOR_DISPLAY_NAME: 'Administrator', APP_HOSTED_OPERATOR_SUBJECT: subject }, allowFail: true });
    const line = /command=[\w-]+ (?:result=\w+|refused reason=\w+)/.exec(r.raw)?.[0];
    expect(line === 'command=provision-admin result=CREATED', `line=${line}`);
    return line;
  });
  const DEADLINE_EPOCH = Math.floor(Date.now() / 1000) + 25 * 60;       // the marker's deadline: 25 minutes from now (the real statement takes the earlier of this and 24 h)
  await check('the marker is written with the MIGRATION role using the provision stage\'s own SQL statement', async () => {
    const stmt = /printf '%s\\n' "(insert into rehearsal_marker[^"]+)"/.exec(readFileSync(HS, 'utf8'))?.[1];
    expect(stmt, 'could not find the marker statement in host-stages.sh');
    psql('hrpayroll_migrator', null, { rid: RUN_ID, dl: String(DEADLINE_EPOCH) }, { input: stmt });
    expect(q('select run_id from rehearsal_marker where id = 1') === RUN_ID, 'marker run id');
    const secs = Number(q('select extract(epoch from (expires_at - created_at))::int from rehearsal_marker'));
    expect(secs > 24 * 60 && secs <= 25 * 60 + 5, `lifetime=${secs}s (expected the 25-minute deadline, not 24 h)`);
    return `marker for ${RUN_ID}, lifetime ${secs}s`;
  });
  const markerExpiry = () => Date.parse(q("select to_char(expires_at at time zone 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') from rehearsal_marker"));

  step('FIRST rehearsal boot, aimed at January BEFORE it starts (the real rehearsal_set_target, then the Compose up of the up stage)');
  let first;
  await check('the real rehearsal_set_target writes the January offset into stack.env before any rehearsal backend exists', async () => {
    expect(!docker(['ps', '-aq', '--filter', `label=com.docker.compose.project=${PROJECT}`, '--filter', 'label=com.docker.compose.service=backend']).stdout.trim(), 'a backend container already exists');
    const r = runHostCode('up', { target: JAN, extra: 'rehearsal_set_target' });
    expect(r.rc === 0, `rc=${r.rc} ${r.out.slice(-300)}`);
    const off = /^APP_REHEARSAL_TIME_OFFSET=(.*)$/m.exec(readFileSync(STACK_ENV, 'utf8'))?.[1];
    expect(off && off !== 'PT0S' && /^-?PT\d+S$/.test(off), `offset=${off}`);
    return `offset ${off}`;
  });
  compose(['up', '-d', '--wait', 'backend', 'frontend', 'proxy']);
  const idOf = () => docker(['ps', '-q', '--filter', `label=com.docker.compose.project=${PROJECT}`, '--filter', 'label=com.docker.compose.service=backend']).stdout.trim();
  const backend1 = idOf();
  await check('the packaged backend runs hosted,rehearsal from the shipped image (profiles, settings and run id as configured)', async () => {
    const env = compose(['exec', '-T', 'backend', 'sh', '-c', 'printenv SPRING_PROFILES_ACTIVE APP_REHEARSAL_TIME_ENABLED APP_REHEARSAL_RUN_ID; id -u']).out.trim().split(/\s+/);
    expect(env[0] === 'hosted,rehearsal' && env[1] === 'true' && env[2] === RUN_ID && env[3] === '10001', `env=${env.join('|')}`);
    const mode = await appGet('/api/auth/mode');
    expect(mode.status === 200 && JSON.parse(mode.body).mode === 'hosted', `mode ${mode.status}`);
    return 'SPRING_PROFILES_ACTIVE=hosted,rehearsal, enabled, run id, uid 10001; /api/auth/mode: hosted';
  });

  step('sign in through the proxy (Chrome and the provider stub)');
  browser = await chromium.launch({ executablePath: browserPath, headless: true, args: [`--host-resolver-rules=MAP ${IDP_HOST} 127.0.0.1, MAP ${APP_HOST} 127.0.0.1`, chromeTrustArg(TRUSTED_CERT)] });
  const signIn = async (role) => {
    await stubControl(`/control/as?role=${role}`);
    const context = await browser.newContext();
    const page = await context.newPage();
    await page.goto(`${APP}/employees`);
    await page.getByRole('button', { name: /continue to sign in/i }).click();
    await page.getByRole('navigation', { name: 'Main' }).waitFor({ timeout: 60000 });
    // Bound as the app binds itself: the account and CSRF token from /me, taken once after this sign-in and kept in memory.
    const who = await page.evaluate(async () => (await fetch('/api/auth/me', { credentials: 'same-origin' })).json());
    const api = async (method, url, body) => page.evaluate(async ([m, u, b, t, k, a]) => {
      const r = await fetch(u, { method: m, credentials: 'same-origin', headers: { 'Content-Type': 'application/json', 'X-Expected-Account': a, ...(t ? { 'X-XSRF-TOKEN': t } : {}), ...(k ? { 'Idempotency-Key': k } : {}) }, body: b ? JSON.stringify(b) : undefined });
      let json = null; try { json = await r.json(); } catch { /* none */ }
      return { status: r.status, json };
    }, [method, url, body, method === 'GET' ? null : who.csrfToken, method === 'POST' ? crypto.randomUUID() : null, who.userId]);
    // After every new sign-in: an authenticated read and a CSRF-protected write.
    const read = await api('GET', '/api/auth/me'), write = await api('POST', '/api/auth/activity');
    expect(read.status === 200 && write.status === 200, `new ${role} session: read=${read.status} write=${write.status}`);
    return { context, page, api };
  };
  const adminSession = await signIn('admin');
  const { context, page, api } = adminSession;
  const info = () => api('GET', '/api/system/info');

  const snapshot = async (label, targetMs) => {
    const before = Date.now();
    const r = await info();
    const after = Date.now();
    expect(r.status === 200 && r.json?.rehearsalActive === true, `${label}: system info status=${r.status} active=${r.json?.rehearsalActive}`);
    const business = Date.parse(r.json.businessNow), real = Date.parse(r.json.realNow), expires = Date.parse(r.json.rehearsalExpiresAt);
    expect(real >= before - 2000 && real <= after + 2000, `${label}: realNow ${r.json.realNow} is not the real time`);
    expect(Math.abs(expires - markerExpiry()) < 2000, `${label}: deadline ${r.json.rehearsalExpiresAt} is not the marker's expiry`);
    expect(business >= targetMs && business <= targetMs + 6 * 60 * 1000, `${label}: businessNow ${r.json.businessNow} is not within 6 minutes after ${new Date(targetMs).toISOString()}`);
    return { business, real, expires, date: r.json.businessDate, raw: r.json };
  };
  let s1;
  await check('BEFORE the restart: the app reports January business time, real time and the marker deadline', async () => {
    s1 = await snapshot('before', JAN_MS);
    return `business ${new Date(s1.business).toISOString()} (date ${s1.date}), real ${new Date(s1.real).toISOString()}, deadline ${new Date(s1.expires).toISOString()}`;
  });
  await check('the signed-in pages carry no rehearsal banner, clock label or developer wording (the clock is disclosed by the API only)', async () => {
    await page.reload();
    await page.getByRole('navigation', { name: 'Main' }).waitFor({ timeout: 30000 });
    const text = await page.locator('body').innerText();
    expect(!/rehearsal|local demo|synthetic data|Demo payroll date/i.test(text), `developer wording on the page: ${text.slice(0, 200)}`);
    expect(await page.title() === 'Payroll Insight', `title=${await page.title()}`);
    expect(await page.locator('footer').count() === 0, 'the hosted footer is present');
    return 'no banner, no label, no footer; the tab title is Payroll Insight';
  });
  let settingsVersion;
  await check('a representative payroll write succeeds while the marker is valid (Admin saves the company payroll settings)', async () => {
    const r = await api('PUT', '/api/payroll/settings', { employerName: 'Rehearsal Sdn Bhd (synthetic)', workJurisdiction: 'SELANGOR' });
    expect(r.status === 200 || r.status === 201, `status=${r.status} ${JSON.stringify(r.json).slice(0, 200)}`);
    settingsVersion = r.json.version;
    return `status ${r.status}`;
  });

  // ---- January through the REAL application APIs (the steps of PayrollLifecycleTestBase / RehearsalLifecycleIT), as the Officer and the Admin ----
  const adminId = q("select id from user_identity where email = 'admin@example.invalid'");
  const person = { officer: { name: 'Rehearsal Officer', idn: '000000333301', mail: 'officer@example.invalid', role: 'PAYROLL_OFFICER' }, employee: { name: 'Rehearsal Employee', idn: '000000333302', mail: 'employee@example.invalid', role: 'EMPLOYEE' } };
  await check('the Admin creates the Payroll Officer and one Employee through the API (RM 4,000, joined 3 March 2025)', async () => {
    for (const p of Object.values(person)) {
      const r = await api('POST', '/api/employees', { fullName: p.name, identityNumber: p.idn, dateOfBirth: '1990-01-01', citizenship: 'MALAYSIAN', loginEmail: p.mail, role: p.role, joinDate: '2025-03-03', monthlyBasicSalary: '4000.00' });
      expect(r.status === 201, `create ${p.role} status=${r.status} ${JSON.stringify(r.json).slice(0, 200)}`);
      p.userId = q(`select id from user_identity where email = '${p.mail}'`);
      p.empId = q(`select employee_id from user_identity where email = '${p.mail}'`);
    }
    return 'two accounts created (passwordless)';
  });
  await check('the Officer is linked by the real operator command and the Employee by the Admin\'s authenticated link endpoint', async () => {
    const subject = (await stubControl('/control/subject?role=officer')).trim();
    const r = compose(['run', '--rm', '-T', 'operator'], { env: {
      APP_HOSTED_OPERATOR_COMMAND: 'link-officer', APP_HOSTED_OPERATOR_EVIDENCE_CODES: 'EVD_SMOKE', APP_HOSTED_OPERATOR_LABEL: 'smoke-operator', APP_HOSTED_OPERATOR_EVIDENCE_CODE: 'EVD_SMOKE',
      APP_HOSTED_OPERATOR_ATTESTATION_REFERENCE: 'SMOKE-RUN', APP_HOSTED_OPERATOR_CONFIRMED: 'true', APP_HOSTED_OPERATOR_SUBJECT: subject }, allowFail: true });
    const line = /command=[\w-]+ (?:result=\w+|refused reason=\w+)/.exec(r.raw)?.[0];
    expect(line === 'command=link-officer result=CREATED', `line=${line}`);
    const linked = await api('POST', '/api/identity-links', { userId: person.employee.userId, subject: (await stubControl('/control/subject?role=employee')).trim() });
    expect(linked.status === 201, `identity link status=${linked.status}`);
    return `${line}; employee link 201`;
  });
  await check('the Admin sets the payroll prerequisites through the supported APIs (forfeiture policy, 11 holidays, the 2026 calendar Complete) and, per employee, the work jurisdiction, the tax-profile declaration and the occupational classification', async () => {
    const ok = (r, what) => expect(r.status === 200 || r.status === 201, `${what}: status=${r.status} ${JSON.stringify(r.json).slice(0, 300)}`);
    ok(await api('POST', '/api/payroll/forfeiture-policy', { applies: false }), 'forfeiture policy');
    const holidays = [
      ['2026-05-01', "Workers' Day", 'MANDATORY', 'WORKERS_DAY'], ['2026-06-01', "Agong's Birthday", 'MANDATORY', 'AGONG_BIRTHDAY'], ['2026-08-31', 'National Day', 'MANDATORY', 'NATIONAL_DAY'],
      ['2026-09-16', 'Malaysia Day', 'MANDATORY', 'MALAYSIA_DAY'], ['2026-12-11', "Sultan of Selangor's Birthday", 'MANDATORY', 'RULER_OR_FT_DAY'],
      ['2026-02-17', 'Selected 1', 'SELECTED_SIX', null], ['2026-02-18', 'Selected 2', 'SELECTED_SIX', null], ['2026-05-31', 'Selected 3', 'SELECTED_SIX', null],
      ['2026-06-17', 'Selected 4', 'SELECTED_SIX', null], ['2026-08-25', 'Selected 5', 'SELECTED_SIX', null], ['2026-12-25', 'Selected 6', 'SELECTED_SIX', null]];
    for (const [date, name, type, mandatoryKind] of holidays) ok(await api('POST', '/api/leave/holidays', { date, name, type, mandatoryKind }), `holiday ${date}`);
    ok(await api('POST', '/api/leave/calendar-years/2026/complete', { noticeConfirmed: true }), 'complete 2026');
    for (const e of [person.officer, person.employee]) {
      ok(await api('POST', `/api/employees/${e.empId}/jurisdiction`, { jurisdiction: 'SELANGOR', effectiveFrom: '2025-03-03', reason: 'Rehearsal: the company work jurisdiction' }), `jurisdiction ${e.role}`);
      ok(await api('POST', `/api/employees/${e.empId}/tax-declaration`, { effectiveFrom: '2025-03-03', taxResidency: 'RESIDENT', category1: 'YES', priorEmployerIncome: 'NO', tp1OptionalClaims: 'NO', zakat: 'NO',
        disability: 'NO', dependants: 'NO', benefitsInKind: 'NO', livingAccommodation: 'NO', additionalRemuneration: 'NO', specialTaxRegime: 'NO', reason: 'Rehearsal: the supported starting profile' }), `tax declaration ${e.role}`);
      ok(await api('POST', `/api/employees/${e.empId}/classification`, { classification: 'STANDARD_NON_MANUAL', effectiveFrom: '2025-03-03', reason: 'Rehearsal: standard non-manual' }), `classification ${e.role}`);
    }
    expect(q("select status from holiday_calendar_year where calendar_year = 2026") === 'COMPLETE', 'the 2026 calendar is not Complete');
    return 'forfeiture policy, 11 holidays, calendar COMPLETE, and 3 declarations for each of the 2 employees: all through the API (jurisdiction and tax profile have no UI)';
  });
  const officerSession = await signIn('officer');
  const M = '/api/payroll/runs/2026-01';
  const must = (r, status, what) => expect(r.status === status, `${what}: status=${r.status} ${JSON.stringify(r.json).slice(0, 300)}`);
  await check('the Officer and the Admin take January through prepare, calculate, both declarations, submit, approve and record payment on the rehearsal clock (all through the API)', async () => {
    must(await officerSession.api('POST', M, { intendedPaymentDate: '2026-01-30' }), 201, 'prepare');
    must(await officerSession.api('POST', `${M}/calculate`), 201, 'calculate');
    must(await officerSession.api('POST', `${M}/declarations/month-end-inputs`), 201, 'officer declaration');
    must(await api('POST', `${M}/declarations/unsupported-wage-items`), 201, 'admin declaration');
    const ready = await api('GET', `${M}/readiness`);
    expect(ready.status === 200 && ready.json.ready === true, `readiness: ${JSON.stringify(ready.json).slice(0, 400)}`);
    must(await api('POST', `${M}/submit`), 403, 'the Admin cannot submit');
    must(await officerSession.api('POST', `${M}/submit`), 200, 'submit');
    must(await officerSession.api('POST', `${M}/approve`, { reviewedRevisionNo: 1 }), 403, 'the Officer cannot approve');
    must(await api('POST', `${M}/approve`, { reviewedRevisionNo: 1 }), 200, 'approve');
    must(await api('POST', `${M}/record-payment`, { actualPaymentDate: '2026-01-30' }), 200, 'record payment');
    expect(q("select status from payroll_run where wage_month = '2026-01-01'") === 'PAID', 'January is not Paid');
    return 'PAID through the real lifecycle (the Officer was refused approve and the Admin refused submit)';
  });
  const janState = () => q(`select r.status || '|' || r.approved_revision_id || '|' || v.payload_checksum || '|' || (select count(*) from payroll_run_event e where e.run_id = r.id) || '|' || (select count(*) from payment_record p where p.run_id = r.id) from payroll_run r join payroll_revision v on v.id = r.approved_revision_id where r.wage_month = '2026-01-01'`);
  const janBefore = janState();
  const rev = janBefore.split('|')[1];
  // the run-detail page, the employee breakdown page and their endpoints: loaded as the Admin; a failing request is captured with the backend's own log
  const januaryLoads = async (label) => {
    const urls = [M, `${M}/employees/${person.employee.empId}`, `${M}/revisions`];
    for (const u of urls) {
      const r = await api('GET', u);
      if (r.status !== 200) {
        const logs = compose(['logs', '--no-color', '--no-log-prefix', 'backend', '--tail', '200'], { allowFail: true }).raw;
        const at = logs.search(/(?:Exception|Error)[^\n]*\n(?:\s+at [^\n]*\n){1,6}/);
        captured.push({ label, request: `GET ${u}`, status: r.status, body: JSON.stringify(r.json).slice(0, 300), log: at >= 0 ? logs.slice(Math.max(0, at - 200), at + 900) : logs.slice(-900) });
        throw new Error(`${label}: GET ${u} returned ${r.status} ${JSON.stringify(r.json).slice(0, 200)}`);
      }
      if (u === M) expect(JSON.stringify(r.json).includes('PAID'), `${label}: run detail does not say PAID`);
      if (u.endsWith('/revisions')) expect(r.json.revisions[0].id === rev && r.json.revisions[0].payloadChecksum === janBefore.split('|')[2], `${label}: the approved revision or checksum differs`);
    }
    await page.goto(`${APP}/payroll/2026-01`);
    await page.getByRole('heading', { name: 'Payroll 2026-01', level: 1, exact: true }).waitFor({ timeout: 30000 });
    await page.getByRole('heading', { name: 'Run', level: 2, exact: true }).waitFor({ timeout: 30000 });
    expect(await page.getByRole('alert').count() === 0, `${label}: the run-detail page shows an error`);
    await page.goto(`${APP}/payroll/2026-01/employees/${person.employee.empId}`);
    await page.getByRole('heading', { name: person.employee.name, level: 1, exact: true }).waitFor({ timeout: 30000 });
    expect(await page.getByRole('alert').count() === 0, `${label}: the employee breakdown page shows an error`);
    return `run detail and employee breakdown: 3 endpoints 200 and both pages render; approved revision ${rev.slice(0, 8)}…, checksum ${janBefore.split('|')[2].slice(0, 8)}…`;
  };
  await check('BEFORE the restart: the run-detail page and the employee breakdown load, and the approved revision and checksum are those the database holds', async () => januaryLoads('before'));

  // ---- the bilingual PDF: the document worker was enabled at provision (documents_worker_kv); it renders after payment is recorded ----
  const employeeSession = await signIn('employee');
  const janRunId = q("select id from payroll_run where wage_month = '2026-01-01'");
  let pdfLatency = null;
  const pdfChecks = async (label) => {
    try {
      const t0 = Date.now();
      await waitFor(() => q(`select status from payslip_document where run_id = '${janRunId}' and employee_id = '${person.employee.empId}'`) === 'READY', 'the payslip PDF to become READY (document worker)', 420000);
      pdfLatency = Math.round((Date.now() - t0) / 1000);
    } catch (e) {
      const docs = q(`select status || '|candidate=' || (candidate_attempt_token is not null) || '|glossary=' || coalesce(candidate_glossary_version_id, '') from payslip_document where run_id = '${janRunId}' and employee_id = '${person.employee.empId}'`) + ' | released glossaries: ' + q('select count(*) from payslip_glossary_version');
      const jobs = q("select status || '|' || attempts || '|' || coalesce(last_error_code, '') || '|' || next_attempt_at from document_job order by created_at");
      const logs = compose(['logs', '--no-color', '--no-log-prefix', 'backend', '--tail', '120'], { allowFail: true }).raw;
      const flag = compose(['exec', '-T', 'backend', 'printenv', 'HRPAYROLL_DOCUMENTS_WORKER_ENABLED'], { allowFail: true }).out.trim();
      captured.push({ label, request: 'payslip PDF generation', status: 0, body: `payslip_document=${docs}; document_job=${jobs}; worker flag in the container=${flag}`, log: logs.split('\n').filter((l) => /document|payslip|render|Exception|ERROR|WARN/i.test(l)).slice(-25).join('\n') });
      throw e;
    }
    const list = await employeeSession.api('GET', '/api/me/payslips');
    expect(list.status === 200 && list.json.payslips.some((p) => p.runId === janRunId && p.documentStatus === 'READY'), `${label}: payslip list ${list.status} ${JSON.stringify(list.json).slice(0, 200)}`);
    const dl = await employeeSession.page.evaluate(async (rid) => {
      const me = await (await fetch('/api/auth/me', { credentials: 'same-origin' })).json();
      const r = await fetch(`/api/me/payslips/${rid}/document`, { credentials: 'same-origin', headers: { 'X-Expected-Account': me.userId } });
      const b = await r.arrayBuffer();
      const h = new Uint8Array(await crypto.subtle.digest('SHA-256', b));
      return { status: r.status, type: r.headers.get('content-type'), size: b.byteLength, magic: new TextDecoder().decode(b.slice(0, 5)), sha: [...h].map((x) => x.toString(16).padStart(2, '0')).join('') };
    }, janRunId);
    const [stored, size] = q(`select checksum || '|' || size_bytes from payslip_document where run_id = '${janRunId}' and employee_id = '${person.employee.empId}'`).split('|');
    expect(dl.status === 200 && /application\/pdf/.test(dl.type) && dl.magic === '%PDF-', `${label}: download ${dl.status} ${dl.type} ${dl.magic}`);
    expect(dl.sha === stored && String(dl.size) === size, `${label}: the downloaded bytes do not match the stored checksum and size`);
    const gl = await api('GET', '/api/payroll/glossary-status');
    expect(gl.status === 200 && JSON.stringify(gl.json).includes('PSG-2026-01'), `${label}: glossary status ${gl.status} ${JSON.stringify(gl.json).slice(0, 160)}`);
    return { sha: dl.sha, size: dl.size };
  };
  let pdfBefore;
  await check('PDF: after payment the document worker renders the payslip; the Employee downloads a %PDF whose bytes match the stored checksum and size; the released glossary PSG-2026-01 is in force', async () => {
    pdfBefore = await pdfChecks('before');
    return `READY ${pdfLatency}s after the check began, ${pdfBefore.size} bytes, sha-256 ${pdfBefore.sha.slice(0, 12)}…, glossary PSG-2026-01 (the bilingual text itself is for the owner to open and read)`;
  });
  const explainState = async () => {
    const r = await employeeSession.api('GET', `/api/me/payslips/${janRunId}/explanation`);
    expect(r.status === 200, `explanation GET status=${r.status} ${JSON.stringify(r.json).slice(0, 200)}`);
    return r.json.jobState;
  };
  await check('EXPLANATIONS DEFAULT OFF: the Employee\'s explanation reports UNAVAILABLE (no worker, no provider) and no button is offered', async () => {
    const st = await explainState();
    expect(st === 'UNAVAILABLE', `jobState=${st}`);
    return 'jobState UNAVAILABLE';
  });

  step('ADVANCE to February through the REAL restart stage (stage_rehearsal_clock recreates the backend)');
  let stage;
  await check('the real rehearsal-clock stage re-aims stack.env and recreates the backend (new container, PASS lines, exit 0)', async () => {
    stage = runHostCode('rehearsal-clock', { target: FEB });
    expect(stage.rc === 0 && !/^FAIL /m.test(stage.report), `rc=${stage.rc}\n${stage.report}\n${stage.out.slice(-400)}`);
    expect(/^PASS backend restarted with the rehearsal business clock aimed at/m.test(stage.report), 'no PASS line from the stage');
    const backend2 = idOf();
    expect(backend2 && backend2 !== backend1, 'the backend container was not recreated');
    return `container ${backend1.slice(0, 12)} -> ${backend2.slice(0, 12)}; ${stage.report.trim().split('\n').pop().slice(0, 140)}`;
  });
  let s2;
  await check('AFTER the restart: the same signed-in session reads February business time, a later real time and the SAME deadline', async () => {
    s2 = await snapshot('after', FEB_MS);
    expect(s2.real > s1.real, 'real time did not advance');
    expect(s2.business > s1.business + 20 * 24 * 3600 * 1000, 'business time did not jump to February');
    expect(s2.expires === s1.expires, 'the deadline changed');
    expect(s2.date === '2026-02-27', `business date ${s2.date}`);
    return `business ${new Date(s2.business).toISOString()} (date ${s2.date}), real ${new Date(s2.real).toISOString()}, deadline unchanged`;
  });
  await check('the audit trail records the sequence: STARTED (January) then ADVANCED (February), each with BOTH clocks, the run id, the offset and the deadline', async () => {
    const rows = q("select action || '~' || (summary->>'runId') || '~' || (summary->>'realInstant') || '~' || (summary->>'businessInstant') || '~' || (summary->>'offsetSeconds') || '~' || (summary->>'markerExpiresAt') from audit_event where action like 'REHEARSAL_CLOCK_%' order by occurred_at").split('\n').filter(Boolean).map((l) => l.split('~'));
    expect(rows.length === 2, `rows=${rows.length}`);
    const [a, b] = rows;
    expect(a[0] === 'REHEARSAL_CLOCK_STARTED' && b[0] === 'REHEARSAL_CLOCK_ADVANCED', `actions=${a[0]},${b[0]}`);
    expect(a[1] === RUN_ID && b[1] === RUN_ID, 'run ids');
    const bus = (r) => Date.parse(r[3]), re = (r) => Date.parse(r[2]);
    expect(bus(a) >= JAN_MS && bus(a) < JAN_MS + 6 * 60000, `STARTED business ${a[3]}`);
    expect(bus(b) >= FEB_MS && bus(b) < FEB_MS + 6 * 60000, `ADVANCED business ${b[3]}`);
    expect(re(b) > re(a) && re(a) >= s1.real - 600000 && re(a) <= s1.real + 5000, `real instants ${a[2]} -> ${b[2]}`);
    expect(Number(a[4]) !== Number(b[4]) && Number(a[4]) < 0 && Number(b[4]) < 0, `offsets ${a[4]} / ${b[4]}`);
    expect(Math.abs(Date.parse(a[5]) - s1.expires) < 2000 && a[5] === b[5], 'deadline in the audit');
    return `STARTED real ${a[2]} business ${a[3]}; ADVANCED real ${b[2]} business ${b[3]}`;
  });
  await check('the REAL Paid January revision survived the recreation unchanged (status, approved revision, checksum, events, payment); its run-detail page and employee breakdown load again', async () => {
    expect(janState() === janBefore, `before=${janBefore} after=${janState()}`);
    await januaryLoads('after');
    return `identical, and the run-detail page and employee breakdown load again: ${janBefore.split('|').map((x, i) => (i === 1 || i === 2 ? x.slice(0, 8) + '…' : x)).join('|')}`;
  });

  await check('PDF after the recreation: the same payslip is still READY and downloads byte-identical (the volume survived)', async () => {
    const a = await pdfChecks('after');
    expect(a.sha === pdfBefore.sha && a.size === pdfBefore.size, 'the PDF bytes changed across the recreation');
    return `identical, sha-256 ${a.sha.slice(0, 12)}…`;
  });
  step('OPTIONAL Bedrock Mantle over PostgreSQL delivery: the settings the real explanation_kv writes, applied by the real restart stage (NO provider call is made)');
  await check('with the Mantle settings in stack.env the packaged backend is restarted by the real stage and the Employee\'s explanation becomes available (NOT_REQUESTED); nothing is submitted', async () => {
    const lines = hostFn('explanation_kv', { EXPLANATIONS: 'bedrock-mantle', BEDROCK_REGION: 'eu-west-2', BEDROCK_MODEL_ID: 'openai.gpt-oss-20b' });
    expect(lines.trim().split('\n').length === 6, `lines=${lines}`);
    writeFileSync(STACK_ENV, readFileSync(STACK_ENV, 'utf8') + lines);
    const r = runHostCode('rehearsal-clock', { target: FEB });
    expect(r.rc === 0 && !/^FAIL /m.test(r.report), `rc=${r.rc}\n${r.report}\n${r.out.slice(-300)}`);
    const env = compose(['exec', '-T', 'backend', 'sh', '-c', 'printenv HRPAYROLL_EXPLANATION_WORKER_ENABLED HRPAYROLL_EXPLANATION_BEDROCK_ENABLED HRPAYROLL_EXPLANATION_BEDROCK_REGION HRPAYROLL_EXPLANATION_BEDROCK_MODEL_ID HRPAYROLL_EXPLANATION_BEDROCK_API HRPAYROLL_EXPLANATION_DELIVERY_MODE']).out.trim().split(/\s+/);
    expect(env.join(',') === 'true,true,eu-west-2,openai.gpt-oss-20b,mantle,postgres', `env=${env.join(',')}`);
    const st = await waitFor(async () => (await explainState()) === 'NOT_REQUESTED' && 'NOT_REQUESTED', 'the explanation to become available', 60000);
    const logs = compose(['logs', '--no-color', '--no-log-prefix', 'backend', '--tail', '200'], { allowFail: true }).raw;
    expect(!/bedrock-mantle\.[\w-]+\.api\.aws|AccessDenied|SigV4/i.test(logs), 'the backend log shows a provider call');
    expect(q('select count(*) from payslip_explanation') === '0', 'an explanation record exists although nothing was submitted');
    return `jobState ${st}; the backend env holds worker, Bedrock, region, model, api=mantle, delivery=postgres; payslip_explanation is empty; no provider call`;
  });
  step('EXPIRY: a marker about to expire is accepted at boot; a write is refused after it expires WHILE RUNNING; an expired marker refuses a real startup');
  await check('the owner shortens the marker (migration role) and the real stage restarts the backend inside it', async () => {
    psql('hrpayroll_migrator', "update rehearsal_marker set created_at = now() - interval '2 hours', expires_at = now() + interval '170 seconds' where id = 1");
    const r = runHostCode('rehearsal-clock', { target: FEB });
    expect(r.rc === 0 && !/^FAIL /m.test(r.report), `rc=${r.rc}\n${r.report}\n${r.out.slice(-300)}`);
    return 'boot accepted the 170-second marker';
  });
  const expiresAt = markerExpiry();
  await check('while still valid, the representative write works (the session survived another recreation)', async () => {
    const s = await info();
    expect(s.status === 200, `info ${s.status}`);
    const cur = await api('GET', '/api/payroll/settings');
    const r = await api('PUT', '/api/payroll/settings', { employerName: 'Rehearsal Sdn Bhd (synthetic)', workJurisdiction: 'SELANGOR', version: cur.json.version });
    expect(r.status === 200, `write status=${r.status}`);
    settingsVersion = r.json.version;
    return `status 200 (settings version ${settingsVersion})`;
  });
  let auditBefore, settingsBefore;
  await check('after the real-time expiry, WHILE THE BACKEND KEEPS RUNNING, the same write is refused with 503 and nothing is written or read on real time', async () => {
    await waitFor(() => Date.now() > expiresAt + 3000, 'the marker to expire', 240000);
    expect(idOf() !== '', 'the backend is not running');
    auditBefore = q('select count(*) from audit_event');
    settingsBefore = q('select version from company_payroll_settings where id = 1');
    const w = await api('PUT', '/api/payroll/settings', { employerName: 'Rehearsal Sdn Bhd (synthetic)', workJurisdiction: 'SELANGOR', version: Number(settingsBefore) });
    expect(w.status === 503, `write status=${w.status} ${JSON.stringify(w.json).slice(0, 200)}`);
    expect(/rehearsal window has ended/i.test(JSON.stringify(w.json)), `body=${JSON.stringify(w.json).slice(0, 200)}`);
    const i = await info();
    expect(i.status === 503, `info status=${i.status}`);
    expect(q('select version from company_payroll_settings where id = 1') === settingsBefore && q('select count(*) from audit_event') === auditBefore, 'the refused write changed data');
    expect(q("select count(*) from payroll_run where created_at > now() - interval '1 minute'") === '0', 'a run was created on real time');
    return 'PUT /api/payroll/settings: 503 "rehearsal window has ended"; GET /api/system/info: 503; settings version and audit count unchanged';
  });
  await check('authentication still works on operational time (the proxy and /api/auth/mode answer; the backend process stays up)', async () => {
    const mode = await appGet('/api/auth/mode');
    expect(mode.status === 200, `mode ${mode.status}`);
    const state = docker(['inspect', '-f', '{{.State.Status}}', idOf()]).stdout.trim();
    expect(state === 'running', `backend state=${state}`);
    return 'mode 200; backend running (it refuses business operations instead of falling back to real time)';
  });
  await check('a REAL startup with the expired marker is refused: the real stage fails, and the backend logs the reason and does not become healthy', async () => {
    const r = runHostCode('rehearsal-clock', { target: FEB });
    expect(r.rc !== 0 && /^FAIL backend restart for the rehearsal clock/m.test(r.report), `rc=${r.rc}\n${r.report}`);
    const logs = compose(['logs', '--no-color', '--no-log-prefix', 'backend'], { allowFail: true }).raw;
    expect(/Refusing to start: the rehearsal marker has expired/.test(logs), 'the backend log does not show the expiry refusal');
    const state = docker(['inspect', '-f', '{{.State.Status}}|{{.State.ExitCode}}', idOf()]).stdout.trim();
    expect(!/^running\|/.test(state) || /unhealthy|starting/.test(docker(['inspect', '-f', '{{.State.Health.Status}}', idOf()]).stdout), `state=${state}`);
    expect(!Object.values(secrets).some((v) => logs.includes(v)), 'a secret appeared in the backend log');
    return `stage exit ${r.rc} with FAIL; backend: "Refusing to start: the rehearsal marker has expired"; container state ${state}`;
  });
  await check('no secret appears in any service log', async () => {
    const all = compose(['logs', '--no-color'], { allowFail: true }).raw;
    const hits = Object.entries(secrets).filter(([, v]) => all.includes(v)).map(([k]) => k);
    expect(hits.length === 0, `found: ${hits.join(',')}`);
    return `0 of ${Object.keys(secrets).length} secrets`;
  });
  exitCode = results.every((r) => r.ok) ? 0 : 1;
} catch (e) {
  record('script error', false, redact(String(e.stack ?? e).split('\n').slice(0, 3).join(' | ')).slice(0, 600));
} finally {
  await teardown();
  const failed = results.filter((r) => !r.ok);
  for (const c of captured) console.log(`\nCAPTURED FAILING REQUEST (${c.label}): ${c.request} -> ${c.status} ${c.body}\n${redact(c.log)}`);
  console.log(`\n${results.length - failed.length}/${results.length} checks passed.`);
  writeFileSync(path.join(OUT, 'clock-report.json'), JSON.stringify({ at: new Date().toISOString(), runId: RUN_ID, results }, null, 2));
  console.log('\nREAL components: the shipped hosted backend, migrate, operator and frontend images; hosted,rehearsal profiles; Flyway V22; PostgreSQL 16 with TLS; the packaged proxy; the SPA; the host-stage code '
    + '(rehearsal_offset, rehearsal_set_target, stage_rehearsal_clock) and the provision stage\'s marker SQL; Compose recreate; Chrome.');
  console.log('STAND-INS: the identity provider (HostedRehearsalStub); aws (the stage\'s report upload only); the local Compose overlay (docker-compose.hosted-rehearsal.yml) and a named volume in place of /srv/hrp/documents; '
    + 'SQL standing in for January\'s UI lifecycle; the demo host\'s SSM/S3/EC2 layers (not run).');
  process.exit(exitCode);
}
