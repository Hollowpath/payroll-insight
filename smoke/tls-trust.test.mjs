// Offline regression tests for the smoke harnesses' TLS handling (run: `node --test smoke/`). No AWS, no network beyond loopback,
// no real provider and no credentials: a throwaway certificate is generated per run in a temporary directory and deleted afterwards.
//
//  1. Static: no harness switches certificate validation off (the CodeQL rule js/disabling-certificate-validation).
//  2. Node: trustOnly trusts exactly the generated certificate and still checks the host name.
//  3. Chrome: the pin accepts only that certificate (skipped when Chrome or playwright-core is not available).
import { test } from 'node:test';
import assert from 'node:assert/strict';
import https from 'node:https';
import { spawnSync } from 'node:child_process';
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { chromeTrustArg, spkiPin, trustOnly } from './tls-trust.mjs';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const OWN = new Set(['tls-trust.mjs', 'tls-trust.test.mjs']);          // these name the forbidden switches in order to explain or forbid them
const hasOpenssl = spawnSync('openssl', ['version']).status === 0;

test('no harness disables certificate validation', () => {
  const forbidden = [
    [/rejectUnauthorized\s*:\s*false/, 'rejectUnauthorized: false'],
    [/ignoreHTTPSErrors/, 'ignoreHTTPSErrors'],
    [/--ignore-certificate-errors(?!-spki-list)/, '--ignore-certificate-errors'],
    [/--allow-insecure-localhost/, '--allow-insecure-localhost'],
    [/NODE_TLS_REJECT_UNAUTHORIZED/, 'NODE_TLS_REJECT_UNAUTHORIZED'],
    [/checkServerIdentity\s*:/, 'a custom checkServerIdentity'],
  ];
  const files = readdirSync(HERE).filter((f) => f.endsWith('.mjs') && !OWN.has(f));
  assert.ok(files.length >= 6, `expected the harness files, found ${files.join(', ')}`);
  for (const f of files) {
    const text = readFileSync(path.join(HERE, f), 'utf8');
    for (const [re, name] of forbidden) assert.ok(!re.test(text), `${f} uses ${name}`);
  }
});

test('every harness that reaches the app over HTTPS trusts the generated certificate explicitly', () => {
  for (const f of ['run.mjs', 'hosted-rehearsal.mjs', 'hosted-rehearsal-clock.mjs', 'cognito-spike.mjs', 'cognito-checks.mjs', 'checks.mjs']) {
    const text = readFileSync(path.join(HERE, f), 'utf8');
    assert.match(text, /tls-trust\.mjs/, `${f} does not import the trust helper`);
    assert.match(text, /trustOnly|chromeTrustArg/, `${f} does not use the trust helper`);
  }
  // runChecks and runSpike refuse to run without a certificate to trust, instead of falling back to trusting everything.
  assert.match(readFileSync(path.join(HERE, 'checks.mjs'), 'utf8'), /if \(!trustedCert\) throw/);
  assert.match(readFileSync(path.join(HERE, 'cognito-checks.mjs'), 'utf8'), /if \(!trustedCert\) throw/);
});

test('the Cognito spike never exempts a certificate other than the generated one', () => {
  // This is the run where the browser also talks to real Cognito: no context-wide switch, and only the pin flag.
  const text = readFileSync(path.join(HERE, 'cognito-checks.mjs'), 'utf8');
  assert.match(text, /chromeTrustArg\(trustedCert\)/);
  assert.match(text, /browser\.newContext\(\)/);
});

const makeCert = (dir, name, san) => {
  const r = spawnSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', path.join(dir, `${name}.key`), '-out', path.join(dir, `${name}.pem`),
    '-days', '1', '-subj', '/CN=app.localhost', '-addext', `subjectAltName=${san}`], { encoding: 'utf8', env: { ...process.env, MSYS_NO_PATHCONV: '1' } });
  assert.equal(r.status, 0, r.stderr);
};
const serve = (dir, name, port) => new Promise((resolve) => {
  const s = https.createServer({ key: readFileSync(path.join(dir, `${name}.key`)), cert: readFileSync(path.join(dir, `${name}.pem`)) }, (q, a) => a.end('ok'));
  s.listen(port, '127.0.0.1', () => resolve(s));
});
const get = (port, extra, host) => new Promise((resolve) => {
  const q = https.request({ host: '127.0.0.1', port, path: '/', headers: { Host: host }, ...extra }, (r) => { r.resume(); resolve(`OK ${r.statusCode}`); });
  q.on('error', (e) => resolve(`ERR ${e.code}`));
  q.end();
});

