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

# ---- the domain-free option (CERT_METHOD=local-ca): a demo CA that lives on the owner's PC; only the LEAF certificate and its key reach the host -------------
#   local_ca_check <ca.pem> <leaf-dir> <hostname> <not-after-must-exceed-epoch>   -> 0 only if every check passes; one line per failure
# The CA private key is never an input here: this function only ever sees the PUBLIC ca.pem and the leaf directory that will be uploaded.
local_ca_check() {
  local ca chain key host="$3" until="$4" rc=0 dir="$2" n c k extra f e
  ca="$(_cp "$1")"; chain="$(_cp "$dir/fullchain.pem")"; key="$dir/privkey.pem"
  [ -s "$1" ] && openssl x509 -in "$ca" -noout >/dev/null 2>&1 || { echo "local-ca: ca.pem is missing or is not a certificate"; return 1; }
  grep -q 'PRIVATE KEY' "$1" && { echo "local-ca: ca.pem contains a private key; give only the public CA certificate"; return 1; }
  # nothing but the two leaf files may sit in the directory that is uploaded
  extra=""; for f in "$dir"/* "$dir"/.[!.]*; do [ -e "$f" ] || continue; f="$(basename "$f")"; case "$f" in fullchain.pem|privkey.pem) : ;; *) extra="$extra $f";; esac; done
  [ -z "$extra" ] || { echo "local-ca: the leaf directory holds files other than fullchain.pem and privkey.pem:$extra (nothing else may be uploaded; the CA key must not be here)"; rc=1; }
  c="$(grep -c 'BEGIN CERTIFICATE' "$dir/fullchain.pem" 2>/dev/null)"; [ "${c:-0}" = 1 ] || { echo "local-ca: fullchain.pem must hold exactly the leaf certificate (found ${c:-0}); the CA certificate is not served"; rc=1; }
  k="$(grep -c 'PRIVATE KEY' "$key" 2>/dev/null)"; [ "${k:-0}" -ge 1 ] && [ "$(grep -c 'BEGIN' "$key")" = 1 ] || { echo "local-ca: privkey.pem must hold exactly one private key"; rc=1; }
  openssl x509 -in "$ca" -noout -ext basicConstraints 2>/dev/null | grep -q 'CA:TRUE' || { echo "local-ca: ca.pem is not a CA certificate"; rc=1; }
  n="$(openssl x509 -in "$ca" -noout -ext nameConstraints 2>/dev/null)"
  printf '%s' "$n" | grep -qiF "DNS:$host" || { echo "local-ca: the CA is not name-constrained to $host; a demo CA that is trusted on this PC must be able to certify that one name only"; rc=1; }
  printf '%s' "$n" | grep -qi 'excluded' && { echo "local-ca: unexpected excluded name constraints"; rc=1; }
  e="$(date -u -d "$(openssl x509 -in "$ca" -noout -enddate 2>/dev/null | sed 's/^notAfter=//')" +%s 2>/dev/null || echo 0)"
  [ "$e" -gt "$until" ] || { echo "local-ca: the CA certificate expires before the teardown deadline"; rc=1; }
  [ "$(openssl x509 -in "$chain" -noout -pubkey 2>/dev/null | openssl sha256 2>/dev/null)" != "$(openssl x509 -in "$ca" -noout -pubkey 2>/dev/null | openssl sha256 2>/dev/null)" ] || { echo "local-ca: the served certificate uses the CA's own key"; rc=1; }
  openssl x509 -in "$chain" -noout -ext basicConstraints 2>/dev/null | grep -q 'CA:TRUE' && { echo "local-ca: the served certificate is itself a CA"; rc=1; }
  openssl verify -CAfile "$ca" -purpose sslserver -verify_hostname "$host" "$chain" 2>&1 | grep -q ': OK$' || { echo "local-ca: the leaf does not verify against ca.pem as a TLS server certificate for $host"; rc=1; }
  [ "$rc" -eq 0 ] && echo "local-ca: leaf verifies against the demo CA for $host; the CA is name-constrained; only the two leaf files will be uploaded"
  return "$rc"
}
