#!/usr/bin/env bash
# LOCAL focused checks of the two host fixes proven in the live run. No AWS, nothing leaves this machine. Needs Docker (compose config needs no images and starts nothing;
# the permission checks run in a throwaway Linux container from an image that must already exist locally, default postgres:16-alpine; nothing is pulled).
#   1. HOSTED_PUBLISH: docker-compose.hosted.yml appends the container port itself, so the value must be the HOST side only (0.0.0.0:443). Resolved with `docker compose config`.
#   2. proxy.conf: the stage runs with umask 077, so a plain download is mode 600 and the NON-ROOT nginx (uid 101) cannot read it. The real install_proxy_conf (extracted from
#      host-stages.sh) is run in a Linux container under umask 077 and read as uid 101. The TLS private key stays 640 root:101: readable by 101, not by any other uid.
#   3. static: the security group admits 443 only from the owner's CIDR; the base compose file is untouched.
# Run from Git Bash:  bash ops/hosted-demo/tests/test-host-fixes.sh
set -u
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; OPS="$HERE/.."; ROOT="$OPS/../.."; HS="$OPS/host-stages.sh"; PG_IMAGE="${PG_IMAGE:-postgres:16-alpine}"
FAILS=0; PASSES=0
ok()  { PASSES=$((PASSES+1)); echo "PASS $*"; }
bad() { FAILS=$((FAILS+1)); echo "FAIL $*"; }
eq()  { if [ "$2" = "$3" ]; then ok "$1"; else bad "$1 (got '$2', expected '$3')"; fi; }
command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1 || { echo "SKIP: Docker is not available"; exit 0; }
command -v python >/dev/null 2>&1 || PY=python3; PY="${PY:-python}"

ports_of() { # HOSTED_PUBLISH-or-UNSET -> "host_ip:published->target" of the proxy service, or ERROR
  local env=(); [ "$1" != UNSET ] && env=(HOSTED_PUBLISH="$1")
  ( cd "$ROOT" && env "${env[@]}" docker compose -f docker-compose.hosted.yml config --format json 2>/dev/null ) | "$PY" -c '
import json,sys
try: d=json.load(sys.stdin)
except Exception: print("ERROR"); sys.exit(0)
print(",".join("%s:%s->%s"%(p.get("host_ip",""),p.get("published",""),p.get("target","")) for p in d["services"]["proxy"].get("ports",[])))'
}

