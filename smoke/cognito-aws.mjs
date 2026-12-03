// AWS side of the Cognito confidential-client spike (docs/hosted-cognito-spike.md). TEST-ONLY, disposable, $0 by design:
// Essentials plan, one synthetic user, suppressed invitations, no email/phone attribute, MFA off, no add-ons. Every resource is
// recorded by ID in the manifest the moment it exists, so teardown works even after a partial failure. Passwords and the client
// secret live only in private files under .local/spike/private (git-ignored, deleted at teardown) and in memory; nothing is
// printed or passed on a command line, and every message is scrubbed of the known secrets before it is shown.
import { spawnSync } from 'node:child_process';
import { mkdirSync, writeFileSync, readFileSync, existsSync, rmSync } from 'node:fs';
import crypto from 'node:crypto';
import path from 'node:path';

export const REGION = 'ap-southeast-1';
export const EXPECTED_ACCOUNT = '407295216425';
const secrets = new Set();                                       // values to scrub from any output
const scrub = (t) => { let s = String(t ?? ''); for (const v of secrets) if (v) s = s.split(v).join('<redacted>'); return s; };

export function aws(args, { input, allowFail = false } = {}) {
  const r = spawnSync('aws', [...args, '--region', REGION, '--output', 'json'], { encoding: 'utf8', input, maxBuffer: 16 * 1024 * 1024 });
  if (r.status !== 0 && !allowFail) throw new Error(`aws ${args.slice(0, 2).join(' ')} failed: ${scrub(r.stderr).split('\n').map((l) => l.trim()).find(Boolean)?.slice(0, 300)}`);
  let json = null;
  try { json = r.stdout.trim() ? JSON.parse(r.stdout) : null; } catch { /* not json */ }
  return { ok: r.status === 0, json, stderr: scrub(r.stderr).split('\n').map((l) => l.trim()).find(Boolean)?.slice(0, 300) ?? '' };
}

const rand = (n) => crypto.randomBytes(n).toString('hex');
export function syntheticPassword() {                            // 24 characters: upper, lower, digit and symbol guaranteed
  const pick = (set) => set[crypto.randomInt(set.length)];
  const all = 'ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789';
  const chars = [pick('ABCDEFGHJKLMNPQRSTUVWXYZ'), pick('abcdefghijkmnopqrstuvwxyz'), pick('23456789'), pick('!#%+=?')];
  while (chars.length < 24) chars.push(pick(all));
  return chars.sort(() => crypto.randomInt(3) - 1).join('');
}

export class Spike {
  constructor(dir, appOrigin) {
    this.dir = dir;                                              // .local/spike
    this.privateDir = path.join(dir, 'private');
    this.manifestPath = path.join(dir, 'manifest.json');
    this.appOrigin = appOrigin;
    this.m = { region: REGION, account: null, created: [], removed: [] };
  }
  save() { writeFileSync(this.manifestPath, JSON.stringify(this.m, null, 2)); }
  note(type, id, extra = {}) { this.m.created.push({ type, id, ...extra }); this.save(); console.log(`   created ${type}: ${id}`); }

  /** Read-only: confirm account and region before anything is created, and snapshot the pre-existing pools. */
  preflight() {
    const who = aws(['sts', 'get-caller-identity']).json;
    if (who.Account !== EXPECTED_ACCOUNT) throw new Error(`unexpected AWS account ${who.Account}`);
    this.m.account = who.Account;
    const pools = aws(['cognito-idp', 'list-user-pools', '--max-results', '60']).json.UserPools;
    this.m.preexistingPools = pools.map((p) => ({ id: p.Id, name: p.Name, lastModified: p.LastModifiedDate }));
    this.m.preexistingSnapshot = this.m.preexistingPools.map((p) => {
      const d = aws(['cognito-idp', 'describe-user-pool', '--user-pool-id', p.id]).json.UserPool;
      return { id: p.id, tier: d.UserPoolTier, users: d.EstimatedNumberOfUsers, lastModified: String(d.LastModifiedDate) };
    });
    this.save();
    return { account: who.Account, region: REGION, preexisting: this.m.preexistingSnapshot };
  }

