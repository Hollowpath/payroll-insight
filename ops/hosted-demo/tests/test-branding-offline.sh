#!/usr/bin/env bash
# OFFLINE proof, with the stand-in `aws` (tests/fake-aws.sh: it records every call and makes none), that every fresh Cognito pool gets the Payroll Insight managed-login branding
# and that a fallback to AWS's own default theme is CAUGHT. No AWS call, no email. The live look of the pages is a separate owner check (runbook section 24, "Preflight").
# Usage: bash ops/hosted-demo/tests/test-branding-offline.sh
set -uo pipefail
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL="*"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; OPS="$HERE/.."; ROOT="$OPS/../.."; B="$OPS/branding"
PASSES=0; FAILS=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
yes_() { if eval "$2"; then ok "$1"; else bad "$1"; fi; }
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
BIN="$TMP/bin"; mkdir -p "$BIN"; cp "$HERE/fake-aws.sh" "$BIN/aws"; chmod +x "$BIN/aws"
printf '#!/bin/sh\necho 198.51.100.7\n' > "$BIN/resolve-ok"; chmod +x "$BIN/resolve-ok"
HOSTN=hr-demo.example.org; CIDR=203.0.113.0/24
NOWR="$(date -u +%s)"; DEADLINE="$(date -u -d "@$((NOWR + 86400 - 120))" +%Y-%m-%dT%H:%M:%SZ)"; SHA="$(printf 'b%.0s' $(seq 1 64))"
CD="$TMP/cert"; mkdir -p "$CD/good"; (cd "$CD" && openssl req -x509 -newkey rsa:2048 -nodes -keyout ca.key -out ca.pem -days 30 -subj "/CN=test-ca" >/dev/null 2>&1
  openssl req -newkey rsa:2048 -nodes -keyout good/privkey.pem -out good.csr -subj "/CN=$HOSTN" >/dev/null 2>&1; printf 'subjectAltName=DNS:%s\n' "$HOSTN" > good.ext
  openssl x509 -req -in good.csr -CA ca.pem -CAkey ca.key -CAcreateserial -out good/fullchain.pem -days 10 -extfile good.ext >/dev/null 2>&1)
new_env() { RUNS="$TMP/runs-$1"; FDIR="$TMP/fake-$1"; LOG="$TMP/calls-$1.log"; mkdir -p "$RUNS/images" "$FDIR"; : > "$LOG"; for i in migrate backend frontend; do printf '%s-image-stand-in' "$i" > "$RUNS/images/$i.tar.gz"; done; }
COMMON_ENV() { echo "FAKE_BRANDING_CHECKS=$B/checks.tsv HOSTED_DEMO_RUNS_DIR=$RUNS RDS_REHEARSAL_RUNS_DIR=$RUNS EXPECTED_ACCOUNT_ID=123456789012 ASSUME_YES=1 FAKE_LOG=$LOG FAKE_DIR=$FDIR FAKE_DBID=hrp-demo-x SSM_ONLINE_ATTEMPTS=2 SSM_POLL_SECONDS=0 READY_POLL_ATTEMPTS=2 READY_POLL_SECONDS=0 SSM_STAGE_POLL_ATTEMPTS=2 SSM_STAGE_POLL_SECONDS=0 PGROUP_SYNC_ATTEMPTS=2 PGROUP_SYNC_SECONDS=0 ENI_WAIT_ATTEMPTS=1 ENI_WAIT_SECONDS=0 CERT_DNS_ATTEMPTS=2 CERT_DNS_SECONDS=0 DEMO_RESOLVE_CMD=$BIN/resolve-ok"; }
E() { env $(COMMON_ENV) PATH="$BIN:$PATH" "$@"; }
LAUNCH_ENV="DEMO_HOST=$HOSTN ALLOWED_HTTPS_CIDR=$CIDR DEMO_DEADLINE_UTC=$DEADLINE CERT_METHOD=dns01-file CERT_DIR=$CD/good COMPOSE_VERSION=v2.40.3 COMPOSE_SHA256=$SHA"
run() { local sc="$1" extra="$2"; shift 2; OUT="$(E $extra FAKE_SCENARIO="$sc" bash "$@" 2>&1)"; RC=$?; }
launch() { run "$1" "$LAUNCH_ENV ${2:-}" "$OPS/10-launch.sh"; RD="$(ls -d "$RUNS"/d*-* 2>/dev/null | head -1)"; RID="$(basename "${RD:-none}")"; }
line_of() { grep -n -m1 -- "$1" "$LOG" | cut -d: -f1; }
count_of() { grep -c -- "$1" "$LOG"; }
# the verifier, run in a subshell against the stand-in: prints what it says and "rc=<exit>"
verify_in_subshell() { # <dir holding branding files | ""> <pool> <client>
  ( set +e; export FAKE_LOG="$LOG" FAKE_DIR="$FDIR" FAKE_BRANDING_CHECKS="$B/checks.tsv" PATH="$BIN:$PATH" HOSTED_DEMO_RUNS_DIR="$RUNS"
    . "$OPS/lib.sh"; . "$OPS/branding-lib.sh"; [ -z "$1" ] || BRANDING_DIR="$1"
    ( verify_branding "$2" "$3" ) 2>&1; echo "rc=$?" )
}