test('trustOnly sets rejectUnauthorized true, even with NODE_TLS_REJECT_UNAUTHORIZED=0 in the environment', { skip: !hasOpenssl && 'openssl not on PATH' }, () => {
  // A child process with the insecure setting: a different certificate must still be refused.
  const dir = mkdtempSync(path.join(tmpdir(), 'smoke-tls-'));
  try {
    makeCert(dir, 'trusted', 'DNS:app.localhost');
    makeCert(dir, 'other', 'DNS:app.localhost');
    const script = `
      import https from 'node:https'; import { readFileSync } from 'node:fs'; import { trustOnly } from ${JSON.stringify(new URL('./tls-trust.mjs', import.meta.url).href)};
      const d = ${JSON.stringify(dir)};
      const s = https.createServer({ key: readFileSync(d + '/other.key'), cert: readFileSync(d + '/other.pem') }, (q, a) => a.end('ok'));
      s.listen(8485, '127.0.0.1', () => {
        const q = https.request({ host: '127.0.0.1', port: 8485, path: '/', ...trustOnly(d + '/trusted.pem', 'app.localhost') }, (r) => { r.resume(); console.log('OK'); s.close(); });
        q.on('error', (e) => { console.log('ERR ' + e.code); s.close(); }); q.end();
      });`;
    const r = spawnSync(process.execPath, ['--input-type=module', '-e', script], { encoding: 'utf8', env: { ...process.env, NODE_TLS_REJECT_UNAUTHORIZED: '0' } });
    assert.equal(r.stdout.trim(), 'ERR DEPTH_ZERO_SELF_SIGNED_CERT', r.stderr);
    assert.equal(trustOnly(path.join(dir, 'trusted.pem'), 'y').rejectUnauthorized, true);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('trustOnly: the generated certificate and its name pass; another certificate or another name fail', { skip: !hasOpenssl && 'openssl not on PATH' }, async () => {
  const dir = mkdtempSync(path.join(tmpdir(), 'smoke-tls-'));
  const servers = [];
  try {
    makeCert(dir, 'trusted', 'DNS:app.localhost,IP:127.0.0.1');
    makeCert(dir, 'other', 'DNS:app.localhost');
    makeCert(dir, 'wrongname', 'DNS:other.example');
    servers.push(await serve(dir, 'trusted', 8481), await serve(dir, 'other', 8482), await serve(dir, 'wrongname', 8483));
    const trust = trustOnly(path.join(dir, 'trusted.pem'), 'app.localhost');
    assert.equal(await get(8481, trust, 'app.localhost:8481'), 'OK 200');
    assert.equal(await get(8482, trust, 'app.localhost:8482'), 'ERR DEPTH_ZERO_SELF_SIGNED_CERT');                // a different certificate is not trusted
    assert.equal(await get(8483, trustOnly(path.join(dir, 'wrongname.pem'), 'app.localhost'), 'app.localhost:8483'), 'ERR ERR_TLS_CERT_ALTNAME_INVALID'); // trusted, but not for this name
    assert.match(spkiPin(path.join(dir, 'trusted.pem')), /^[A-Za-z0-9+/]{43}=$/);
    assert.ok(chromeTrustArg(path.join(dir, 'trusted.pem')).startsWith('--ignore-certificate-errors-spki-list='));
  } finally {
    for (const s of servers) s.close();
    rmSync(dir, { recursive: true, force: true });
  }
});

const chrome = process.env.SMOKE_BROWSER ?? (process.platform === 'win32' ? 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe' : '/usr/bin/google-chrome');
let chromium = null;
try { ({ chromium } = await import('playwright-core')); } catch { /* not installed: the Chrome test is skipped */ }

test('Chrome with the pin loads the generated certificate and refuses any other', { skip: (!hasOpenssl && 'openssl not on PATH') || (!chromium && 'playwright-core not installed') || (!existsSync(chrome) && `no Chrome at ${chrome}`) }, async () => {
  const dir = mkdtempSync(path.join(tmpdir(), 'smoke-tls-'));
  const servers = [];
  let browser;
  try {
    makeCert(dir, 'trusted', 'DNS:app.localhost,IP:127.0.0.1');
    makeCert(dir, 'other', 'DNS:app.localhost,IP:127.0.0.1');
    servers.push(await serve(dir, 'trusted', 8491), await serve(dir, 'other', 8492));
    browser = await chromium.launch({ executablePath: chrome, headless: true, args: [chromeTrustArg(path.join(dir, 'trusted.pem'))] });
    const go = async (url) => {
      const ctx = await browser.newContext();                                  // no context-wide ignoreHTTPSErrors
      try { return (await (await ctx.newPage()).goto(url, { timeout: 15000 })).status(); } catch (e) { return String(e.message).match(/net::\w+/)?.[0] ?? 'error'; } finally { await ctx.close(); }
    };
    assert.equal(await go('https://127.0.0.1:8491/'), 200);
    assert.equal(await go('https://127.0.0.1:8492/'), 'net::ERR_CERT_AUTHORITY_INVALID');
  } finally {
    await browser?.close();
    for (const s of servers) s.close();
    rmSync(dir, { recursive: true, force: true });
  }
});
