#!/usr/bin/env bash
# The domain-free option, owner's PC only: NO AWS call and no change to the PC. A throw-away demo CA, name-constrained to ONE reserved name, and a leaf
# certificate for it. The CA private key stays in <dir>/ca/ on this PC; only <dir>/leaf/ (fullchain.pem and privkey.pem) is ever uploaded (CERT_DIR).
#   local-ca.sh init   <dir>          needs DEMO_HOST (e.g. hr-demo.test)     -> <dir>/ca/ca.pem (public) and <dir>/ca/ca.key (private, stays here)
#   local-ca.sh issue  <dir>          needs DEMO_HOST, DEMO_DEADLINE_UTC      -> <dir>/leaf/fullchain.pem, <dir>/leaf/privkey.pem (valid past the deadline)
#   local-ca.sh commands <dir> [run]  prints the Windows commands to add and to remove the hosts mapping and the CA trust (it runs none of them)
#   local-ca.sh wipe   <dir> --yes    deletes the directory, CA key included
# <dir> must be outside this repository.
. "$(dirname "$0")/lib.sh"
. "$HERE/cert-lib.sh"
need openssl
cmd="${1:-}"; dir="${2:-}"
[ -n "$cmd" ] && [ -n "$dir" ] || die "usage: local-ca.sh init|issue|commands|wipe <dir>  (see the header of this script)"
mkdir -p "$dir" || die "cannot create $dir"; dir="$(cd "$dir" && pwd)"
case "$dir/" in "$ROOT_DIR"/*) die "the CA directory must be outside the repository ($ROOT_DIR)";; esac
CA="$dir/ca"; LEAF="$dir/leaf"
host_ok() { : "${DEMO_HOST:?export DEMO_HOST=<name under .test, .example or .internal>}"; valid_local_host "$DEMO_HOST" || die "DEMO_HOST must be a lowercase name under .test, .example or .internal"; local oc; oc="$(check_origin "$DEMO_HOST")" || die "$oc"; }
epoch_of() { date -u -d "$(openssl x509 -in "$(_cp "$1")" -noout -enddate | sed 's/^notAfter=//')" +%s; }

case "$cmd" in
  init)
    host_ok; [ ! -e "$CA/ca.key" ] || die "$CA/ca.key already exists; refusing to overwrite (use wipe first)"
    mkdir -p "$CA"; chmod 700 "$dir" "$CA" 2>/dev/null || true; umask 077
    openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:3072 -out "$(_cp "$CA/ca.key")" 2>/dev/null || die "could not create the CA key"
    openssl req -x509 -new -key "$(_cp "$CA/ca.key")" -sha256 -days "${LOCAL_CA_DAYS:-14}" -subj "/CN=hrp-demo local CA for $DEMO_HOST" \
      -addext "basicConstraints=critical,CA:TRUE,pathlen:0" -addext "keyUsage=critical,keyCertSign,cRLSign" -addext "nameConstraints=critical,permitted;DNS:$DEMO_HOST" \
      -out "$(_cp "$CA/ca.pem")" 2>/dev/null || die "could not create the CA certificate"
    chmod 600 "$CA/ca.key" 2>/dev/null || true; chmod 644 "$CA/ca.pem" 2>/dev/null || true
    say "demo CA created, valid ${LOCAL_CA_DAYS:-14} days, able to certify only $DEMO_HOST"
    echo "CA key (private, never upload): $CA/ca.key"; echo "CA certificate (public):        $CA/ca.pem"
    echo "NEXT: export DEMO_DEADLINE_UTC=...; bash ops/hosted-demo/local-ca.sh issue \"$dir\"" ;;
  issue)
    host_ok; : "${DEMO_DEADLINE_UTC:?export DEMO_DEADLINE_UTC=<the same deadline you will launch with>}"
    [ -s "$CA/ca.key" ] && [ -s "$CA/ca.pem" ] || die "run local-ca.sh init first"
    dl="$(iso_to_epoch "$DEMO_DEADLINE_UTC")" || die "DEMO_DEADLINE_UTC must look like 2026-12-05T09:00:00Z"
    now="${NOW_EPOCH:-$(date -u +%s)}"; [ "$dl" -gt "$now" ] || die "the deadline is in the past"
    days=$(( (dl - now) / 86400 + 2 ))
    ca_end="$(epoch_of "$CA/ca.pem")"; [ $((now + days * 86400)) -le "$ca_end" ] || die "the CA expires before a certificate covering the deadline could end; run wipe and init again"
    rm -rf "$LEAF"; mkdir -p "$LEAF"; umask 077
    openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$(_cp "$LEAF/privkey.pem")" 2>/dev/null || die "could not create the leaf key"
    printf 'subjectAltName=DNS:%s\nbasicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\n' "$DEMO_HOST" > "$dir/leaf.ext"
    openssl req -new -key "$(_cp "$LEAF/privkey.pem")" -subj "/CN=$DEMO_HOST" -out "$(_cp "$dir/leaf.csr")" 2>/dev/null || die "could not create the request"
    openssl x509 -req -in "$(_cp "$dir/leaf.csr")" -CA "$(_cp "$CA/ca.pem")" -CAkey "$(_cp "$CA/ca.key")" -CAcreateserial -CAserial "$(_cp "$dir")/ca.srl" -days "$days" -sha256 \
      -extfile "$(_cp "$dir/leaf.ext")" -out "$(_cp "$LEAF/fullchain.pem")" >/dev/null 2>&1 || die "the CA could not sign the request"
    rm -f "$dir/leaf.csr" "$dir/leaf.ext"; chmod 600 "$LEAF/privkey.pem" 2>/dev/null || true
    out="$(local_ca_check "$CA/ca.pem" "$LEAF" "$DEMO_HOST" "$dl")" || die "$out"; echo "PASS $out"
    out="$(cert_check "$LEAF/fullchain.pem" "$LEAF/privkey.pem" "$DEMO_HOST" "$dl")" || die "$out"; echo "PASS $out"
    echo "NEXT: export CERT_METHOD=local-ca CERT_DIR=\"$LEAF\" LOCAL_CA_CERT=\"$CA/ca.pem\" ALLOWED_HTTPS_CIDR=<your public IP>/32 DEMO_HOST=$DEMO_HOST"
    echo "      trust the CA and (after launch) map the host name: bash ops/hosted-demo/local-ca.sh commands \"$dir\" [run id]" ;;
  commands)
    host_ok; [ -s "$CA/ca.pem" ] || die "run local-ca.sh init first"
    ip="<ELASTIC_IP from 10-launch.sh>"
    if [ -n "${3:-}" ]; then use_run "$3" >/dev/null; [ -f "$STATE" ] && { set +u; . "$STATE"; set -u; [ -n "${ELASTIC_IP:-}" ] && ip="$ELASTIC_IP"; }; fi
    fp="$(openssl x509 -in "$(_cp "$CA/ca.pem")" -noout -fingerprint -sha1 | sed 's/^.*=//; s/://g')"
    capath="$CA/ca.pem"; command -v cygpath >/dev/null 2>&1 && capath="$(cygpath -w "$capath")"
    cat <<EOT
# Everything below is for YOU to run in Windows PowerShell on the viewing PC. This script runs none of it.
# --- A. hosts mapping (Administrator PowerShell); marker "# hrp-demo" lets the removal find exactly this line ---
\$h = "\$env:SystemRoot\System32\drivers\etc\hosts"
Add-Content -Path \$h -Value "$ip $DEMO_HOST # hrp-demo" -Encoding Ascii
ipconfig /flushdns
[System.Net.Dns]::GetHostAddresses("$DEMO_HOST")          # must print $ip
# --- B. trust the demo CA for THIS Windows user only (no administrator; Windows asks you to confirm) ---
certutil -user -addstore Root "$capath"
certutil -user -store Root $fp                            # shows it; the CA can certify only $DEMO_HOST
# --- C. REMOVE both, after teardown ---
\$h = "\$env:SystemRoot\System32\drivers\etc\hosts"       # Administrator PowerShell
(Get-Content \$h) | Where-Object { \$_ -notmatch '# hrp-demo\$' } | Set-Content -Path \$h -Encoding Ascii
ipconfig /flushdns
certutil -user -delstore Root $fp
certutil -user -store Root $fp                            # must now say the certificate was not found
# Firefox keeps its own store (Settings > Privacy & Security > Certificates > View > Authorities); Edge and Chrome use the Windows store.
EOT
    ;;
  wipe)
    [ "${3:-}" = --yes ] || die "wipe deletes $dir including the CA key; add --yes"
    rm -rf "$dir"; say "deleted $dir" ;;
  *) die "unknown command '$cmd'" ;;
esac