echo "=== A. the repository files: the style, its read-back checks, and the app's own colour tokens"
cat > "$TMP/files.py" <<'PY'
import json, re, sys, xml.dom.minidom
B, CSS = sys.argv[1], sys.argv[2]
doc = json.load(open(B + '/settings.json', encoding='utf-8'))
rows = [l.rstrip('\n').split('\t') for l in open(B + '/checks.tsv', encoding='utf-8') if l.strip()]
def leaves(d, p=''):
    for k, v in d.items():
        q = p + '.' + k if p else k
        if isinstance(v, dict): yield from leaves(v, q)
        else: yield q, v
L = dict(leaves(doc)); errs = []
for r in rows:
    if len(r) != 3: errs.append('bad row %r' % r); continue
    p, v, s = r
    if p not in L: errs.append('check path not in settings.json: ' + p)
    elif str(L[p]).lower() != v.lower(): errs.append('value differs: %s settings=%r check=%r' % (p, L[p], v))
checked = {r[0] for r in rows}
for p in L:
    if p not in checked and not isinstance(L[p], list): errs.append('setting without a read-back check: ' + p)
css = open(CSS, encoding='utf-8').read()
def block(start):
    i = css.index(start); return css[i:css.index('}', i)]
def toks(b): return dict(re.findall(r'(--[a-z0-9-]+):\s*(#[0-9a-fA-F]{6})', b))
T = {'light': toks(block(':root {')), 'dark': toks(block(':root[data-theme="dark"] {'))}
n = 0
for p, v, s in rows:
    if s.startswith('token:'):
        _, mode, tok = s.split(':'); want = T[mode][tok].lstrip('#').lower() + 'ff'; n += 1
        if v.lower() != want: errs.append('%s is %s but styles.css %s %s is %s' % (p, v, mode, tok, want))
        if ('.lightMode.' in p and mode != 'light') or ('.darkMode.' in p and mode != 'dark'): errs.append('mode mismatch on ' + p)
    elif s != 'literal': errs.append('unknown source ' + s)
for f in ('logo-light.svg', 'logo-dark.svg', 'favicon.svg'):
    try: xml.dom.minidom.parse(B + '/' + f)
    except Exception as e: errs.append(f + ' is not well-formed: %s' % e)
    if len(open(B + '/' + f, 'rb').read()) > 20000: errs.append(f + ' is large')
