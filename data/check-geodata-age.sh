#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Monthly check of data/geodata.lock (ADR-050), run by
# .github/workflows/geodata-check.yml and by `make geodata-check`. It is not
# part of `make ci`; its offline self-test is (data/test-fetch.sh).
#
# Exits 1 when:
#   - the DB-IP month of the lock is not the current month (UTC): the previous
#     month means that a new one is out and the lock stops working at the end
#     of this month; an older one means that the lock has expired, since DB-IP
#     keeps only the current and the previous month online (ADR-029);
#   - a URL of the lock does not answer a HEAD request (404 or another error);
#   - the lock is malformed, or its DB-IP entries disagree on the month.
# Downloads nothing (one HEAD request per entry), needs no token, writes
# nothing. The fix is always `make geodata-update MONTH=YYYY-MM`, with the
# human check of the SHA1 that ADR-029 requires.
#
# Requires curl.
#
# Test hooks (data/test-fetch.sh), not meant for normal use:
#   GEODATA_LOCK                   alternative lock
#   GEODATA_TODAY=YYYY-MM-DD       date used instead of today (UTC)
#   GEODATA_INSECURE_LOCALHOST=1   also accept http://127.0.0.1:<port>/ URLs
set -eu

here=$(cd "$(dirname "$0")" && pwd)
lock=${GEODATA_LOCK:-$here/geodata.lock}

name_re='^[A-Za-z0-9][A-Za-z0-9._-]*$'
sha_re='^[0-9a-f]{64}$'
url_re='^https://[A-Za-z0-9.-]+(:[0-9]+)?/[A-Za-z0-9._~/%+-]*$'
local_url_re='^http://127\.0\.0\.1:[0-9]+/[A-Za-z0-9._~/%+-]*$'
dbip_re='^dbip-(country|asn|city)-lite-[0-9]{4}-[0-9]{2}\.mmdb\.gz$'
date_re='^[0-9]{4}-(0[1-9]|1[0-2])-(0[1-9]|[12][0-9]|3[01])$'

log() { printf 'geodata-check: %s\n' "$*"; }
# On GitHub Actions the failures also become annotations of the run.
err() {
  printf 'geodata-check: error: %s\n' "$*" >&2
  if [ "${GITHUB_ACTIONS:-}" = true ]; then printf '::error::%s\n' "$*"; fi
}
die() { err "$@"; exit 2; }

matches() { printf '%s\n' "$1" | grep -Eq -- "$2"; }

command -v curl >/dev/null 2>&1 || die "'curl' is required"
[ -f "$lock" ] || die "lock file not found: $lock"

today=${GEODATA_TODAY:-$(date -u +%Y-%m-%d)}
matches "$today" "$date_re" || die "GEODATA_TODAY must be YYYY-MM-DD, got '$today'"
current=${today%-*}

# month_index YYYY-MM: months since year 0 (the leading zero of MM is dropped,
# so that 08 and 09 are not read as octal).
month_index() {
  y=${1%-*}
  m=${1#*-}
  echo $((y * 12 + ${m#0} - 1))
}
# month_name INDEX: back to YYYY-MM.
month_name() { printf '%04d-%02d\n' $(($1 / 12)) $(($1 % 12 + 1)); }

# --- Lock ------------------------------------------------------------------------
urls=
months=
n=0
bad=0
while IFS= read -r line || [ -n "$line" ]; do
  n=$((n + 1))
  trimmed=$(printf '%s' "$line" | sed 's/^[[:space:]]*//')
  case $trimmed in '' | '#'*) continue ;; esac
  set -f
  # shellcheck disable=SC2086 # split the entry into its fields on purpose
  set -- $trimmed
  set +f
  if [ "$#" -ne 4 ]; then
    err "$lock:$n: expected 4 fields (name url sha256 dest), got $#"
    bad=1
    continue
  fi
  if ! matches "$1" "$name_re"; then err "$lock:$n: invalid name '$1'"; bad=1; fi
  if ! matches "$2" "$url_re"; then
    if ! { [ "${GEODATA_INSECURE_LOCALHOST:-}" = 1 ] && matches "$2" "$local_url_re"; }; then
      err "$lock:$n: invalid or non-https url '$2'"
      bad=1
    fi
  fi
  if ! matches "$3" "$sha_re"; then err "$lock:$n: invalid sha256 '$3'"; bad=1; fi
  if matches "$1" "$dbip_re"; then
    months="$months $(printf '%s\n' "$1" | sed -E 's/^dbip-[a-z]+-lite-([0-9]{4}-[0-9]{2})\.mmdb\.gz$/\1/')"
  fi
  urls="$urls $2"
done <"$lock"
[ "$bad" -eq 0 ] || { err "invalid lock file $lock"; exit 1; }
[ -n "$urls" ] || { err "no entries in $lock"; exit 1; }
[ -n "$months" ] || { err "no DB-IP entries in $lock"; exit 1; }
# shellcheck disable=SC2086 # one month per word
distinct=$(printf '%s\n' $months | sort -u)
if [ "$(printf '%s\n' "$distinct" | wc -l)" -ne 1 ]; then
  err "the DB-IP entries of $lock have different months: $(printf '%s' "$distinct" | tr '\n' ' ')"
  exit 1
fi
locked=$distinct
case $locked in [0-9][0-9][0-9][0-9]-0[1-9] | [0-9][0-9][0-9][0-9]-1[0-2]) ;;
  *)
    err "invalid DB-IP month '$locked' in $lock"
    exit 1
    ;;
esac

status=0

# --- Month -----------------------------------------------------------------------
cur_i=$(month_index "$current")
age=$((cur_i - $(month_index "$locked")))
previous=$(month_name $((cur_i - 1)))
if [ "$age" -eq 0 ]; then
  log "OK: the DB-IP month of the lock is the current month ($current)"
elif [ "$age" -eq 1 ]; then
  err "a new DB-IP month is out: the lock is still on $locked, which stops working" \
    "at the end of $current. Run 'make geodata-update MONTH=$current' and compare the SHA1."
  status=1
elif [ "$age" -gt 1 ]; then
  err "the lock has expired: DB-IP serves only $previous and $current, the lock is on $locked." \
    "Run 'make geodata-update MONTH=$current' (builds of this lock now depend on the mirror)."
  status=1
else
  err "the DB-IP month of the lock ($locked) is after the current month ($current): check the lock and the clock"
  status=1
fi

# --- URLs ------------------------------------------------------------------------
if [ "${GEODATA_INSECURE_LOCALHOST:-}" = 1 ]; then proto='=http,https'; else proto='=https'; fi
for url in $urls; do
  rc=0
  # -q: ignore ~/.curlrc. HEAD only: nothing is downloaded.
  code=$(curl -q -fsSI --location --proto "$proto" --proto-redir "$proto" \
    --retry 2 --connect-timeout 20 --max-time 60 \
    --output /dev/null --write-out '%{http_code}' "$url" 2>/dev/null) || rc=$?
  if [ "$rc" -eq 0 ]; then
    log "OK: $url (HTTP $code)"
  elif [ "$code" = 404 ]; then
    err "$url: HTTP 404, the file is gone. For DB-IP: run 'make geodata-update MONTH=$current'."
    status=1
  else
    err "$url: HEAD request failed (HTTP status $code, curl exit $rc)"
    status=1
  fi
done

if [ "$status" -eq 0 ]; then log "OK"; else log "FAILED"; fi
exit "$status"