  create() {
    mkdirSync(this.privateDir, { recursive: true });
    const stamp = `${Date.now()}`;
    const poolName = `hrpspike2-${stamp}`;
    const domainPrefix = `hrpspike2-${rand(5)}`;
    const callback = `${this.appOrigin}/api/auth/hosted/callback`;
    const signedOut = `${this.appOrigin}/login`;

    const pool = aws(['cognito-idp', 'create-user-pool', '--pool-name', poolName, '--user-pool-tier', 'ESSENTIALS', '--mfa-configuration', 'OFF',
      '--deletion-protection', 'INACTIVE', '--admin-create-user-config', JSON.stringify({ AllowAdminCreateUserOnly: true }),
      '--account-recovery-setting', JSON.stringify({ RecoveryMechanisms: [{ Priority: 1, Name: 'admin_only' }] }),
      '--policies', JSON.stringify({ PasswordPolicy: { MinimumLength: 12, RequireUppercase: true, RequireLowercase: true, RequireNumbers: true, RequireSymbols: false, TemporaryPasswordValidityDays: 1 } })]).json.UserPool;
    this.note('user-pool', pool.Id, { name: poolName, tier: pool.UserPoolTier ?? 'ESSENTIALS' });
    this.m.poolId = pool.Id;
    this.m.issuer = `https://cognito-idp.${REGION}.amazonaws.com/${pool.Id}`;

    // The client secret is returned once, here; it goes straight to a private file and is never printed.
    const client = aws(['cognito-idp', 'create-user-pool-client', '--user-pool-id', pool.Id, '--client-name', `hrpspike2-client-${stamp}`, '--generate-secret',
      '--allowed-o-auth-flows', 'code', '--allowed-o-auth-flows-user-pool-client', '--allowed-o-auth-scopes', 'openid', '--callback-urls', callback,
      '--logout-urls', signedOut, '--supported-identity-providers', 'COGNITO', '--refresh-token-validity', '60', '--access-token-validity', '5',
      '--id-token-validity', '5', '--token-validity-units', JSON.stringify({ AccessToken: 'minutes', IdToken: 'minutes', RefreshToken: 'minutes' }),
      '--prevent-user-existence-errors', 'ENABLED', '--enable-token-revocation']).json.UserPoolClient;
    secrets.add(client.ClientSecret);
    writeFileSync(path.join(this.privateDir, 'client-secret.txt'), client.ClientSecret, { mode: 0o600 });
    this.note('app-client', client.ClientId, { confidential: true, callback, logout: signedOut });
    this.m.clientId = client.ClientId;
    this.m.secretFile = path.join(this.privateDir, 'client-secret.txt');

    aws(['cognito-idp', 'create-user-pool-domain', '--user-pool-id', pool.Id, '--domain', domainPrefix, '--managed-login-version', '2']);
    this.note('domain', domainPrefix);
    this.m.domainPrefix = domainPrefix;
    this.m.domainHost = `${domainPrefix}.auth.${REGION}.amazoncognito.com`;

    const branding = aws(['cognito-idp', 'create-managed-login-branding', '--user-pool-id', pool.Id, '--client-id', client.ClientId, '--use-cognito-provided-values']).json.ManagedLoginBranding;
    this.note('managed-login-branding', branding.ManagedLoginBrandingId);
    this.m.brandingId = branding.ManagedLoginBrandingId;

    // One synthetic user, invitation suppressed, no email or phone attribute, permanent password set by the administrator.
    const username = 'spike2-admin';
    const password = syntheticPassword();
    secrets.add(password);
    aws(['cognito-idp', 'admin-create-user', '--user-pool-id', pool.Id, '--username', username, '--message-action', 'SUPPRESS']);
    this.note('user', username);
    const inputFile = path.join(this.privateDir, 'set-password.json');       // short-lived: keeps the password off the command line
    writeFileSync(inputFile, JSON.stringify({ UserPoolId: pool.Id, Username: username, Password: password, Permanent: true }), { mode: 0o600 });
    try { aws(['cognito-idp', 'admin-set-user-password', '--cli-input-json', `file://${inputFile.split(path.sep).join('/')}`]); } finally { rmSync(inputFile, { force: true }); }
    writeFileSync(path.join(this.privateDir, 'user.json'), JSON.stringify({ username, password }), { mode: 0o600 });
    const sub = aws(['cognito-idp', 'admin-get-user', '--user-pool-id', pool.Id, '--username', username]).json.UserAttributes.find((a) => a.Name === 'sub').Value;
    this.m.username = username;
    this.m.subjectFingerprint = crypto.createHash('sha256').update(sub).digest('hex').slice(0, 12);   // never the subject itself
    this.save();
    return { sub, username, password, clientSecret: client.ClientSecret, ...this.m };
  }