# Cognito's documented SVG allowlist (managed-login-brandingeditor, "Image assets"): role / aria-* / data-* are NOT on it, and the live preview rejected role and aria-label
ALLOWED_EL = set('svg a defs desc g image line lineargradient radialgradient stop mask clippath marker path pattern polygon polyline rect circle ellipse symbol switch text textpath title tspan metadata style view'.split())
ALLOWED_AT = set('xmlns width height viewbox x y x1 x2 y1 y2 cx cy r rx ry d points fill fill-opacity fill-rule stroke stroke-width stroke-linecap stroke-linejoin stroke-opacity opacity transform text-anchor font-family font-size font-weight letter-spacing offset stop-color stop-opacity id class style'.split())
for f in ('logo-light.svg', 'logo-dark.svg', 'favicon.svg'):
    try:
        for el in xml.dom.minidom.parse(B + '/' + f).getElementsByTagName('*'):
            if el.tagName.lower() not in ALLOWED_EL: errs.append('%s: element <%s> is not on Cognito\'s SVG allowlist' % (f, el.tagName))
            for a in el.attributes.keys():
                if a.lower() not in ALLOWED_AT: errs.append('%s: attribute %s on <%s> is not on Cognito\'s SVG allowlist' % (f, a, el.tagName))
    except Exception: pass
# Cognito rejected a 220x48 logo (4.58:1): a logo may not be wider than 4:1. Width, height and viewBox must agree, and the favicon must be square.
for f in ('logo-light.svg', 'logo-dark.svg', 'favicon.svg'):
    try: root = xml.dom.minidom.parse(B + '/' + f).documentElement
    except Exception: continue
    try:
        w, h = float(root.getAttribute('width')), float(root.getAttribute('height')); vb = [float(x) for x in root.getAttribute('viewBox').replace(',', ' ').split()]
    except ValueError: errs.append(f + ': width, height or viewBox is missing or not a number'); continue
    if len(vb) != 4 or vb[0] != 0 or vb[1] != 0 or (vb[2], vb[3]) != (w, h): errs.append('%s: viewBox %r does not match width x height %sx%s' % (f, vb, w, h))
    if f == 'favicon.svg':
        if w != h: errs.append('favicon.svg must be square, is %sx%s' % (w, h))
    else:
        if (w, h) != (220, 64): errs.append('%s must be 220x64, is %sx%s' % (f, w, h))
        if w / h > 4: errs.append('%s aspect ratio %.2f:1 exceeds the 4:1 Cognito accepts' % (f, w / h))
        if w / h < 2: errs.append('%s aspect ratio %.2f:1 is too tall for a wordmark' % (f, w / h))
        tx = [e for e in root.getElementsByTagName('text')]; rc = [e for e in root.getElementsByTagName('rect')]
        if len(tx) != 1 or len(rc) != 1: errs.append(f + ': expected one accent rect and one wordmark text')
        else:
            if tx[0].getAttribute('text-anchor') != 'middle' or float(tx[0].getAttribute('x')) != w / 2: errs.append(f + ': the wordmark must be centred (text-anchor=middle, x=width/2)')
            if float(rc[0].getAttribute('x')) != 0 or float(rc[0].getAttribute('width')) != w: errs.append(f + ': the accent line must span the full width so the wordmark is centred beneath it')
            if float(tx[0].getAttribute('y')) <= float(rc[0].getAttribute('y')): errs.append(f + ': the wordmark must sit beneath the accent line')
        ys = [float(e.getAttribute('y')) for e in root.getElementsByTagName('*') if e.tagName in ('rect', 'text') and e.getAttribute('y')]
        if not ys or min(ys) < 0 or max(ys) > h: errs.append(f + ': artwork positioned outside the canvas')
