// One-shot loopback listener for the Cognito-only account verification (ops/hosted-demo/verify-accounts.sh). TEST-ONLY, disposable.
// Usage: node cognito-callback.mjs <port> <state file> <out file> <timeout seconds>
// Cognito redirects the browser to http://localhost:<port>/callback?code=...&state=... after a sign-in. This waits for exactly one such request, checks that `state` equals the
// content of <state file>, writes the authorization code to <out file> (mode 0600) and answers a plain page that does NOT show the code. A sign-in error (error=...) writes
// "ERROR <class>" instead. It listens on the loopback addresses only, never prints the code or the state, and exits 0 on a code, 3 on an error or state mismatch, 4 on timeout.
import { createServer } from 'node:http';
import { readFileSync, writeFileSync, chmodSync } from 'node:fs';

const [port, stateFile, outFile, timeoutS] = [Number(process.argv[2]), process.argv[3], process.argv[4], Number(process.argv[5] ?? 300)];
if (!Number.isInteger(port) || port < 1024 || port > 65535 || !stateFile || !outFile) { console.error('usage: cognito-callback.mjs <port 1024-65535> <state file> <out file> [timeout seconds]'); process.exit(2); }
const expected = readFileSync(stateFile, 'utf8').trim();
const page = (msg) => `<!doctype html><meta charset="utf-8"><title>Verification</title><p>${msg}</p>`;
let done = false;
const finish = (code) => { if (done) return; done = true; setTimeout(() => process.exit(code), 150); };

function handle(req, res) {
  const url = new URL(req.url ?? '/', `http://localhost:${port}`);
  const send = (status, msg) => { res.writeHead(status, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store', 'Referrer-Policy': 'no-referrer' }); res.end(page(msg)); };
  if (url.pathname === '/signed-out') return send(200, 'Signed out. You can close this tab.');
  if (url.pathname !== '/callback' || done) return send(404, 'Not found.');
  const err = url.searchParams.get('error');
  const code = url.searchParams.get('code');
  const state = url.searchParams.get('state');
  if (state !== expected) { writeFileSync(outFile, 'ERROR state-mismatch\n', { mode: 0o600 }); send(400, 'The sign-in did not match this verification run. Close this tab.'); return finish(3); }
  if (err || !code) { writeFileSync(outFile, `ERROR ${(err ?? 'no-code').replace(/[^A-Za-z0-9_.-]/g, '').slice(0, 60)}\n`, { mode: 0o600 }); send(400, 'Cognito refused the sign-in. You can close this tab.'); return finish(3); }
  if (!/^[A-Za-z0-9._~-]{8,2048}$/.test(code)) { writeFileSync(outFile, 'ERROR bad-code-format\n', { mode: 0o600 }); send(400, 'Unexpected response. Close this tab.'); return finish(3); }
  writeFileSync(outFile, `${code}\n`, { mode: 0o600 }); try { chmodSync(outFile, 0o600); } catch { /* best effort on Windows */ }
  send(200, 'Signed in. You can close this tab and return to the terminal.');
  return finish(0);
}

let listening = 0;
for (const host of ['127.0.0.1', '::1']) {
  const s = createServer(handle);
  s.on('error', () => { /* ::1 may be unavailable; the IPv4 loopback is enough on its own if it listens */ });
  s.listen(port, host, () => { listening += 1; });
}
setTimeout(() => { if (!listening) { console.error('could not listen on the loopback address'); process.exit(5); } }, 1500).unref();
setTimeout(() => { writeFileSync(outFile, 'ERROR timeout\n', { mode: 0o600 }); finish(4); }, timeoutS * 1000);
