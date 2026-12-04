#!/usr/bin/env bash
# LOCAL ONLY: builds the three images of the hosted stack for linux/amd64 and saves them for the host. No AWS call; the only network use is the
# image build's own dependency downloads. The proxy image is pulled by digest on the host (it is pinned in docker-compose.hosted.yml).
. "$(dirname "$0")/lib.sh"
need docker; need gzip
mkdir -p "$IMG_DIR"; chmod 700 "$RUNS_DIR" "$IMG_DIR"
cd "$ROOT_DIR"
say "build migrate, backend (runtime) and frontend for linux/amd64"
docker build --platform linux/amd64 --target migrate -f backend/Dockerfile -t hrpayroll-hosted-migrate:local .
docker build --platform linux/amd64 --target runtime -f backend/Dockerfile -t hrpayroll-hosted-backend:local .
docker build --platform linux/amd64 -f frontend/Dockerfile -t hrpayroll-hosted-frontend:local .
for i in "${IMAGES[@]}"; do
  p="$(docker image inspect --format '{{.Os}}/{{.Architecture}}' "hrpayroll-hosted-$i:local")"; [ "$p" = linux/amd64 ] || die "hrpayroll-hosted-$i:local is $p, not linux/amd64"
  docker save "hrpayroll-hosted-$i:local" | gzip -1 > "$IMG_DIR/$i.tar.gz"
done
ls -l "$IMG_DIR" | awk '{print $5, $NF}'
say "done (nothing uploaded)"
