#!/usr/bin/env bash
# Payroll Insight branding for Cognito's managed login pages (sign-in, first-time password change, and every step of password recovery share one style per app client).
# SOURCE this file after lib.sh. It makes no AWS call until apply_branding runs. Version-controlled inputs, all under ops/hosted-demo/branding/:
#   settings.json  the style, written with the app's own colour tokens (frontend/src/styles.css; a test keeps them in step)
#   checks.tsv     <setting path> TAB <expected value> TAB <source>: what apply_branding reads back from Cognito after creating the style
#   logo-*.svg, favicon.svg  the wordmark (light and dark) and the tab icon
# A pool is NEVER left on AWS's own default theme: the style is created from these files (no --use-cognito-provided-values), then read back with the merged defaults
# (one call), and the launch stops if Cognito reports the provided values in use or any checked setting differs from the repository. That stop is the guard against a
# silent fallback (a rejected, ignored or mistyped setting) and against Cognito changing its settings schema.
BRANDING_DIR="$HERE/branding"

branding_assets_json() { # <out file>: the three images as a CLI assets list (the CLI wants the bytes base64-encoded)
  local f="$BRANDING_DIR" out="$1" a b c
  for x in logo-light.svg logo-dark.svg favicon.svg; do [ -s "$f/$x" ] || die "missing branding file $f/$x"; done
  a="$(openssl base64 -A -in "$(lp "$f/logo-light.svg")")"; b="$(openssl base64 -A -in "$(lp "$f/logo-dark.svg")")"; c="$(openssl base64 -A -in "$(lp "$f/favicon.svg")")"
  printf '[{"Category":"FORM_LOGO","ColorMode":"LIGHT","Extension":"SVG","Bytes":"%s"},{"Category":"FORM_LOGO","ColorMode":"DARK","Extension":"SVG","Bytes":"%s"},{"Category":"FAVICON_SVG","ColorMode":"DYNAMIC","Extension":"SVG","Bytes":"%s"}]' "$a" "$b" "$c" > "$out"
}

# The read-back: one describe call asking for UseCognitoProvidedValues plus every path in checks.tsv, compared with the expected values (case-insensitive: Cognito prints True/False).
verify_branding() { # <pool id> <client id>
  local pool="$1" cid="$2" q="ManagedLoginBranding.UseCognitoProvidedValues" got p v s i=0 line
  local -a paths=() want=() have=()
  [ -s "$BRANDING_DIR/checks.tsv" ] || die "missing $BRANDING_DIR/checks.tsv"
  while IFS=$'\t' read -r p v s || [ -n "$p" ]; do
    [ -n "$p" ] || continue
    [[ "$p" =~ ^[A-Za-z0-9.]+$ ]] || die "bad path in checks.tsv: $p"
    paths+=("$p"); want+=("$(printf '%s' "$v" | tr 'A-Z' 'a-z')"); q="$q,ManagedLoginBranding.Settings.$p"
  done < "$BRANDING_DIR/checks.tsv"
  [ "${#paths[@]}" -ge 20 ] || die "checks.tsv has too few checks (${#paths[@]}): refusing to treat the branding as verified"
  got="$(awsr cognito-idp describe-managed-login-branding-by-client --user-pool-id "$pool" --client-id "$cid" --return-merged-resources --query "[$q]" --output text | tr -d '\r')" \
    || die "could not read the branding back from Cognito"
  read -r -a have <<<"$(printf '%s' "$got" | tr 'A-Z' 'a-z')"
  [ "${have[0]:-}" = false ] || die "Cognito reports its own provided (default AWS) theme for this app client: the Payroll Insight branding is NOT in effect"
  [ "${#have[@]}" -eq $((${#paths[@]} + 1)) ] || die "the branding read-back has ${#have[@]} values, expected $((${#paths[@]} + 1)): a setting was dropped"
  for p in "${paths[@]}"; do
    i=$((i + 1))
    [ "${have[$i]}" != none ] || [ "${want[$((i - 1))]}" = none ] || die "branding setting '$p' is missing from Cognito's response: Cognito does not support it (or dropped it), so the style is not what the repository specifies. Remove it from settings.json and checks.tsv, or fix its name"
    [ "${have[$i]}" = "${want[$((i - 1))]}" ] || die "branding setting '$p' is '${have[$i]}' in Cognito but the repository specifies '${want[$((i - 1))]}' (a fallback to the default theme, or a setting Cognito ignored)"
  done
  echo "   branding verified: $((${#paths[@]})) settings read back from Cognito match ops/hosted-demo/branding/"
}

apply_branding() { # <pool id> <client id>: create the style from the repository files, record its id, verify it
  local pool="$1" cid="$2" tmp bid rc=0
  [ -s "$BRANDING_DIR/settings.json" ] || die "missing $BRANDING_DIR/settings.json"
  tmp="$(mktemp -d)"; branding_assets_json "$tmp/assets.json"
  # Capture first: a failed create must be reported as itself. Inside rec "$(...)" the failure is swallowed and AWS's error text reaches rec as a "bad state value".
  bid="$(awsr cognito-idp create-managed-login-branding --user-pool-id "$pool" --client-id "$cid" \
    --settings "$(fileurl "$BRANDING_DIR/settings.json")" --assets "$(fileurl "$tmp/assets.json")" --query ManagedLoginBranding.ManagedLoginBrandingId --output text)" || rc=$?   # no pipe: its status would be tr's, not aws's
  bid="${bid//$'\r'/}"
  rm -rf "$tmp"
  [ "$rc" -eq 0 ] && [ -n "$bid" ] || die "Cognito refused to create the managed-login branding (aws exit $rc): see the AWS error above"
  rec COGNITO_BRANDING_ID "$bid"
  verify_branding "$pool" "$cid"
}
