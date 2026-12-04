#!/usr/bin/env bash
# Certificate for DEMO_HOST, with the host's HTTPS rule restricted to ALLOWED_HTTPS_CIDR throughout. Let's Encrypt validates from the public internet and
# publishes no fixed source range, so a CIDR-restricted host cannot be reached by HTTP-01 on 443 or 80. Two paths, chosen at launch (CERT_METHOD):
#   dns01-file  (recommended with a restricted CIDR) the certificate was obtained OFF the host by the DNS-01 challenge (docs/hosted-demo-runbook.md, section 3);
#               no ingress is ever added. The key travels through the private bucket for minutes and is deleted and verified gone.
#   http01      port 80 is opened to 0.0.0.0/0 ONLY for the issuance window (acknowledged with ALLOW_PORT80_WINDOW=yes at launch), then revoked and
#               verified; port 443 stays restricted the whole time. A trap revokes the rule on any failure.
# Needs: dns01-file -> CERT_DIR ; http01 -> ACME_EMAIL, CERTBOT_IMAGE. Usage: 30-certificate.sh <run id>
. "$(dirname "$0")/lib.sh"
. "$HERE/cert-lib.sh"; . "$HERE/host-lib.sh"
check_region_env; check_account
pick_run "${1:-}"; load_state
[ "$ACCOUNT_ID" = "$EXPECTED_ACCOUNT_ID" ] || die "this run belongs to a different account"
within_time_box; umask 077
[ -n "${INSTANCE_ID:-}" ] && [ -n "${ELASTIC_IP:-}" ] || die "the host and its address are not recorded for this run"
HOST="$DEMO_HOST_NAME"
close_port80() {
  if [ "${PORT80_RULE_OPEN:-no}" = yes ]; then
    awsr ec2 revoke-security-group-ingress --group-id "$SG_RUNNER" --ip-permissions 'IpProtocol=tcp,FromPort=80,ToPort=80,IpRanges=[{CidrIp=0.0.0.0/0}]' >/dev/null 2>&1 && { rec PORT80_RULE_OPEN closed; PORT80_RULE_OPEN=closed; }
  fi
}
drop_tls_objects() { awsr s3 rm "s3://$BUCKET/secrets/tls/" --recursive --only-show-errors >/dev/null 2>&1 || true; }
trap 'rc=$?; close_port80; drop_tls_objects; [ $rc -eq 0 ] || echo "STOPPED (exit $rc). Port 80 rule: ${PORT80_RULE_OPEN:-never opened}. Teardown: bash ops/hosted-demo/90-teardown.sh $RUN_ID" >&2' EXIT

say "DNS: $HOST must resolve to $ELASTIC_IP"
ok=no
if [ "$CERT_METHOD_USED" = local-ca ]; then
  ok=skip; echo "INFO local-ca: no DNS record exists or is needed. $HOST is mapped in the viewing PC's hosts file to $ELASTIC_IP (local-ca.sh commands prints the line); smoke test 50 checks it"
fi
for i in $(seq 1 "${CERT_DNS_ATTEMPTS:-30}"); do
  [ "$ok" = skip ] && break
  if resolve_host "$HOST" | grep -qxF "$ELASTIC_IP"; then ok=yes; break; fi
  [ "$i" -eq 1 ] && echo "   waiting for the A record: $HOST A $ELASTIC_IP (TTL 60)"; sleep "${CERT_DNS_SECONDS:-20}"
done
if [ "$ok" = skip ]; then :
elif [ "$ok" = yes ]; then echo "PASS $HOST resolves to the Elastic IP"
elif [ "$CERT_METHOD_USED" = http01 ]; then die "$HOST does not resolve to $ELASTIC_IP; Let's Encrypt cannot validate it. Create the A record and re-run"
else echo "WARN $HOST does not resolve to $ELASTIC_IP yet (not needed for DNS-01 issuance; needed before anyone can sign in)"; fi

case "$CERT_METHOD_USED" in
  dns01-file|local-ca)
    : "${CERT_DIR:?export CERT_DIR=<directory holding fullchain.pem and privkey.pem from the DNS-01 issuance>}"
    out="$(cert_check "$CERT_DIR/fullchain.pem" "$CERT_DIR/privkey.pem" "$HOST" "$DEADLINE_EPOCH")" || die "CERT_DIR does not hold a usable certificate: $out"
    echo "PASS (owner side) $out"
    if [ "$CERT_METHOD_USED" = local-ca ]; then
      : "${LOCAL_CA_CERT:?export LOCAL_CA_CERT=<path of the PUBLIC demo CA certificate>}"
      out="$(local_ca_check "$LOCAL_CA_CERT" "$CERT_DIR" "$HOST" "$DEADLINE_EPOCH")" || die "the local-ca certificate is not usable: $out"; echo "PASS (owner side) $out"
      awsr s3 cp "$(lp "$LOCAL_CA_CERT")" "s3://$BUCKET/secrets/tls/ca.pem" --only-show-errors    # PUBLIC certificate only, so the host can verify its own HTTPS check
    fi
    awsr s3 cp "$(lp "$CERT_DIR/fullchain.pem")" "s3://$BUCKET/secrets/tls/fullchain.pem" --only-show-errors
    awsr s3 cp "$(lp "$CERT_DIR/privkey.pem")" "s3://$BUCKET/secrets/tls/privkey.pem" --only-show-errors
    if [ "$CERT_METHOD_USED" = local-ca ]; then run_host_stage cert-install LOCAL_CA=yes || die "the host did not accept the certificate"
    else run_host_stage cert-install || die "the host did not accept the certificate"; fi
    ;;
  http01)
    : "${ACME_EMAIL:?}" "${CERTBOT_IMAGE:?}"
    [[ "$ACME_EMAIL" =~ ^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+$ ]] || die "ACME_EMAIL is not an email address"
    [[ "$CERTBOT_IMAGE" =~ ^[a-z0-9./_:@-]+$ ]] || die "CERTBOT_IMAGE is not an image reference"
    say "opening TCP 80 to 0.0.0.0/0 for the issuance window only (443 stays restricted to $HTTPS_CIDR)"
    awsr ec2 authorize-security-group-ingress --group-id "$SG_RUNNER" --ip-permissions 'IpProtocol=tcp,FromPort=80,ToPort=80,IpRanges=[{CidrIp=0.0.0.0/0,Description=acme-http01-window}]' >/dev/null
    rec PORT80_RULE_OPEN yes
    verify_ingress yes
    run_host_stage cert-http01 "CERTBOT_IMAGE=$CERTBOT_IMAGE" "ACME_EMAIL=$ACME_EMAIL" || die "certificate issuance failed"
    close_port80
    ;;
  *) die "unknown certificate method '$CERT_METHOD_USED' in state.env" ;;
esac

drop_tls_objects
for k in fullchain.pem privkey.pem ca.pem; do
  if awsr s3api head-object --bucket "$BUCKET" --key "secrets/tls/$k" >/dev/null 2>&1; then die "secrets/tls/$k is still in the bucket"; fi
done
echo "PASS the certificate objects are gone from the bucket (the key stays only on the host)"
rec TLS_OBJECTS_REMOVED yes
verify_ingress no || die "ingress is not restricted as required"
say "certificate installed; HTTPS stays restricted to $HTTPS_CIDR"
echo "NEXT: bash ops/hosted-demo/40-stages.sh $RUN_ID all"
