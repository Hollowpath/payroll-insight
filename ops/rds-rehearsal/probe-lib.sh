#!/bin/bash
# Setting probes, sourced by runner-checks.sh (on the runner) and by the offline tests in ops/rds-rehearsal/tests/. No AWS, no network.
# A probe runs one SQL query through a caller-supplied function and reports WHAT HAPPENED instead of a bare pass/fail:
#   PROBE_KIND   value | empty | query-failed | unset        (probe_setting)
#                enabled | disabled | empty | query-failed | unset | unexpected     (probe_bool)
#   PROBE_VALUE  the exact setting value, sanitized (only a setting's own, non-secret value; never an error text)
#   PROBE_DETAIL for failures: ONE sanitized line of the SQL error (control characters removed, 140 characters at most, and withheld
#                altogether if it contains any secret listed in PROBE_SECRET_FILES)
# The runner function is called as:  FN -Atq -c "<sql>"   (stdout = the value, stderr = any error text, exit status = success)

PROBE_SECRET_FILES=()   # files that hold secrets (one per file); any line containing one of them is withheld

_probe_has_secret() { # text -> 0 if the text contains a secret
  local sf
  for sf in "${PROBE_SECRET_FILES[@]}"; do
    [ -n "$sf" ] && [ -s "$sf" ] && printf '%s' "$1" | grep -qF -f "$sf" && return 0
  done
  return 1
}

probe_sanitize_file() { # file -> one safe line on stdout
  local line
  line="$(tr -d '\r' < "$1" | tr -d '\000-\010\013\014\016-\037' | sed -n '/[^[:space:]]/{s/^[[:space:]]*//;s/[[:space:]]*$//;p;q}')"
  [ -n "$line" ] || { echo "(no message)"; return 0; }
  if _probe_has_secret "$line"; then echo "(message withheld: it contains a secret)"; return 0; fi
  printf '%s' "$line" | cut -c1-140
}

probe_setting() { # GUC FN
  local guc="$1" fn="$2" out err rc first extra
  out="$(mktemp)"; err="$(mktemp)"
  "$fn" -Atq -c "select coalesce(current_setting('$guc', true), '<unset>')" >"$out" 2>"$err"; rc=$?
  PROBE_VALUE=""; PROBE_DETAIL=""
  if [ "$rc" -ne 0 ]; then
    PROBE_KIND=query-failed; PROBE_DETAIL="exit $rc: $(probe_sanitize_file "$err")"
  else
    first="$(tr -d '\r' < "$out" | sed -n '/[^[:space:]]/{s/^[[:space:]]*//;s/[[:space:]]*$//;p;q}')"
    extra="$(tr -d '\r' < "$out" | sed -n '/[^[:space:]]/p' | wc -l | tr -d '[:space:]')"
    if [ -z "$first" ]; then
      PROBE_KIND=empty; PROBE_DETAIL="the query succeeded but printed nothing (stderr: $(probe_sanitize_file "$err"))"
    elif [ "$first" = "<unset>" ]; then
      PROBE_KIND=unset; PROBE_DETAIL="the server does not expose '$guc' to SQL (current_setting returned NULL)"
    elif _probe_has_secret "$first"; then
      PROBE_KIND=query-failed; PROBE_DETAIL="the output contained a secret and was withheld"
    else
      PROBE_KIND=value; PROBE_VALUE="$(printf '%s' "$first" | tr -c 'A-Za-z0-9._<>:/@=,+-' '?' | cut -c1-60)"
      [ "$extra" -le 1 ] || PROBE_DETAIL="the query printed $extra non-empty lines; the first is used"
    fi
  fi
  rm -f "$out" "$err"
}

probe_bool() { # GUC FN -> PROBE_KIND is enabled | disabled | empty | query-failed | unset | unexpected
  probe_setting "$1" "$2"
  [ "$PROBE_KIND" = value ] || return 0
  case "$(printf '%s' "$PROBE_VALUE" | tr 'A-Z' 'a-z')" in
    on|1|true|yes|t)  PROBE_KIND=enabled ;;
    off|0|false|no|f) PROBE_KIND=disabled ;;
    *)                PROBE_KIND=unexpected; PROBE_DETAIL="the value is not a boolean spelling" ;;
  esac
}

# ---- pg_stat_statements protection (utility statements such as CREATE ROLE ... PASSWORD keep their literal text there) -----------------
# Found live (second rehearsal): one migration-password match in pg_stat_statements, none in the RDS log or container output. The source is the
# top-level CREATE ROLE ... PASSWORD sent by step 0; with pg_stat_statements.track_utility=on PostgreSQL 16 stores utility text verbatim.

# SQL to put at the START of the session that will send a password. It tries to turn track_utility off for the session (a parameter-group value of
# off also satisfies it), then verifies the value in this very session and REFUSES (psql exits 3 under ON_ERROR_STOP) before any password SQL.
pgss_guard_sql() {
  cat <<'SQL'
\set ON_ERROR_STOP on
DO $guard$ BEGIN
  BEGIN PERFORM set_config('pg_stat_statements.track_utility', 'off', false);
  EXCEPTION WHEN insufficient_privilege THEN NULL;   -- not allowed to set it: only a server-side value of off can satisfy the check below
  END;
END $guard$;
SELECT coalesce(current_setting('pg_stat_statements.track_utility', true), '') = 'off' AS guard_ok \gset
\if :guard_ok
\else
  \echo REFUSED: pg_stat_statements.track_utility is not off in this session and could not be set; no password-bearing SQL was sent
  DO $refuse$ BEGIN RAISE EXCEPTION 'track_utility protection cannot be verified'; END $refuse$;
\endif
SQL
}