lg = open(B + '/logo-light.svg').read(); dk = open(B + '/logo-dark.svg').read()
if T['light']['--ink'] not in lg or T['dark']['--ink'] not in dk or T['light']['--accent'] not in lg or T['dark']['--accent'] not in dk: errs.append('the logos do not use the app ink/accent tokens')
print('rows=%d tokens=%d' % (len(rows), n)); print('\n'.join(errs)); sys.exit(1 if errs else 0)
PY
cw() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf "%s" "$1"; fi; }
PYOUT="$(python "$(cw "$TMP/files.py")" "$(cw "$B")" "$(cw "$ROOT/frontend/src/styles.css")" 2>&1)"; PYRC=$?
yes_ "settings.json and checks.tsv agree, every setting has a read-back check, every colour equals the app's CSS token (light and dark): $(printf '%s' "$PYOUT" | head -1)" '[ "$PYRC" -eq 0 ]'
[ "$PYRC" -eq 0 ] || printf '%s\n' "$PYOUT" | sed 's/^/     /'
yes_ "the logos carry no role/aria-*/data-* attribute, script, foreignObject or use (the live preview rejected role and aria-label)" '! grep -qiE "(role|aria-[a-z]+|data-[a-z]+)=|<(script|foreignObject|use)" "$B"/*.svg'
yes_ "no height, padding or size setting is used for any control: Cognito documents none (only borderRadius and spacingDensity), so the style must not guess one" '! tr -d " \n" < "$B/settings.json" | grep -qiE "\"(height|minHeight|padding[a-z]*|lineHeight|fontSize|size)\""'
yes_ "the pending status indicator (unmet password requirements) is the readable secondary text colour --ink-2 in both themes, in settings and in the read-back checks (the live light mode showed it pale grey)" 'grep -qP "^componentClasses\.statusIndicator\.lightMode\.pending\.indicatorColor\t444b57ff\ttoken:light:--ink-2$" "$B/checks.tsv" && grep -qP "^componentClasses\.statusIndicator\.darkMode\.pending\.indicatorColor\tb4bccbff\ttoken:dark:--ink-2$" "$B/checks.tsv" && python -c "import json,sys; d=json.load(open(sys.argv[1]))[\"componentClasses\"][\"statusIndicator\"]; assert d[\"lightMode\"][\"pending\"][\"indicatorColor\"]==\"444b57ff\" and d[\"darkMode\"][\"pending\"][\"indicatorColor\"]==\"b4bccbff\"" "$(cw "$B/settings.json")"'
yes_ "the logos keep an accessible name through <title>, which Cognito allows" 'grep -q "<title>Payroll Insight</title>" "$B/logo-light.svg" "$B/logo-dark.svg"'
yes_ "the style follows the browser's light/dark setting and covers the form, buttons, inputs, links, alerts and page background in both modes" 'grep -q "colorSchemeMode.*DYNAMIC" "$B/checks.tsv" && for k in components.primaryButton components.secondaryButton components.pageBackground components.pageText components.form components.alert componentClasses.input componentClasses.inputLabel componentClasses.link componentClasses.focusState; do grep -q "$k.lightMode" "$B/checks.tsv" && grep -q "$k.darkMode" "$B/checks.tsv" || exit 1; done'
yes_ "no launch or preview script asks for Cognito's provided (default AWS) values; the ONLY exception is verify-accounts.sh (a disposable pool whose behaviour, not its look, is verified)" '! grep -n -- "--use-cognito-provided-values" "$OPS"/*.sh | grep -v "verify-accounts.sh:" | grep -v "^[^:]*:[0-9]*:[[:space:]]*#" && grep -q "use-cognito-provided-values" "$OPS/verify-accounts.sh"'

