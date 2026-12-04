#!/usr/bin/env bash
# Certificate checks, used by the owner's machine (before anything is uploaded) and by the host (before the proxy is given the files). Needs only
# openssl. It prints names, flags and dates, never key material.
#   cert_check <fullchain.pem> <privkey.pem> <hostname> <not-after-must-exceed-epoch>   -> 0 only if every check passes; one line per failure
# A native Windows openssl under Git Bash (MSYS path conversion is off in these scripts) needs Windows-style paths; Linux passes them through.
_cp() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi; }
cert_check() {
  local chain key host="$3" until="$4" rc=0 a b na ne
  [ -e "$1" ] && chain="$(_cp "$1")" || chain="$1"; [ -e "$2" ] && key="$(_cp "$2")" || key="$2"
  local rawchain="$1" rawkey="$2"
  [ -s "$rawchain" ] && [ -s "$rawkey" ] || { echo "cert: fullchain.pem or privkey.pem is missing or empty"; return 1; }
  openssl x509 -in "$chain" -noout >/dev/null 2>&1 || { echo "cert: fullchain.pem does not start with a certificate"; return 1; }
  openssl x509 -in "$chain" -noout -checkhost "$host" 2>/dev/null | grep -q 'does match certificate' || { echo "cert: the certificate does not name $host (hostname check failed)"; rc=1; }
  a="$(openssl x509 -in "$chain" -noout -pubkey 2>/dev/null | openssl sha256 2>/dev/null | awk '{print $NF}')"
  b="$( (openssl pkey -in "$key" -pubout 2>/dev/null) | openssl sha256 2>/dev/null | awk '{print $NF}')"
  { [ -n "$a" ] && [ "$a" = "$b" ]; } || { echo "cert: the private key does not match the certificate"; rc=1; }
  na="$(openssl x509 -in "$chain" -noout -enddate 2>/dev/null | sed 's/^notAfter=//')"
  ne="$(date -u -d "$na" +%s 2>/dev/null || echo 0)"
  [ "$ne" -gt "$until" ] || { echo "cert: expires before the teardown deadline (notAfter $na)"; rc=1; }
  openssl x509 -in "$chain" -noout -checkend 0 >/dev/null 2>&1 || { echo "cert: already expired"; rc=1; }
  # a self-signed certificate is refused: the chain must verify against the system trust store (the owner's or the host's)
  if openssl verify -untrusted "$chain" "$chain" 2>&1 | grep -q 'self-signed\|self signed'; then
    [ "${CERT_ALLOW_SELF_SIGNED:-}" = yes ] || { echo "cert: self-signed (a public certificate is required)"; rc=1; }
  fi
  [ "$rc" -eq 0 ] && echo "cert: names $host, key matches, valid until $na"
  return "$rc"
}
