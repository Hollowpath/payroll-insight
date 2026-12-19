#!/usr/bin/env bash
# STAND-IN for curl in the offline verification tests: it answers ONLY `curl --config <file>` (the harness's private token-endpoint calls) from the same stateful model as
# fake-cognito.sh, and passes every other call to the real curl in $REAL_CURL. It never contacts a network. The authorization "code" the test sends is FAKE.<sub>.<0|1> (1 = the
# step-up sign-in); the client secret must be the one the stand-in handed out. FAKE_COG_QUIRK=no-scope-issued makes the step-up token lack the scope; refresh-survives and
# signout-noop come from fake-cognito.sh's model too.
if [ "${1:-}" != --config ]; then exec "${REAL_CURL:-/usr/bin/curl}" "$@"; fi
cfg="$2"; C="$FAKE_DIR/cog"; mkdir -p "$C"
val() { sed -n "s/^$1 = \"\\(.*\\)\"\$/\\1/p" "$cfg" | head -1; }
url="$(val url)"; user="$(val user)"; data="$(val data)"; outf="$(val output)"
echo "curl $(basename "$url")" >> "$FAKE_LOG"            # the call is logged WITHOUT the config's content (it holds the secret and a token)
q() { [[ ",${FAKE_COG_QUIRK:-}," == *",$1,"* ]]; }
field() { printf '%s' "$data" | tr '&' '\n' | sed -n "s/^$1=//p" | head -1; }
uget() { sed -n "s/^$2=//p" "$C/users/$1" 2>/dev/null | head -1; }
uset() { local f="$C/users/$1"; grep -v "^$2=" "$f" > "$f.n" 2>/dev/null; printf '%s=%s\n' "$2" "$3" >> "$f.n"; mv "$f.n" "$f"; }
b64u() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }
jwt() { printf '{"alg":"none"}' | b64u; printf .; printf '%s' "$1" | b64u; printf .sig; }
reply() { printf '%s' "$2" > "$outf"; printf '%s' "$1"; exit 0; }
[[ "$url" == "$VERIFY_AUTH_BASE"/oauth2/* ]] || reply 000 ""
[ "$user" = "t1client0123456789abcdef:CLIENTSECRET0123456789ABCDEFGHIJ" ] || reply 401 '{"error":"invalid_client"}'
issue() { # sub step(0|1) nonce : quirks no-nonce, wrong-nonce, no-auth-time, stale-auth-time (prompt=login ignored), wrong-aud, no-scope-issued. Code format: FAKE.<sub>.<0|1>[.<nonce>]
  local s="$1" step="$2" nonce="${3:-}" ep rn now sc em n at_claim nn aud iss; ep="$(uget "$s" epoch)"; rn="$(( $(cat "$C/rn" 2>/dev/null || echo 0) + 1 ))"; echo "$rn" > "$C/rn"; now="$(date -u +%s)"
  sc="openid"; [ "$step" = 1 ] && ! q no-scope-issued && sc="openid aws.cognito.signin.user.admin"; em="$(uget "$s" email)"
  at_claim="\"auth_time\":$now,"; q no-auth-time && at_claim=""; q stale-auth-time && at_claim="\"auth_time\":$((now-3600)),"
  nn="\"nonce\":\"$nonce\","; { [ -z "$nonce" ] || q no-nonce; } && nn=""; q wrong-nonce && nn="\"nonce\":\"not-the-one-sent\","
  aud="t1client0123456789abcdef"; q wrong-aud && aud="someone-elses-client"; iss="https://cognito-idp.ap-southeast-1.amazonaws.com/ap-southeast-1_Tpool01"
  printf '{"id_token":"%s","access_token":"%s","refresh_token":"RT.%s.%s.%s","expires_in":300,"token_type":"Bearer"}' \
    "$(jwt "{\"sub\":\"$s\",\"email\":\"$em\",\"token_use\":\"id\",${nn}${at_claim}\"aud\":\"$aud\",\"iss\":\"$iss\",\"iat\":$now,\"exp\":$((now+300))}")" "$(jwt "{\"sub\":\"$s\",\"token_use\":\"access\",\"scope\":\"$sc\",\"exp\":$((now+300)),\"ep\":$ep,\"rn\":$rn}")" "$s" "$ep" "$rn" > "$outf"
}
case "$url" in
  */oauth2/token)
    case "$(field grant_type)" in
      authorization_code)
        code="$(field code)"; [[ "$code" =~ ^FAKE\.([0-9a-f-]{36})\.([01])(\.([A-Za-z0-9]+))?$ ]] || reply 400 '{"error":"invalid_grant"}'
        s="${BASH_REMATCH[1]}"; step="${BASH_REMATCH[2]}"; nonce="${BASH_REMATCH[4]:-}"
        [ -f "$C/users/$s" ] && [ "$(uget "$s" enabled)" = True ] || reply 400 '{"error":"invalid_grant"}'
        [ -n "$(field code_verifier)" ] && [ "$(field redirect_uri)" != "" ] || reply 400 '{"error":"invalid_request"}'
        [ "$(uget "$s" status)" != FORCE_CHANGE_PASSWORD ] || uset "$s" status CONFIRMED          # the browser's set-a-new-password page
        issue "$s" "$step" "$nonce"; printf 200; exit 0 ;;
      refresh_token)
        rt="$(field refresh_token)"; [[ "$rt" =~ ^RT\.([0-9a-f-]{36})\.([0-9]+)\.([0-9]+)$ ]] || reply 400 '{"error":"invalid_grant"}'
        s="${BASH_REMATCH[1]}"; ep="${BASH_REMATCH[2]}"
        [ -f "$C/users/$s" ] && [ "$ep" = "$(uget "$s" epoch)" ] || reply 400 '{"error":"invalid_grant"}'
        grep -qx "refresh $rt" "$C/revoked" 2>/dev/null && reply 400 '{"error":"invalid_grant"}'
        [ "$(uget "$s" enabled)" = True ] || q refresh-survives || reply 400 '{"error":"invalid_grant"}'
        issue "$s" 0; printf 200; exit 0 ;;
      *) reply 400 '{"error":"unsupported_grant_type"}' ;;
    esac ;;
  */oauth2/revoke)
    tk="$(field token)"; [[ "$tk" =~ ^RT\.[0-9a-f-]{36}\.[0-9]+\.([0-9]+)$ ]] || reply 400 '{"error":"invalid_request"}'
    echo "refresh $tk" >> "$C/revoked"; echo "access ${BASH_REMATCH[1]}" >> "$C/revoked"; reply 200 "" ;;
  *) reply 404 '{"error":"not_found"}' ;;
esac