echo "=== B. a default launch: the pool gets the style from the repository, in order, and it is read back"
new_env a; launch ok; run ok "" "$OPS/20-cognito.sh" "$RID"; A_RD="$RD"; A_LOG="$LOG"; A_OUT="$OUT"
yes_ "20-cognito.sh completes" '[ "$RC" -eq 0 ]'
yes_ "exactly one create-managed-login-branding, with --settings and --assets and WITHOUT --use-cognito-provided-values" '[ "$(count_of "create-managed-login-branding")" -eq 1 ] && grep "create-managed-login-branding" "$LOG" | grep -q -- "--settings file://" && grep "create-managed-login-branding" "$LOG" | grep -q -- "--assets file://" && ! grep "managed-login-branding" "$LOG" | grep -q -- "--use-cognito-provided-values"'
yes_ "the settings file is the repository one" 'grep "create-managed-login-branding" "$LOG" | grep -q "ops/hosted-demo/branding/settings.json"'
yes_ "created after the domain, read back with the merged defaults ONCE, before the user is created and before the host object is uploaded" 'c=$(line_of "create-user-pool-domain"); d=$(line_of "create-managed-login-branding"); r=$(line_of "describe-managed-login-branding-by-client"); u=$(line_of "cognito-idp admin-create-user --user-pool-id"); f=$(line_of "secrets/cognito.env"); [ "$c" -lt "$d" ] && [ "$d" -lt "$r" ] && [ "$r" -lt "$u" ] && [ "$u" -lt "$f" ] && [ "$(count_of "describe-managed-login-branding-by-client")" -eq 1 ] && grep "describe-managed-login-branding-by-client" "$LOG" | grep -q -- "--return-merged-resources"'
yes_ "the read-back asks for UseCognitoProvidedValues and every checked path (one value per check)" 'n=$(grep -c . "$B/checks.tsv"); [ "$(grep "describe-managed-login-branding-by-client" "$LOG" | grep -o "ManagedLoginBranding.Settings" | wc -l)" -eq "$n" ] && grep "describe-managed-login-branding-by-client" "$LOG" | grep -q "ManagedLoginBranding.UseCognitoProvidedValues"'
yes_ "the branding id is recorded for teardown, and the script says it verified the settings" 'grep -q "^COGNITO_BRANDING_ID=" "$A_RD/state.env" && printf "%s" "$A_OUT" | grep -q "branding verified"'

echo "=== C. the invitation opt-in pool gets the same style"
new_env i; launch ok "EMPLOYEE_INVITATIONS=yes ADMIN_EMAIL=real-admin@inbox.admin-mail.net"; run ok "ADMIN_EMAIL=real-admin@inbox.admin-mail.net" "$OPS/20-cognito.sh" "$RID"
yes_ "opt-in: one branded create (settings and assets, no provided values) and one read-back" '[ "$RC" -eq 0 ] && [ "$(count_of "create-managed-login-branding")" -eq 1 ] && ! grep "managed-login-branding" "$LOG" | grep -q -- "--use-cognito-provided-values" && grep "create-managed-login-branding" "$LOG" | grep -q -- "--settings file://" && [ "$(count_of "describe-managed-login-branding-by-client")" -eq 1 ]'

