#!/usr/bin/env bash
# Payslip files versus their database rows (a restore check; docs/hosted-demo-runbook.md, section 7). Runs on the host.
# The application stores, for every READY payslip_document row, storage_key (<uuid>/<uuid>.pdf under the documents root), checksum (SHA-256, lowercase
# hex) and size_bytes, and recomputes the checksum on every download. This compares the same three facts for ALL rows at once, with no application
# in the path. It prints counts and a verdict only: no key, checksum, name or file content.
#   ROWS_SQL   the query to run as hrpayroll_app (read-only):
ROWS_SQL="select storage_key, checksum, size_bytes from payslip_document where status = 'READY' order by storage_key"
#   verify_payslips <rows-file> <root>   rows-file: one row per line, 'storage_key checksum size_bytes' (psql -At -F' ')
#   sets PAYSLIP_READY, PAYSLIP_OK, PAYSLIP_MISSING, PAYSLIP_SIZE_BAD, PAYSLIP_SUM_BAD, PAYSLIP_ORPHANS, PAYSLIP_ROW_BAD; returns 0 only if every row's file exists,
#   has the stored size and the stored SHA-256, and no row is malformed. Orphan files (on disk, in no READY row) are counted and are NOT a failure:
#   the janitor removes aged unreferenced files, and a file can legitimately be newer than the database (a restore of an older database).
verify_payslips() {
  local rows="$1" root="$2" key sum size f got
  PAYSLIP_READY=0; PAYSLIP_OK=0; PAYSLIP_MISSING=0; PAYSLIP_SIZE_BAD=0; PAYSLIP_SUM_BAD=0; PAYSLIP_ORPHANS=0; PAYSLIP_ROW_BAD=0
  local known; known="$(mktemp)"
  while IFS=' ' read -r key sum size _; do
    [ -n "$key" ] || continue
    PAYSLIP_READY=$((PAYSLIP_READY+1))
    # a row that does not match the schema's own constraints is reported, never used to build a path
    if ! [[ "$key" =~ ^[0-9a-f-]{36}/[0-9a-f-]{36}\.pdf$ ]] || ! [[ "$sum" =~ ^[0-9a-f]{64}$ ]] || ! [[ "$size" =~ ^[0-9]+$ ]]; then PAYSLIP_ROW_BAD=$((PAYSLIP_ROW_BAD+1)); continue; fi
    echo "$key" >> "$known"
    f="$root/$key"
    if [ ! -f "$f" ]; then PAYSLIP_MISSING=$((PAYSLIP_MISSING+1)); continue; fi
    if [ "$(wc -c < "$f" | tr -d '[:space:]')" != "$size" ]; then PAYSLIP_SIZE_BAD=$((PAYSLIP_SIZE_BAD+1)); continue; fi
    got="$(sha256sum "$f" | cut -d' ' -f1)"
    if [ "$got" = "$sum" ]; then PAYSLIP_OK=$((PAYSLIP_OK+1)); else PAYSLIP_SUM_BAD=$((PAYSLIP_SUM_BAD+1)); fi
  done < "$rows"
  while IFS= read -r f; do
    key="${f#"$root"/}"; grep -qxF "$key" "$known" || PAYSLIP_ORPHANS=$((PAYSLIP_ORPHANS+1))
  done < <(find "$root" -type f -name '*.pdf' 2>/dev/null | sort)
  rm -f "$known"
  echo "payslips: ready_rows=$PAYSLIP_READY ok=$PAYSLIP_OK missing=$PAYSLIP_MISSING size_mismatch=$PAYSLIP_SIZE_BAD checksum_mismatch=$PAYSLIP_SUM_BAD malformed_rows=$PAYSLIP_ROW_BAD orphan_files=$PAYSLIP_ORPHANS"
  [ "$PAYSLIP_READY" -eq "$PAYSLIP_OK" ] && [ "$PAYSLIP_ROW_BAD" -eq 0 ]
}
