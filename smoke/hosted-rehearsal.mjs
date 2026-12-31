// Rehearses the HOSTED Compose stack locally (docs/hosted-containers.md): disposable PostgreSQL, the explicit one-shot setup commands,
// the hosted backend in its own container, the HTTPS proxy, the existing provider stub (HostedRehearsalStub, test code on the host), and
// the real-browser flow from smoke/checks.mjs through the proxy. TEST-ONLY, local, synthetic data; no AWS, no real provider.
// Usage: node hosted-rehearsal.mjs [--keep]    (--keep leaves the stack running; see the docs for stop and cleanup)
// Everything generated (secrets, certificate, logs, report) lives under .local/hosted-rehearsal/ (git-ignored). The report holds
// check names, flags, counts and statuses only: never a secret, cookie value, code, state, token or subject.
import { spawn, spawnSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { chromium } from 'playwright-core';
import { chmodSync, copyFileSync, createWriteStream, existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import http from 'node:http';
import https from 'node:https';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { runChecks } from './checks.mjs';
import { chromeTrustArg, trustOnly } from './tls-trust.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const OUT = path.join(ROOT, '.local', 'hosted-rehearsal');
const WIN = process.platform === 'win32';
const KEEP = process.argv.includes('--keep');
const PROJECT = 'hrpayroll-hosted-rehearsal';
const APP = 'https://app.localhost:8443';
const IDP_HOST = 'idp.rehearsal.test';
const TRUSTED_CERT = path.join(OUT, 'trust', 'cert.pem');                 // the generated throwaway certificate (app and provider stub names): the only one trusted
const IDP = `https://${IDP_HOST}:8443`;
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
const record = (name, ok, detail = '') => {
  results.push({ name, ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  -- ' + detail : ''}`);
};
const check = async (name, fn) => {
  try { const d = await fn(); record(name, true, typeof d === 'string' ? d : ''); } catch (e) { record(name, false, redact(String(e.message ?? e).split('\n')[0]).slice(0, 300)); }
};
const expect = (cond, message) => { if (!cond) throw new Error(message); };

const compose = (args, { env = {}, input, allowFail = false, timeout } = {}) => {
  const r = spawnSync('docker', ['compose', '-p', PROJECT, '-f', 'docker-compose.hosted.yml', '-f', 'docker-compose.hosted-rehearsal.yml',
    '--env-file', path.join(OUT, 'hosted.env'), '--profile', 'setup', '--profile', 'ops', ...args],
  { cwd: ROOT, encoding: 'utf8', input, env: { ...process.env, ...env }, maxBuffer: 64 * 1024 * 1024, timeout });
  if (r.status !== 0 && !allowFail) throw new Error(`docker compose ${args.slice(0, 3).join(' ')} failed (${r.status}): ${redact(r.stderr || r.stdout).slice(-600)}`);
  const raw = `${r.stdout}
${r.stderr}`;                                // unredacted: only ever searched in memory for the log checks
  if (args[0] === 'run') oneShotOutput += raw;
  return { status: r.status, out: redact(r.stdout), err: redact(r.stderr), raw };
};
let oneShotOutput = '';
const docker = (args, opts = {}) => spawnSync('docker', args, { encoding: 'utf8', ...opts });

const stubCall = (stubPort) => (p) => new Promise((resolve, reject) => {
  http.get({ host: '127.0.0.1', port: stubPort, path: p }, (res) => {
    let body = '';
    res.on('data', (d) => (body += d));
    res.on('end', () => (res.statusCode === 200 ? resolve(body) : reject(new Error(`stub ${p.split('?')[0]} -> ${res.statusCode}`))));
  }).on('error', reject);
});

const appGet = (pathname) => new Promise((resolve, reject) => {          // loopback with the app's Host header; trusts only the generated certificate and checks it against app.localhost
  const req = https.request({ host: '127.0.0.1', port: 8443, path: pathname, headers: { Host: 'app.localhost:8443' }, ...trustOnly(TRUSTED_CERT, 'app.localhost') }, (res) => {
    let body = '';
    res.on('data', (d) => (body += d));
    res.on('end', () => resolve({ status: res.statusCode, body, type: res.headers['content-type'] ?? '' }));
  });
  req.on('error', reject);
  req.end();
});

async function waitFor(fn, what, ms) {
  const end = Date.now() + ms;
  while (Date.now() < end) { try { const v = await fn(); if (v) return v; } catch { /* keep waiting */ } await sleep(1000); }
  throw new Error(`timed out waiting for ${what}`);
}

// ---- operator one-shot: values go through the process environment, never a command line --------------------------------------
let stubControl;
const operator = (command, role, extra = {}, override = {}) => {
  const env = {
    APP_HOSTED_OPERATOR_COMMAND: command, APP_HOSTED_OPERATOR_EVIDENCE_CODES: 'EVD_SMOKE', APP_HOSTED_OPERATOR_LABEL: 'smoke-operator',
    APP_HOSTED_OPERATOR_EVIDENCE_CODE: 'EVD_SMOKE', APP_HOSTED_OPERATOR_ATTESTATION_REFERENCE: 'SMOKE-RUN', APP_HOSTED_OPERATOR_CONFIRMED: 'true', ...extra,
  };
  return stubControl(`/control/subject?role=${role}`).then((subject) => {
    const r = compose(['run', '--rm', '-T', 'operator'], { env: { ...env, APP_HOSTED_OPERATOR_SUBJECT: subject.trim(), ...override }, allowFail: true });
    const line = /command=[\w-]+ (?:result=\w+|refused reason=\w+)/.exec(r.raw)?.[0];          // the command's one result line, inside a log line
    const email = env.APP_HOSTED_OPERATOR_ADMIN_EMAIL ?? extra.APP_HOSTED_OPERATOR_ADMIN_EMAIL;
    return { status: r.status, raw: r.raw, line: line ?? '(no result line)', leaked: r.raw.includes(subject.trim()) || (email ? r.raw.includes(email) : false) };
  });
};

let stubProc = null;
let payBrowser = null;
async function teardown() {
  try { await payBrowser?.close(); } catch { /* best effort */ }
  if (KEEP) { console.log(`\n--keep: the stack is still running (project ${PROJECT}); see docs/hosted-containers.md for stop and cleanup.`); }
  else { try { compose(['down', '-v', '--remove-orphans'], { allowFail: true }); } catch { /* best effort */ } }
  if (stubProc) {
    writeFileSync(path.join(OUT, 'stub-stop'), 'stop');
    const exited = await Promise.race([new Promise((r) => stubProc.on('exit', () => r(true))), sleep(60000).then(() => false)]);
    if (!exited) stubProc.kill();
  }
  if (!KEEP) rmSync(path.join(OUT, 'hosted.env'), { force: true });          // the generated secrets do not outlive the run
}

mkdirSync(OUT, { recursive: true });
for (const f of ['stub-ready.json', 'stub-stop']) rmSync(path.join(OUT, f), { force: true });
const need = (c, m) => { if (!c) { console.error(`prerequisite missing: ${m}`); process.exit(2); } };
need(existsSync(browserPath), `Chrome at ${browserPath} (set SMOKE_BROWSER)`);
need(docker(['compose', 'version']).status === 0, 'Docker with the compose plugin');
need(spawnSync('openssl', ['version']).status === 0, 'openssl on PATH');

let exitCode = 1;
try {
  step('generate synthetic secrets, a throwaway certificate and the environment file (all under .local/hosted-rehearsal/)');
  const tls = path.join(OUT, 'tls');
  const trust = path.join(OUT, 'trust');
  mkdirSync(tls, { recursive: true });
  mkdirSync(trust, { recursive: true });
  const cert = spawnSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', path.join(tls, 'privkey.pem'), '-out', path.join(tls, 'fullchain.pem'),
    '-days', '2', '-subj', '/CN=app.localhost', '-addext', `subjectAltName=DNS:app.localhost,DNS:${IDP_HOST}`], { encoding: 'utf8' });
  need(cert.status === 0, `openssl req failed: ${cert.stderr}`);
  chmodSync(path.join(tls, 'privkey.pem'), 0o644);                          // the proxy runs as uid 101; this key is throwaway
  copyFileSync(path.join(tls, 'fullchain.pem'), path.join(trust, 'cert.pem'));
  // Database TLS: a test CA that signs the server certificate for db.rehearsal.test, and a second, unrelated CA for the negative proofs.
  const dbtls = path.join(OUT, 'dbtls'), dbca = path.join(OUT, 'dbca'), dbcaWrong = path.join(OUT, 'dbca-wrong');
  for (const d of [dbtls, dbca, dbcaWrong]) mkdirSync(d, { recursive: true });
  const ssl = (args) => { const r = spawnSync('openssl', args, { encoding: 'utf8' }); need(r.status === 0, `openssl ${args[0]} failed: ${r.stderr}`); };
  const caReq = (name, outDir) => ssl(['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', path.join(OUT, `${name}.key`), '-out', path.join(outDir, 'ca.pem'),
    '-days', '2', '-subj', `/CN=${name}`, '-addext', 'basicConstraints=critical,CA:TRUE', '-addext', 'keyUsage=critical,keyCertSign,cRLSign']);
  caReq('rehearsal-db-ca', dbca);
  caReq('unrelated-ca', dbcaWrong);
  ssl(['req', '-newkey', 'rsa:2048', '-nodes', '-keyout', path.join(dbtls, 'server.key'), '-out', path.join(OUT, 'server.csr'), '-subj', '/CN=db.rehearsal.test']);
  writeFileSync(path.join(OUT, 'server.ext'), ['subjectAltName=DNS:db.rehearsal.test', 'basicConstraints=CA:FALSE', 'extendedKeyUsage=serverAuth', ''].join(String.fromCharCode(10)));
  ssl(['x509', '-req', '-in', path.join(OUT, 'server.csr'), '-CA', path.join(dbca, 'ca.pem'), '-CAkey', path.join(OUT, 'rehearsal-db-ca.key'), '-CAcreateserial',
    '-out', path.join(dbtls, 'server.crt'), '-days', '2', '-extfile', path.join(OUT, 'server.ext')]);
  for (const d of [dbtls, dbca, dbcaWrong]) for (const f of ['server.key', 'server.crt', 'ca.pem']) if (existsSync(path.join(d, f))) chmodSync(path.join(d, f), 0o644);
  const envLines = {
    HOSTED_DB_HOST: 'db.rehearsal.test', HOSTED_DB_CA_DIR: posix(dbca), HOSTED_DB_NAME: 'hrpayroll_hosted', HOSTED_MIGRATION_USER: 'hrpayroll_migrator',
    HOSTED_TLS_DIR: posix(tls), ...secrets, APP_HOSTED_ISSUER: `${IDP}/pool-1`, APP_HOSTED_CLIENT_ID: 'rehearsal-client-id', APP_HOSTED_APP_ORIGIN: APP,
    APP_HOSTED_REDIRECT_URI: `${APP}/api/auth/hosted/callback`, APP_HOSTED_AUTHORIZE_ENDPOINT: `${IDP}/authorize`, APP_HOSTED_TOKEN_ENDPOINT: `${IDP}/token`,
    APP_HOSTED_REVOCATION_ENDPOINT: `${IDP}/revoke`, APP_HOSTED_LOGOUT_ENDPOINT: `${IDP}/logout`, APP_HOSTED_SIGNED_OUT_URI: `${APP}/login`,
    APP_HOSTED_DISCOVERY_URI: `${IDP}/pool-1/.well-known/openid-configuration`, APP_HOSTED_JWKS_URI: `${IDP}/pool-1/jwks`,
  };
  writeFileSync(path.join(OUT, 'hosted.env'), Object.entries(envLines).map(([k, v]) => `${k}=${v}`).join('\n') + '\n');

  step('build the images (backend runtime, migrate, frontend)');
  compose(['build', 'backend', 'migrate', 'provision-maintenance', 'operator', 'cleanup', 'frontend']);
  rmSync(path.join(trust, 'truststore.jks'), { force: true });
  {                                                                          // trust store for the throwaway certificate (stub-specific, test-only)
    const r = docker(['run', '--rm', '--user', '0:0', '--entrypoint', 'keytool', '-v', `${posix(trust)}:/trust`, 'hrpayroll-hosted-backend:local',
      '-importcert', '-noprompt', '-alias', 'rehearsal', '-file', '/trust/cert.pem', '-keystore', '/trust/truststore.jks', '-storepass', 'changeit']);
    need(r.status === 0, `keytool failed: ${r.stderr}`);
  }

  step('start the provider stub (HostedRehearsalStub, test code on the host)');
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

  // ---- database setup order ---------------------------------------------------------------------------------------------------
  step('disposable PostgreSQL (step 0 runs in its init script), then the explicit one-shot commands');
  compose(['up', '-d', '--wait', 'postgres']);
  await check('step 0: the migration account is a non-superuser that owns the hosted database', async () => {
    const r = compose(['exec', '-T', 'postgres', 'psql', '-U', 'rehearsal_admin', '-d', 'postgres', '-At', '-c',
      "select rolsuper::text || ',' || rolcreaterole::text || ',' || (select pg_get_userbyid(datdba) from pg_database where datname = 'hrpayroll_hosted') from pg_roles where rolname = 'hrpayroll_migrator'"]);
    expect(r.out.trim() === 'false,true,hrpayroll_migrator', `got ${r.out.trim()}`);
    return 'hrpayroll_migrator: not superuser, CREATEROLE, owns hrpayroll_hosted';
  });
  await check('step 1 migrate (one-shot): runtime role, then Flyway', async () => {
    const r = compose(['run', '--rm', '-T', 'migrate']);
    expect(r.out.includes('migrate: done'), 'migrate did not finish');
    return 'exit 0';
  });
  await check('step 2 provision-maintenance (one-shot): cleanup role login', async () => {
    const r = compose(['run', '--rm', '-T', 'provision-maintenance']);
    expect(r.out.includes('hrpayroll_maint role is provisioned'), 'not provisioned');
    return 'exit 0';
  });
  await check('operator one-shot provisions the first Admin (output has no subject or email)', async () => {
    const r = await operator('provision-admin', 'admin', { APP_HOSTED_OPERATOR_ADMIN_EMAIL: 'admin@example.invalid', APP_HOSTED_OPERATOR_DISPLAY_NAME: 'Smoke Admin' });
    expect(r.status === 0 && r.line === 'command=provision-admin result=CREATED', `status=${r.status} line=${r.line}`);
    expect(!r.leaked, 'the output contains the subject or email');
    return r.line;
  });


  // ---- database TLS: right CA and host name connect (every step above ran that way); a wrong CA or host name is refused -----------------
  const wrongCa = { HOSTED_DB_CA_DIR: posix(dbcaWrong) };
  const wrongHost = { HOSTED_DB_HOST: 'postgres' };                          // resolves, but is not a name on the server certificate
  const tlsMessage = /certificate|verif|SSL|PKIX|host ?name|subject alternative/i;
  const refusedByTls = (r, what) => {
    expect(r.status !== 0, `${what} was NOT refused`);
    expect(tlsMessage.test(r.raw), `${what} failed, but not with a TLS verification message`);
    expect(!Object.values(secrets).some((v) => r.raw.includes(v)), `${what} printed a secret`);
  };
  const run1 = (svc, env, extraArgs = []) => compose(['run', '--rm', '-T', ...extraArgs, svc], { env, allowFail: true, timeout: 240000 });
  await check('database TLS, psql role-provisioning steps (runtime via migrate, maintenance): refuse a wrong CA, a wrong host name and a weaker mode', async () => {
    expect(run1('provision-maintenance', {}).status === 0, 'maintenance step with the right CA and host name failed');
    for (const svc of ['migrate', 'provision-maintenance']) {
      refusedByTls(run1(svc, wrongCa), `${svc} with a wrong CA`);
      refusedByTls(run1(svc, wrongHost), `${svc} with a wrong host name`);
      const weak = run1(svc, {}, ['-e', 'PGSSLMODE=prefer']);
      expect(weak.status === 1 && /needs PGSSLMODE=verify-full/.test(weak.raw), `${svc} accepted PGSSLMODE=prefer`);
    }
    return 'right CA + host: connected (the runtime step is the migrate run above). Wrong CA, wrong host: refused with a TLS verification error. PGSSLMODE=prefer: refused before connecting';
  });
  const flyway = (env, extra = []) => compose(['run', '--rm', '-T', ...extra, 'migrate', 'flyway'], { env, allowFail: true, timeout: 240000 });
  await check('database TLS, Flyway: connects with the right CA and host name; refuses a wrong CA, a wrong host name and a weaker mode', async () => {
    const ok = flyway({});
    expect(ok.status === 0 && ok.raw.includes('migrate: done'), `flyway-only run with the right CA failed (${ok.status})`);
    refusedByTls(flyway(wrongCa), 'Flyway with a wrong CA');
    refusedByTls(flyway(wrongHost), 'Flyway with a wrong host name');
    const weak = flyway({}, ['-e', 'PGSSLMODE=prefer']);
    expect(weak.status === 1 && /needs PGSSLMODE=verify-full/.test(weak.raw), 'Flyway accepted PGSSLMODE=prefer');
    return 'migrate flyway (sslmode=verify-full + sslrootcert in the JDBC URL): right CA + host connected; wrong CA, wrong host: refused (pgjdbc); weaker mode: refused before connecting';
  });
  await check('database TLS, JDBC consumers operator, cleanup and web: refuse a wrong CA and a wrong host name', async () => {
    for (const [what, o] of [['wrong CA', wrongCa], ['wrong host name', wrongHost]]) {
      const op = await operator('provision-admin', 'admin', { APP_HOSTED_OPERATOR_ADMIN_EMAIL: 'admin@example.invalid', APP_HOSTED_OPERATOR_DISPLAY_NAME: 'Smoke Admin' }, o);
      refusedByTls({ status: op.status, raw: op.raw }, `operator with a ${what}`);
      refusedByTls(run1('cleanup', o), `cleanup with a ${what}`);
      refusedByTls(compose(['run', '--rm', '-T', '--no-deps', 'backend'], { env: o, allowFail: true, timeout: 240000 }), `the web application with a ${what}`);
    }
    return 'operator, cleanup and the web application (all JDBC, sslmode=verify-full): refused with a TLS verification error for both a wrong CA and a wrong host name; the right settings connected in the steps before and after';
  });

  // ---- the stack ----------------------------------------------------------------------------------------------------------------
  step('start the hosted application (default flags: worker off) behind the HTTPS proxy');
  compose(['up', '-d', '--wait', 'backend', 'frontend', 'proxy']);

  await check('only the HTTPS proxy publishes a port, on loopback', async () => {
    const r = docker(['ps', '--filter', `label=com.docker.compose.project=${PROJECT}`, '--format', '{{.Label "com.docker.compose.service"}}|{{.Ports}}']);
    const published = r.stdout.split(/\r?\n/).filter(Boolean).map((l) => l.split('|')).filter(([, ports]) => ports.includes('->'));
    expect(published.length === 1 && published[0][0] === 'proxy' && published[0][1].startsWith('127.0.0.1:8443->8443'), `published=${published.map((p) => p[0] + ':' + p[1]).join(' ')}`);
    return 'proxy 127.0.0.1:8443->8443; postgres, backend and frontend publish nothing';
  });
  await check('each service receives only its own credentials (variable names from the resolved Compose model; values never read)', async () => {
    const model = JSON.parse(compose(['config', '--format', 'json']).out);
    const names = (s) => Object.keys(model.services[s].environment ?? {});
    const forbidden = {
      backend: ['POSTGRES_PASSWORD', 'HOSTED_MIGRATION_PASSWORD', 'MAINT_DB_PASSWORD', 'APP_SEED_ENABLED', 'APP_AUTH_LOCAL_JWT_SECRET'],
      migrate: ['MAINT_DB_PASSWORD', 'APP_HOSTED_CLIENT_SECRET', 'APP_HOSTED_PKCE_KEY', 'APP_HOSTED_CSRF_KEY'],
      'provision-maintenance': ['APP_DB_PASSWORD', 'APP_HOSTED_CLIENT_SECRET', 'APP_HOSTED_PKCE_KEY', 'APP_HOSTED_CSRF_KEY'],
      operator: ['POSTGRES_PASSWORD', 'MAINT_DB_PASSWORD', 'APP_HOSTED_CLIENT_SECRET', 'APP_HOSTED_PKCE_KEY', 'APP_HOSTED_CSRF_KEY'],
      cleanup: ['APP_DB_PASSWORD', 'POSTGRES_PASSWORD', 'APP_HOSTED_CLIENT_SECRET', 'APP_HOSTED_PKCE_KEY', 'APP_HOSTED_CSRF_KEY'],
      frontend: ['DB_PASSWORD', 'APP_HOSTED_CLIENT_SECRET'],
      proxy: ['DB_PASSWORD', 'APP_HOSTED_CLIENT_SECRET'],
    };
    for (const [svc, bad] of Object.entries(forbidden)) {
      const leaked = bad.filter((n) => names(svc).includes(n));
      expect(leaked.length === 0, `${svc} receives ${leaked.join(',')}`);
    }
    expect(model.services.migrate.environment.POSTGRES_USER === 'hrpayroll_migrator' && model.services.cleanup.environment.DB_USERNAME === 'hrpayroll_maint'
      && model.services.backend.environment.DB_USERNAME === 'hrpayroll_app' && model.services.operator.environment.DB_USERNAME === 'hrpayroll_app', 'database accounts per service');
    return 'migrate/provision-maintenance: migration account; backend/operator: hrpayroll_app; cleanup: hrpayroll_maint; no cross-credentials';
  });
  await check('one origin: the SPA and the API answer on the proxy; the backend runs the hosted profile as uid 10001', async () => {
    const page = await appGet('/employees');
    const mode = await appGet('/api/auth/mode');
    expect(page.status === 200 && page.type.startsWith('text/html'), `spa status=${page.status}`);
    expect(mode.status === 200 && JSON.parse(mode.body).mode === 'hosted', `mode status=${mode.status}`);
    const uid = compose(['exec', '-T', 'backend', 'id', '-u']).out.trim();
    expect(uid === '10001', `uid=${uid}`);
    const flag = compose(['exec', '-T', 'backend', 'sh', '-c', 'printenv HRPAYROLL_DOCUMENTS_WORKER_ENABLED; env | grep -c "^APP_SEED" || true']).out.trim().split(/\s+/);
    expect(flag[0] === 'false' && flag[1] === '0', `worker=${flag[0]} seedVars=${flag[1]}`);
    return 'GET /employees (HTML) and GET /api/auth/mode (hosted) on https://app.localhost:8443; worker off; no seed variables';
  });

  await check('every database session of the running web application uses TLS (pg_stat_ssl)', async () => {
    const r = compose(['exec', '-T', 'postgres', 'psql', '-U', 'rehearsal_admin', '-d', 'postgres', '-At', '-c',
      "select count(*) filter (where s.ssl) || ',' || count(*) filter (where not s.ssl) from pg_stat_ssl s join pg_stat_activity a on a.pid = s.pid where a.usename = 'hrpayroll_app' and a.datname = 'hrpayroll_hosted'"]);
    const [tls, plain] = r.out.trim().split(',').map(Number);
    expect(tls > 0 && plain === 0, `tls=${tls} plaintext=${plain}`);
    return `${tls} hrpayroll_app sessions, all TLS, none plaintext`;
  });

  // ---- browser flow through the proxy -------------------------------------------------------------------------------------------
  step('browser flow through the proxy (smoke/checks.mjs)');
  let adminRepeat = '';
  const control = async (p) => {
    if (p === '/control/provision-admin') {
      adminRepeat = (await operator('provision-admin', 'admin', { APP_HOSTED_OPERATOR_ADMIN_EMAIL: 'admin@example.invalid', APP_HOSTED_OPERATOR_DISPLAY_NAME: 'Smoke Admin' })).line.split('result=')[1] ?? '';
      return adminRepeat;
    }
    if (p === '/control/link-officer') return (await operator('link-officer', 'officer')).line.split('result=')[1] ?? '';
    if (p === '/control/expire-sessions') {
      // Past the idle limit: all three times move together. Owner only, guard off for the one statement; disposable database.
      const r = compose(['exec', '-T', 'postgres', 'psql', '-U', 'rehearsal_admin', '-d', 'hrpayroll_hosted', '-v', 'ON_ERROR_STOP=1', '-c',
        "BEGIN; ALTER TABLE auth_session DISABLE TRIGGER auth_session_update_guard; UPDATE auth_session SET created_at = created_at - interval '31 minutes', last_seen_at = last_seen_at - interval '31 minutes', expires_at = expires_at - interval '31 minutes' WHERE revoked_at IS NULL; ALTER TABLE auth_session ENABLE TRIGGER auth_session_update_guard; COMMIT;"]);
      return `expired=${/UPDATE (\d+)/.exec(r.out)?.[1] ?? 0}`;
    }
    return stubControl(p);
  };
  const browser = await runChecks({ browserPath, control, app: APP, idp: IDP, launchArgs: [`--host-resolver-rules=MAP ${IDP_HOST} 127.0.0.1`], trustedCert: TRUSTED_CERT });
  for (const r of browser.results) results.push({ ...r, name: `browser: ${r.name}` });
  await check('repeating the Admin provisioning command changed nothing (NO_CHANGE)', async () => {
    expect(adminRepeat === 'NO_CHANGE', `repeat result=${adminRepeat}`);
    return 'second provision-admin run: NO_CHANGE';
  });

  // ---- logs ---------------------------------------------------------------------------------------------------------------------
  step('log checks');
  const logs = compose(['logs', '--no-color', '--no-log-prefix', 'proxy']).raw;
  const allLogs = compose(['logs', '--no-color']).raw + oneShotOutput;
  await check('proxy log shows the callback by path only: no query string, code, state or credentials', async () => {
    const lines = logs.split(/\r?\n/).filter(Boolean);
    const cb = lines.filter((l) => l.includes('"GET /api/auth/hosted/callback"'));
    expect(cb.length >= 1 && cb.some((l) => / 302 /.test(l)), `callback lines=${cb.length}`);              // the callback must appear, or this check proves nothing
    const logged = lines.filter((l) => /^\S+ \[[^\]]+\] "/.test(l) || /^\d{4}\/\d\d\/\d\d /.test(l));      // access and error lines (not the image's start-up banner)
    const withQuery = logged.filter((l) => /\?|code=|state=|Bearer |Authorization|Cookie/i.test(l));
    expect(withQuery.length === 0, `${withQuery.length} proxy lines contain a query or credential marker`);
    const leaked = browser.sensitive.filter((v) => v.length >= 8 && allLogs.includes(v)).length;
    expect(leaked === 0, `${leaked} captured code/state/session/XSRF values appear in service logs`);
    return `${cb.length} callback lines (path and status only); 0 query/credential markers; 0 of ${browser.sensitive.length} captured values in any service log`;
  });
  await check('no generated secret appears in any service or one-shot log', async () => {
    const hits = Object.entries(secrets).filter(([, v]) => allLogs.includes(v)).map(([k]) => k);
    expect(hits.length === 0, `found in logs: ${hits.join(',')}`);
    expect(/CREATE TABLE/.test(allLogs), 'the database log did not record DDL, so this check would prove nothing');
    return `0 of ${Object.keys(secrets).length} secrets found, with the database logging every DDL statement (log_statement=ddl; Flyway's CREATE TABLEs are in the log)`;
  });

  // ---- cleanup command -----------------------------------------------------------------------------------------------------------
  await check('cleanup one-shot runs as hrpayroll_maint', async () => {
    const r = compose(['run', '--rm', '-T', 'cleanup']);
    const line = /command=cleanup[^\r\n]*/.exec(r.raw)?.[0];
    expect(line && line.endsWith('complete=true'), `line=${line}`);
    return line;
  });

  // ---- payslip volume -------------------------------------------------------------------------------------------------------------
  step('payslip volume: worker enabled explicitly, then backend recreation');
  const volume = `${PROJECT}_documents`;
  const id = () => docker(['ps', '-q', '--filter', `label=com.docker.compose.project=${PROJECT}`, '--filter', 'label=com.docker.compose.service=backend']).stdout.trim();
  const before = id();
  compose(['up', '-d', '--wait', '--force-recreate', '--no-deps', 'backend'], { env: { HRPAYROLL_DOCUMENTS_WORKER_ENABLED: 'true' } });
  const docId = `${crypto.randomUUID()}/${crypto.randomUUID()}.pdf`;
  const orphanId = `${crypto.randomUUID()}/${crypto.randomUUID()}.pdf`;
  const pdf = Buffer.from(`%PDF-1.4\n% synthetic rehearsal payslip ${hex(8)}: not a real document\n1 0 obj<</Type/Catalog>>endobj\ntrailer<</Root 1 0 R>>\n%%EOF\n`);
  const sha = createHash('sha256').update(pdf).digest('hex');
  const inBackend = (script, input) => compose(['exec', '-T', 'backend', 'sh', '-c', script], { input }).out.trim();
  await check('worker is enabled explicitly for this check, and the backend (uid 10001) writes and reads the volume', async () => {
    expect(inBackend('printenv HRPAYROLL_DOCUMENTS_WORKER_ENABLED') === 'true', 'worker flag');
    inBackend(`d=/app/data/documents/${docId.split('/')[0]}; mkdir -p "$d" && base64 -d > /app/data/documents/${docId}`, pdf.toString('base64'));
    const got = inBackend(`sha256sum /app/data/documents/${docId} | cut -d' ' -f1; stat -c '%u' /app/data/documents/${docId}`).split(/\s+/);
    expect(got[0] === sha && got[1] === '10001', `read back sha match=${got[0] === sha} uid=${got[1]}`);
    return 'synthetic payslip written and read back byte-identical, owned by uid 10001';
  });
  await check('the document worker and janitor run in the hosted process and use the volume', async () => {
    // An unreferenced, long-expired file is what the janitor deletes; a fresh unreferenced file is kept (24 h minimum age applies to
    // real files; here the janitor's own age floor is one hour). This proves the scheduled job lists and deletes through the volume.
    inBackend(`d=/app/data/documents/${orphanId.split('/')[0]}; mkdir -p "$d" && printf orphan > /app/data/documents/${orphanId} && touch -d '2020-01-01 00:00:00' /app/data/documents/${orphanId}`);
    await waitFor(() => inBackend(`test -e /app/data/documents/${orphanId} && echo present || echo gone`) === 'gone', 'the janitor to remove the aged orphan', 90000);
    expect(inBackend(`test -e /app/data/documents/${docId} && echo present || echo gone`) === 'present', 'the fresh synthetic payslip was kept');
    return 'aged unreferenced file removed by the janitor within seconds; the fresh synthetic payslip kept; backend stayed healthy';
  });
  // ---- a real payslip: synthetic Paid fixture (test-only SQL), the REAL worker renders it, the employee downloads it over the proxy ----
  let payslip = null;                                                        // { page, runId, sha, size, key }
  const sortKeys = (v) => (Array.isArray(v) ? v.map(sortKeys) : v && typeof v === 'object' ? Object.fromEntries(Object.keys(v).sort().map((k) => [k, sortKeys(v[k])])) : v);
  const q = (sql) => compose(['exec', '-T', 'postgres', 'psql', '-U', 'rehearsal_admin', '-d', 'hrpayroll_hosted', '-At', '-c', sql]).out.trim();
  const signInAs = async (role) => {
    await stubControl(`/control/as?role=${role}`);
    payBrowser ??= await chromium.launch({ executablePath: browserPath, headless: true, args: [`--host-resolver-rules=MAP ${IDP_HOST} 127.0.0.1`, chromeTrustArg(TRUSTED_CERT)] });
    const context = await payBrowser.newContext();
    const page = await context.newPage();
    await page.goto(`${APP}/employees`);
    await page.getByRole('button', { name: /continue to sign in/i }).click();
    await page.getByRole('navigation', { name: 'Main' }).waitFor({ timeout: 30000 });
    // After every new sign-in: an authenticated read and a CSRF-protected write.
    const xsrf = (await context.cookies(APP)).find((c) => c.name === 'XSRF-TOKEN')?.value ?? '';
    const got = await page.evaluate(async (token) => [(await fetch('/api/auth/me', { credentials: 'same-origin' })).status,
      (await fetch('/api/auth/activity', { method: 'POST', credentials: 'same-origin', headers: { 'X-XSRF-TOKEN': decodeURIComponent(token) } })).status], xsrf);
    expect(got[0] === 200 && got[1] === 200, `new ${role} session: read=${got[0]} write=${got[1]}`);
    return { context, page };
  };
  const apiJson = (page, url, init) => page.evaluate(async ([u, i]) => { const r = await fetch(u, { credentials: 'same-origin', ...i }); let b = null; try { b = await r.json(); } catch { /* none */ } return { status: r.status, body: b }; }, [url, init]);
  const download = (page, runId) => page.evaluate(async (rid) => {
    const r = await fetch(`/api/me/payslips/${rid}/document`, { credentials: 'same-origin' });
    const b = await r.arrayBuffer();
    const h = new Uint8Array(await crypto.subtle.digest('SHA-256', b));
    return { status: r.status, type: r.headers.get('content-type'), cache: r.headers.get('cache-control'), size: b.byteLength,
      magic: new TextDecoder().decode(b.slice(0, 5)), sha: [...h].map((x) => x.toString(16).padStart(2, '0')).join('') };
  }, runId);
  await check('real worker renders and issues a synthetic Paid payslip; the employee downloads it over the proxy (checksum = stored = on disk)', async () => {
    const admin = await signInAs('admin');
    const xsrf = (await admin.context.cookies(APP)).find((c) => c.name === 'XSRF-TOKEN')?.value;
    const post = (url, body) => apiJson(admin.page, url, { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-XSRF-TOKEN': xsrf }, body: JSON.stringify(body) });
    const made = await post('/api/employees', { fullName: 'Synthetic Payslip Employee', identityNumber: '000000222222', dateOfBirth: '1995-05-15', citizenship: 'MALAYSIAN',
      loginEmail: 'employee@example.invalid', role: 'EMPLOYEE', joinDate: '2025-03-03', monthlyBasicSalary: '4000.00' });
    expect(made.status === 201, `employee create status=${made.status}`);
    const userId = q("select id from user_identity where email = 'employee@example.invalid'");
    const empId = q("select employee_id from user_identity where email = 'employee@example.invalid'");
    const adminId = q("select id from user_identity where email = 'admin@example.invalid'");
    const linked = await post('/api/identity-links', { userId, subject: (await stubControl('/control/subject?role=employee')).trim() });
    expect(linked.status >= 200 && linked.status < 300, `identity link status=${linked.status}`);
    await admin.context.close();

    const [run, rev, doc] = [crypto.randomUUID(), crypto.randomUUID(), crypto.randomUUID()];
    const payload = JSON.stringify(sortKeys({
      results: [{ employeeId: empId, status: 'INCLUDED', dayCounts: { scheduledNormalWorkingDays: 22, paidNormalWorkingDays: 22, approvedAnnualLeaveDays: 0, approvedUnpaidWorkingDays: 0 },
        basicPay: { eligibleCalendarDays: 31, calendarDaysInMonth: 31, monthlyBasic: '4000.00', basicPayable: '4000.00' }, overtime: { totalMinutes: 0, pay: '0.00' },
        totals: { gross: '4000.00', totalDeductions: '517.65', netPay: '3482.35', employerTotal: '596.95', employerContributions: { epf: '520.00', socso: '69.05', eis: '7.90' },
          employeeDeductions: { epf: '440.00', socso: '19.75', skbbk: '0.00', eis: '7.90', pcb: '50.00' } } }],
      source: { company: { employerName: 'Example Sdn Bhd (synthetic)' }, employees: [{ employeeId: empId, facts: { employeeNo: 'SYN-0001', fullName: 'Synthetic Payslip Employee', identitySuffix: '2222' } }] },
    }));
    const fixture = readFileSync(path.join(ROOT, 'hosted', 'rehearsal', 'paid-fixture.sql'), 'utf8');
    compose(['exec', '-T', 'postgres', 'psql', '-U', 'rehearsal_admin', '-d', 'hrpayroll_hosted', '-q', '-v', `run=${run}`, '-v', `rev=${rev}`, '-v', `doc=${doc}`,
      '-v', `emp=${empId}`, '-v', `admin=${adminId}`, '-v', `payload=${payload}`, '-f', '-'], { input: fixture });
    expect(q(`select status from payslip_document where run_id = '${run}'`) === 'PENDING', 'fixture queued the document');
    await waitFor(() => q(`select status from payslip_document where run_id = '${run}'`) === 'READY', 'the worker to issue the payslip', 120000);

    const employee = await signInAs('employee');
    const list = await apiJson(employee.page, '/api/me/payslips');
    expect(list.status === 200 && list.body.payslips.some((p) => p.runId === run), `own payslip list status=${list.status}`);
    const anon = await appGet(`/api/me/payslips/${run}/document`);
    expect(anon.status === 401, `unauthenticated download status=${anon.status}`);
    const d = await download(employee.page, run);
    expect(d.status === 200 && d.type?.startsWith('application/pdf') && d.cache === 'no-store' && d.magic === '%PDF-', `download ${d.status} ${d.type} ${d.cache} ${d.magic}`);
    const [dbSha, key, size] = q(`select checksum || ',' || storage_key || ',' || size_bytes from payslip_document where run_id = '${run}'`).split(',');
    const onDisk = compose(['exec', '-T', 'backend', 'sh', '-c', `sha256sum /app/data/documents/${key} | cut -d' ' -f1`]).out.trim();
    expect(d.sha === dbSha && d.sha === onDisk && Number(size) === d.size, `download=${d.sha.slice(0, 8)} stored=${dbSha.slice(0, 8)} disk=${onDisk.slice(0, 8)} size=${d.size}/${size}`);
    payslip = { page: employee.page, runId: run, sha: d.sha, size: d.size, key };
    return `worker issued the PDF (${d.size} bytes); GET /api/me/payslips/{run}/document -> 200 application/pdf no-store over https; unauthenticated -> 401; sha-256 identical in the response, the database and the volume`;
  });
  await check('a synthetic payslip survives recreation of the backend container; the volume is private to it', async () => {
    const mid = id();
    compose(['up', '-d', '--wait', '--force-recreate', '--no-deps', 'backend']);        // default flags again: worker off
    const after = id();
    expect(mid && after && mid !== after && before !== after, 'the backend container was replaced');
    const got = inBackend(`sha256sum /app/data/documents/${docId} | cut -d' ' -f1; printenv HRPAYROLL_DOCUMENTS_WORKER_ENABLED`).split(/\s+/);
    expect(got[0] === sha, 'checksum after recreation differs');
    expect(got[1] === 'false', `worker after recreation=${got[1]}`);
    const mounts = docker(['ps', '-a', '--filter', `volume=${volume}`, '--format', '{{.Label "com.docker.compose.service"}}']).stdout.split(/\r?\n/).filter(Boolean);
    expect(mounts.length === 1 && mounts[0] === 'backend', `containers mounting the volume: ${mounts.join(',')}`);
    await waitFor(async () => (await appGet('/api/auth/mode')).status === 200, 'the proxy to reach the recreated backend', 60000);
    return 'new container id; checksum identical; worker back to off by default; only `backend` mounts the volume; proxy still served the API';
  });

  await check('the payslip downloaded again after the backend was recreated has the identical checksum', async () => {
    expect(payslip, 'the payslip check did not complete');
    const d = await download(payslip.page, payslip.runId);
    expect(d.status === 200, `download after recreation status=${d.status}`);
    expect(d.sha === payslip.sha && d.size === payslip.size, `checksum changed: ${d.sha.slice(0, 8)} vs ${payslip.sha.slice(0, 8)}`);
    const worker = compose(['exec', '-T', 'backend', 'printenv', 'HRPAYROLL_DOCUMENTS_WORKER_ENABLED']).out.trim();
    expect(worker === 'false', `worker=${worker}`);
    return 'same employee session, new backend container (worker off): 200, identical sha-256 and size';
  });

  const failed = results.filter((r) => !r.ok);
  writeFileSync(path.join(OUT, 'report.json'), JSON.stringify({ date: new Date().toISOString(), browser: browser.meta.browser, results }, null, 2));
  console.log(`\n${results.length - failed.length}/${results.length} checks passed. Report: .local/hosted-rehearsal/report.json`);
  exitCode = failed.length === 0 ? 0 : 1;
} catch (e) {
  console.error(`\nrehearsal aborted: ${redact(e.message)}`);
  if (results.length) writeFileSync(path.join(OUT, 'report.json'), JSON.stringify({ date: new Date().toISOString(), aborted: redact(e.message).slice(0, 300), results }, null, 2));
} finally {
  await teardown();
}
process.exit(exitCode);