echo "=== D. a fallback to AWS's default theme, or any drift from the repository, STOPS the launch"
new_env d; launch ok; run ok "FAKE_BRANDING_DEFAULT=1" "$OPS/20-cognito.sh" "$RID"; D_RD="$RD"; D_RID="$RID"; D_LOG="$LOG"; D_OUT="$OUT"; D_RC=$RC; D_RUNS="$RUNS"; D_FDIR="$FDIR"
yes_ "Cognito reporting its provided values: 20-cognito.sh exits non-zero and says the Payroll Insight branding is NOT in effect" '[ "$D_RC" -ne 0 ] && printf "%s" "$D_OUT" | grep -q "provided (default AWS) theme" && printf "%s" "$D_OUT" | grep -q "NOT in effect"'
yes_ "nothing after the branding ran: no user, no password, no upload of the host object" '! grep -q "cognito-idp admin-create-user --user-pool-id" "$D_LOG" && ! grep -q "admin-set-user-password" "$D_LOG" && ! grep -q "secrets/cognito.env" "$D_LOG" && ! grep -q "^COGNITO_ENV_UPLOADED" "$D_RD/state.env"'
yes_ "the branding id is already in state, so teardown can remove what exists" 'grep -q "^COGNITO_BRANDING_ID=" "$D_RD/state.env"'
RUNS="$D_RUNS"; FDIR="$D_FDIR"; LOG="$D_LOG"
run ok "" "$OPS/90-teardown.sh" "$D_RID" --yes
yes_ "teardown after that stop deletes the branding, the client, the domain and the pool, and exits 0" '[ "$RC" -eq 0 ] && grep -q "delete-managed-login-branding" "$LOG" && grep -q "delete-user-pool-client" "$LOG" && grep -q "delete-user-pool-domain" "$LOG" && grep -q "delete-user-pool --user-pool-id" "$LOG"'
new_env e; launch ok; run ok "FAKE_BRANDING_DRIFT=7" "$OPS/20-cognito.sh" "$RID"
yes_ "one checked setting differing from the repository (a setting Cognito ignored or changed): stops, and names the setting" '[ "$RC" -ne 0 ] && printf "%s" "$OUT" | grep -q "branding setting .* is .ffffffff. in Cognito but the repository specifies" && ! grep -q "secrets/cognito.env" "$LOG"'
# the verifier against a REAL fallback, not a switch: a style created by hand with provided values is then verified
new_env g
G_OUT="$( ( set +e; export FAKE_LOG="$LOG" FAKE_DIR="$FDIR" PATH="$BIN:$PATH" HOSTED_DEMO_RUNS_DIR="$RUNS"; . "$OPS/lib.sh"; awsr cognito-idp create-managed-login-branding --user-pool-id ap-southeast-1_Tpool01 --client-id c1 --use-cognito-provided-values >/dev/null ) ; verify_in_subshell "" ap-southeast-1_Tpool01 c1 )"
yes_ "verify_branding refuses a style that was created with --use-cognito-provided-values (the old launch behaviour)" 'printf "%s" "$G_OUT" | grep -q "provided (default AWS) theme" && ! printf "%s" "$G_OUT" | grep -q "rc=0"'
new_env h
( set +e; export FAKE_LOG="$LOG" FAKE_DIR="$FDIR" PATH="$BIN:$PATH" HOSTED_DEMO_RUNS_DIR="$RUNS"; . "$OPS/lib.sh"; : > "$TMP/assets.json"; printf '[{"Category":"FORM_LOGO"}]' > "$TMP/assets.json"
  awsr cognito-idp create-managed-login-branding --user-pool-id ap-southeast-1_Tpool01 --client-id c1 --settings "$(fileurl "$B/settings.json")" --assets "$(fileurl "$TMP/assets.json")" >/dev/null )
H_OUT="$(verify_in_subshell "" ap-southeast-1_Tpool01 c1)"
yes_ "verify_branding accepts a style that came from the repository settings (the check does not simply always fail)" 'printf "%s" "$H_OUT" | grep -q "branding verified" && printf "%s" "$H_OUT" | grep -q "rc=0"'
mkdir -p "$TMP/thin"; head -3 "$B/checks.tsv" > "$TMP/thin/checks.tsv"
T_OUT="$(verify_in_subshell "$TMP/thin" ap-southeast-1_Tpool01 c1)"
yes_ "a checks file that is nearly empty is refused rather than treated as verified" 'printf "%s" "$T_OUT" | grep -q "too few checks"'