echo "=== 1. HOSTED_PUBLISH resolves to the intended mapping (docker compose config on the real file)"
VAL="$(sed -n 's/.*"HOSTED_PUBLISH=\([^"]*\)".*/\1/p' "$HS" | head -1)"
eq "host-stages.sh writes HOSTED_PUBLISH=0.0.0.0:443 into stack.env" "$VAL" "0.0.0.0:443"
eq "the value resolves to 0.0.0.0:443 -> container 8443 (exactly one mapping)" "$(ports_of "$VAL")" "0.0.0.0:443->8443"
R_OLD="$(ports_of 443:8443)"
[ "$R_OLD" = "ERROR" ] || [ "$R_OLD" != "0.0.0.0:443->8443" ] && ok "(regression) the old value 443:8443 does NOT resolve to the intended mapping (resolved: '$R_OLD')" || bad "old value resolved the same"
eq "unset: the default stays loopback only" "$(ports_of UNSET)" "127.0.0.1:8443->8443"
( cd "$ROOT" && git diff --quiet -- docker-compose.hosted.yml ) && ok "the base compose file is unchanged" || bad "docker-compose.hosted.yml was modified"

echo "=== 2. proxy.conf is readable by the non-root proxy; the TLS key stays 640 (Linux container, umask 077 as in the stage)"
if ! docker image inspect "$PG_IMAGE" >/dev/null 2>&1; then echo "SKIP section 2: image $PG_IMAGE is not available locally (no pull is attempted)"; else
CT="hrp-fix-$$"; trap 'docker rm -f "$CT" >/dev/null 2>&1' EXIT
docker run -d --rm --name "$CT" -u root "$PG_IMAGE" sleep 600 >/dev/null || { bad "container did not start"; exit 1; }
FN="$(sed -n '/^install_proxy_conf() {/,/^}/p' "$HS" | grep -v '^#')"; [ -n "$FN" ] || FN="$(grep '^install_proxy_conf()' "$HS")"
CONF="$(base64 < "$ROOT/hosted/proxy.conf" | tr -d '\n')"; WANT="$(sha256sum < "$ROOT/hosted/proxy.conf" | cut -d' ' -f1)"
docker exec -i -e FN="$FN" -e CONF="$CONF" -u root "$CT" sh -s >/dev/null 2>&1 <<'EOS'
umask 077
mkdir -p /opt/hosted /opt/old /e/tls
aws() { printf '%s' "$CONF" | base64 -d > "$4"; }     # stand-in for `aws s3 cp URI DEST ...`: a plain download created under umask 077
OPT=/opt BUCKET=b REGION=r
eval "$FN"; install_proxy_conf
aws s3 cp x /opt/old/proxy.conf              # control: what the stage did before the fix
echo SYNTHETIC-KEY > /e/tls/src.pem
install -m 640 -g 101 /e/tls/src.pem /e/tls/privkey.pem; chmod 755 /e /e/tls   # the install_cert line for the key (the container sees only the bind-mounted tls dir, mode 755)
EOS
st() { docker exec -u root "$CT" stat -c "$1" "$2" 2>/dev/null; }
eq "install_proxy_conf under umask 077 leaves proxy.conf mode 644" "$(st %a /opt/hosted/proxy.conf)" 644
eq "(control) the old plain download under umask 077 is mode 600" "$(st %a /opt/old/proxy.conf)" 600
docker exec -u 101:101 "$CT" sh -c 'cat /opt/hosted/proxy.conf >/dev/null' 2>/dev/null && ok "uid 101 (non-root nginx) can read the installed proxy.conf" || bad "uid 101 cannot read proxy.conf"
docker exec -u 101:101 "$CT" sh -c 'cat /opt/old/proxy.conf >/dev/null' 2>/dev/null && bad "(control) uid 101 could read a 600 file: the test proves nothing" || ok "(control) uid 101 CANNOT read the old mode-600 file: the failure is reproduced"
eq "the installed file is byte-identical to hosted/proxy.conf" "$(docker exec -u root "$CT" sh -c 'sha256sum < /opt/hosted/proxy.conf' | cut -d' ' -f1)" "$WANT"
eq "the TLS private key is mode 640" "$(st %a /e/tls/privkey.pem)" 640
eq "owned by root, group 101" "$(st %u:%g /e/tls/privkey.pem)" "0:101"
docker exec -u 101:101 "$CT" sh -c 'cat /e/tls/privkey.pem >/dev/null' 2>/dev/null && ok "uid 101 can read the key (group 101)" || bad "uid 101 cannot read the key"
docker exec -u 102:102 "$CT" sh -c 'cat /e/tls/privkey.pem >/dev/null' 2>/dev/null && bad "another uid can read the TLS private key" || ok "an unrelated uid (102) CANNOT read the key: it was not widened to 644"
fi

echo "=== 3. static: stage wiring and ingress"
grep -q '^  install_proxy_conf && \[ "\$(stat -c %a "\$OPT/hosted/proxy.conf")" = 644 \]' "$HS" && ok "prep installs proxy.conf through install_proxy_conf and verifies mode 644 (fail-closed)" || bad "prep does not verify proxy.conf mode"
a="$(grep -n 'before up: proxy.conf is mode 644' "$HS" | head -1 | cut -d: -f1)"; b="$(grep -n 'up -d --no-build --wait' "$HS" | head -1 | cut -d: -f1)"
[ -n "$a" ] && [ -n "$b" ] && [ "$a" -lt "$b" ] && ok "stage_up re-checks proxy.conf 644 and privkey 640 BEFORE compose up (lines $a < $b)" || bad "no pre-up permission check"
grep -q 'install -m 640 -g 101' "$HS" && ok "install_cert still installs the private key 640 group 101" || bad "key install line changed"
grep -nE 'chmod +(0?666|0?777|0?644)[^#]*privkey|privkey[^#]*chmod +(0?666|0?777|0?644)' "$HS" | grep -q . && bad "a chmod widens privkey.pem" || ok "no chmod widens privkey.pem"
L="$(grep -n 'authorize-security-group-ingress --group-id "\$SG_RUNNER"' "$OPS/10-launch.sh")"
[ "$(printf '%s\n' "$L" | grep -c .)" = 1 ] && printf '%s' "$L" | grep -q 'FromPort=443,ToPort=443,IpRanges=\[{CidrIp=\$ALLOWED_HTTPS_CIDR' && ok "the only host ingress rule is 443 from \$ALLOWED_HTTPS_CIDR (the owner's address)" || bad "host ingress is not limited to ALLOWED_HTTPS_CIDR: $L"
grep -n 'authorize-security-group-ingress' "$OPS/10-launch.sh" | grep -q '0\.0\.0\.0/0' && bad "an ingress rule names 0.0.0.0/0" || ok "no ingress rule names 0.0.0.0/0 (binding 0.0.0.0:443 on the host is bounded by the security group)"

echo; echo "host fix tests: $PASSES passed, $FAILS failed"
[ "$FAILS" -eq 0 ]