  /** Reverse order, every step tolerant of "already gone"; returns the step log. Safe to call after any failure, and twice. */
  teardown() {
    const log = [];
    const step = (what, fn) => {
      try { fn(); log.push({ step: what, ok: true }); } catch (e) { log.push({ step: what, ok: false, error: scrub(e.message).slice(0, 200) }); }
    };
    const m = existsSync(this.manifestPath) ? JSON.parse(readFileSync(this.manifestPath, 'utf8')) : this.m;
    const has = (type) => m.created.find((c) => c.type === type);
    if (has('domain')) step(`delete domain ${m.domainPrefix}`, () => aws(['cognito-idp', 'delete-user-pool-domain', '--user-pool-id', m.poolId, '--domain', m.domainPrefix], { allowFail: true }));
    if (has('managed-login-branding')) step(`delete branding ${m.brandingId}`, () => aws(['cognito-idp', 'delete-managed-login-branding', '--user-pool-id', m.poolId, '--managed-login-branding-id', m.brandingId], { allowFail: true }));
    if (has('app-client')) step(`delete app client ${m.clientId}`, () => aws(['cognito-idp', 'delete-user-pool-client', '--user-pool-id', m.poolId, '--client-id', m.clientId], { allowFail: true }));
    if (has('user')) step(`delete user ${m.username}`, () => aws(['cognito-idp', 'admin-delete-user', '--user-pool-id', m.poolId, '--username', m.username], { allowFail: true }));
    if (has('user-pool')) step(`delete user pool ${m.poolId}`, () => aws(['cognito-idp', 'delete-user-pool', '--user-pool-id', m.poolId], { allowFail: true }));
    step('delete private files', () => rmSync(this.privateDir, { recursive: true, force: true }));
    return log;
  }

  /** Verify removal by ID, and that the pre-existing pools are untouched. */
  async verifyRemoval() {
    const m = JSON.parse(readFileSync(this.manifestPath, 'utf8'));
    const out = { checks: [] };
    const add = (name, ok, detail = '') => out.checks.push({ name, ok, detail });
    if (m.poolId) {
      const d = aws(['cognito-idp', 'describe-user-pool', '--user-pool-id', m.poolId], { allowFail: true });
      add(`pool ${m.poolId} is gone`, !d.ok && /ResourceNotFoundException/.test(d.stderr), d.stderr);
      const c = aws(['cognito-idp', 'describe-user-pool-client', '--user-pool-id', m.poolId, '--client-id', m.clientId], { allowFail: true });
      add(`client ${m.clientId} is gone`, !c.ok, c.stderr);
    }
    if (m.domainPrefix) {
      const d = aws(['cognito-idp', 'describe-user-pool-domain', '--domain', m.domainPrefix], { allowFail: true });
      add(`domain ${m.domainPrefix} is gone`, d.ok && !d.json?.DomainDescription?.UserPoolId, JSON.stringify(d.json?.DomainDescription ?? {}));
      let reachable = true;
      try { const r = await fetch(`https://${m.domainHost}/login`, { redirect: 'manual', signal: AbortSignal.timeout(8000) }); reachable = r.status < 400; } catch { reachable = false; }
      add('domain endpoint no longer serves a login page', !reachable);
    }
    const now = aws(['cognito-idp', 'list-user-pools', '--max-results', '60']).json.UserPools;
    const ids = now.map((p) => p.Id).sort();
    const before = (m.preexistingPools ?? []).map((p) => p.id).sort();
    add(`list-user-pools in ${REGION} returns only the ${before.length} pre-existing pool(s)`, JSON.stringify(ids) === JSON.stringify(before), `now ${ids.length}`);
    for (const snap of m.preexistingSnapshot ?? []) {
      const d = aws(['cognito-idp', 'describe-user-pool', '--user-pool-id', snap.id]).json.UserPool;
      add(`pre-existing pool ${snap.id} unchanged (tier, users, last modified)`, d.UserPoolTier === snap.tier && d.EstimatedNumberOfUsers === snap.users && String(d.LastModifiedDate) === snap.lastModified);
    }
    for (const region of ['us-east-1', 'ap-southeast-2']) {
      const r = spawnSync('aws', ['cognito-idp', 'list-user-pools', '--max-results', '60', '--region', region, '--output', 'json'], { encoding: 'utf8' });
      const names = (JSON.parse(r.stdout || '{"UserPools":[]}').UserPools ?? []).map((p) => p.Name);
      add(`no hrpspike pool in ${region}`, !names.some((n) => n.startsWith('hrpspike')));
    }
    add('private files deleted', !existsSync(this.privateDir));
    out.allOk = out.checks.every((c) => c.ok);
    return out;
  }
}