# a setting Cognito omits: the stand-in answers None for any path that Cognito's schema (the repository's own checks) lacks, as the real CLI prints a missing key
mkdir -p "$TMP/omit"
{ cat "$B/checks.tsv"; for m in lightMode darkMode; do for k in backgroundColor borderColor; do printf 'components.alert.%s.defaults.%s\tffffffff\tliteral\n' "$m" "$k"; done; done; } > "$TMP/omit/checks.tsv"
O_OUT="$(verify_in_subshell "$TMP/omit" ap-southeast-1_Tpool01 c1)"
yes_ "a setting Cognito omits (the old components.alert.*.defaults paths) stops the verifier, names the setting, and says Cognito does not support it" 'printf "%s" "$O_OUT" | grep -q "branding setting .components.alert.lightMode.defaults.backgroundColor. is missing from Cognito" && ! printf "%s" "$O_OUT" | grep -q "rc=0"'
O2_OUT="$(FAKE_BRANDING_OMIT=components.primaryButton.lightMode.defaults.backgroundColor verify_in_subshell "" ap-southeast-1_Tpool01 c1)"
yes_ "a supported setting that Cognito drops from its response (primary button colour) also stops the verifier" 'printf "%s" "$O2_OUT" | grep -q "components.primaryButton.lightMode.defaults.backgroundColor. is missing from Cognito" && ! printf "%s" "$O2_OUT" | grep -q "rc=0"'
yes_ "the repository no longer contains the unsupported alert defaults, in either mode, in settings.json or checks.tsv" '! grep -q "components.alert.[a-zA-Z]*Mode.defaults" "$B/checks.tsv" && ! tr -d " \n" < "$B/settings.json" | grep -q "\"alert\":{[^}]*\"[a-zA-Z]*Mode\":{\"defaults\""'
yes_ "every checked path is one that AWS documents in its sample response (branding/aws-documented-paths.txt), so an undocumented setting cannot be added by guesswork" 'cut -f1 "$B/checks.tsv" | while read -r p; do grep -qxF "$p" "$B/aws-documented-paths.txt" || { echo "undocumented: $p"; exit 1; }; done'

echo "=== D2. an AWS failure while creating the style is reported as itself"
new_env j; launch ok; run ok "FAKE_FAIL_CALL=create-managed-login-branding" "$OPS/20-cognito.sh" "$RID"
yes_ "create failure: exits non-zero, shows AWS's own error, names the branding creation, and is NOT reported as a bad state value" '[ "$RC" -ne 0 ] && [[ "$OUT" == *"synthetic failure injected"* ]] && [[ "$OUT" == *"refused to create the managed-login branding"* ]] && [[ "$OUT" != *"bad state value"* ]]'
yes_ "nothing after the failed create ran (no read-back, no user), and no empty branding id was recorded" '! grep -q "describe-managed-login-branding-by-client" "$LOG" && ! grep -q "cognito-idp admin-create-user --user-pool-id" "$LOG" && ! grep -q "^COGNITO_BRANDING_ID=" "$RD/state.env"'

echo "=== E. the authentication behaviour the branding must not touch"
yes_ "the app client is unchanged: confidential, code flow, scope openid, callback from the host name, revocation on" 'grep "create-user-pool-client" "$A_LOG" | grep -q -- "--generate-secret" && grep "create-user-pool-client" "$A_LOG" | grep -q -- "--allowed-o-auth-flows code" && grep "create-user-pool-client" "$A_LOG" | grep -q -- "--allowed-o-auth-scopes openid" && grep "create-user-pool-client" "$A_LOG" | grep -q "https://$HOSTN/api/auth/hosted/callback" && grep "create-user-pool-client" "$A_LOG" | grep -q -- "--enable-token-revocation"'
yes_ "the domain is still managed login v2, and the Admin user is still created after the branding" 'grep "create-user-pool-domain" "$A_LOG" | grep -q -- "--managed-login-version 2" && grep -q "cognito-idp admin-create-user --user-pool-id" "$A_LOG"'
yes_ "the branding step never changes the pool itself (no update-user-pool)" '! grep -q "update-user-pool " "$A_LOG"'

echo "=== F. the runbook preflight"
RB="$ROOT/docs/hosted-demo-runbook.md"
yes_ "the runbook requires reviewing the whole authentication flow on desktop and mobile, in light and dark, BEFORE the next paid window" 'grep -qi "preflight" "$RB" && grep -qi "before .*paid" "$RB" && grep -qi "desktop and mobile" "$RB" && grep -qi "light and dark" "$RB" && grep -qi "first-time password" "$RB" && grep -qi "forgot" "$RB"'

echo; echo "branding offline tests: $PASSES passed, $FAILS failed"; [ "$FAILS" -eq 0 ]