# Audit of pg_stat_statements after the run. FN is called as: FN -Atq -F, -f -   (the SQL on stdin; secrets are read inside the SQL from /sec/*).
# Never prints statement text: only counts and a fixed statement-type label. A zero count is accepted only if ALL of these hold:
# track_utility is off, the statistics were NOT reset after SINCE_EPOCH (a reset can never establish a pass), no entry was evicted, entries exist.
# PGSS_VERDICT: leak | not-off | reset | evicted | no-data | no-secrets | query-failed | ok ; PGSS_DETAIL: counts and types only.
pgss_audit() { # FN SINCE_EPOCH
  local fn="$1" since="${2:-}" out err rc track resetep dealloc entries usable unusable matches
  out="$(mktemp)"; err="$(mktemp)"
  "$fn" -Atq -F, -f - >"$out" 2>"$err" <<'SQL'; rc=$?
\set a `cat /sec/app_pw`
\set m `cat /sec/maint_pw`
\set g `cat /sec/mig_pw`
\set p `cat /sec/master_pw`
\set k `cat /sec/canary`
select 'track_utility', coalesce(current_setting('pg_stat_statements.track_utility', true), '<unset>');
select 'reset_epoch', coalesce(extract(epoch from stats_reset)::bigint::text, 'none') from pg_stat_statements_info;
select 'dealloc', dealloc from pg_stat_statements_info;
select 'entries', count(*) from pg_stat_statements;
with s(name, val) as (values ('app', :'a'), ('maint', :'m'), ('migrator', :'g'), ('master', :'p'), ('canary', :'k'))
select 'usable', count(*) from s where length(val) >= 16;
with s(name, val) as (values ('app', :'a'), ('maint', :'m'), ('migrator', :'g'), ('master', :'p'), ('canary', :'k'))
select 'unusable', name from s where length(val) < 16;
with s(name, val) as (values ('app', :'a'), ('maint', :'m'), ('migrator', :'g'), ('master', :'p'), ('canary', :'k'))
select 'match', s.name,
  case when q.query ~* '^\s*create\s+(role|user)\M' then 'CREATE ROLE/USER'
       when q.query ~* '^\s*alter\s+(role|user)\M'  then 'ALTER ROLE/USER'
       when q.query ~* '^\s*do\M'                   then 'DO'
       when q.query ~* '^\s*select\M'               then 'SELECT'
       when q.query ~* '^\s*set\M'                  then 'SET'
       else 'OTHER' end, count(*)
from pg_stat_statements q join s on length(s.val) >= 16 and position(s.val in q.query) > 0 group by 2, 3 order by 2, 3;
SQL
  PGSS_DETAIL=""
  if [ "$rc" -ne 0 ]; then
    PGSS_VERDICT=query-failed; PGSS_DETAIL="exit $rc: $(probe_sanitize_file "$err")"; rm -f "$out" "$err"; return 0
  fi
  track="$(awk -F, '$1=="track_utility"{print $2; exit}' "$out" | tr -d '\r')"
  resetep="$(awk -F, '$1=="reset_epoch"{print $2; exit}' "$out" | tr -d '\r')"
  dealloc="$(awk -F, '$1=="dealloc"{print $2; exit}' "$out" | tr -d '\r')"
  entries="$(awk -F, '$1=="entries"{print $2; exit}' "$out" | tr -d '\r')"
  usable="$(awk -F, '$1=="usable"{print $2; exit}' "$out" | tr -d '\r')"
  unusable="$(awk -F, '$1=="unusable" && $2 ~ /^(app|maint|migrator|master|canary)$/ {printf "%s%s", (n++?",":""), $2}' "$out")"   # fixed labels only, never values
  matches="$(awk -F, '$1=="match" && $2 ~ /^[a-z]+$/ && $3 ~ /^[A-Z \/]+$/ && $4 ~ /^[0-9]+$/ {printf "%s%s: %s x%s", (n++?"; ":""), $2, $3, $4}' "$out")"
  rm -f "$out" "$err"
  local ctx="track_utility=${track:-?}, entries=${entries:-?}, evictions=${dealloc:-?}, stats_reset=${resetep:-?}"
  if [ "${usable:-0}" != 5 ]; then PGSS_VERDICT=no-secrets; PGSS_DETAIL="only ${usable:-0} of 5 secrets were readable (a missing secret would match every statement); unreadable: ${unusable:-unknown}; $ctx"
  elif [ -n "$matches" ]; then PGSS_VERDICT=leak; PGSS_DETAIL="matches (secret: statement type xcount): $matches; $ctx"
  elif [ "$track" != off ]; then PGSS_VERDICT=not-off; PGSS_DETAIL="zero matches prove nothing while utility statements are tracked; $ctx"
  elif ! [[ "$since" =~ ^[0-9]+$ ]]; then PGSS_VERDICT=reset; PGSS_DETAIL="no start time to compare the statistics reset against; $ctx"
  elif [[ "$resetep" =~ ^[0-9]+$ ]] && [ "$resetep" -gt "$since" ]; then PGSS_VERDICT=reset; PGSS_DETAIL="the statistics were reset after the password-bearing SQL started; zero matches prove nothing; $ctx"
  elif [ "${dealloc:-1}" != 0 ]; then PGSS_VERDICT=evicted; PGSS_DETAIL="entries were evicted; a match could have been dropped; $ctx"
  elif [ "${entries:-0}" -lt 1 ] 2>/dev/null; then PGSS_VERDICT=no-data; PGSS_DETAIL="pg_stat_statements holds no entries; $ctx"
  else PGSS_VERDICT=ok; PGSS_DETAIL="$ctx"; fi
}
