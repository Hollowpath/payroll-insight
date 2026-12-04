#!/usr/bin/env bash
# LOCAL ONLY: builds the two images for linux/amd64 and saves them for the runner. No AWS call, no network call other than the
# image build's own dependency downloads (the same build as docs/hosted-containers.md).
. "$(dirname "$0")/lib.sh"
need docker; need gzip
mkdir -p "$IMG_DIR"; chmod 700 "$RUNS_DIR" "$IMG_DIR"
cd "$ROOT_DIR"
say "build migrate (psql, Flyway, provisioning scripts) and runtime (operator, cleanup, web) for linux/amd64"
docker build --platform linux/amd64 --target migrate -f backend/Dockerfile -t hrpayroll-hosted-migrate:local .
docker build --platform linux/amd64 --target runtime -f backend/Dockerfile -t hrpayroll-hosted-backend:local .
for i in hrpayroll-hosted-migrate:local hrpayroll-hosted-backend:local; do
  p="$(docker image inspect --format '{{.Os}}/{{.Architecture}}' "$i")"; [ "$p" = linux/amd64 ] || die "$i is $p, not linux/amd64"
done
say "save"
docker save hrpayroll-hosted-migrate:local | gzip -1 > "$IMG_DIR/migrate.tar.gz"
docker save hrpayroll-hosted-backend:local | gzip -1 > "$IMG_DIR/backend.tar.gz"
ls -l "$IMG_DIR" | awk '{print $5, $NF}'
say "done (nothing uploaded)"
