#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Downloads the datasets pinned in data/geodata.lock, verifies their SHA-256
# and installs them into android/app/src/main/assets/geo/ (ADR-018). Runs on
# the development machine (`make geodata`) and in CI (`make ci` and the
# geodata-mirror job of .github/workflows/ci.yml, ADR-048).
#
#   fetch-geodata.sh                 download what is missing, verify, install
#   fetch-geodata.sh update YYYY-MM  move the DB-IP entries of the lock to
#                                    another month (asks before rewriting it)
#
# Sources, in order, for every entry of the lock (ADR-048):
#   1. the cache, data/cache/sha256/<sha256>/<name>: used only if its SHA-256
#      matches the lock, otherwise downloaded again;
#   2. the mirror, $GEODATA_MIRROR/geodata-<YYYY-MM>/<name>, where YYYY-MM is
#      the DB-IP month of the lock: the release assets published by CI. A 404
#      (no release for the month yet) moves on silently; a copy whose SHA-256
#      differs from the lock is discarded with a warning;
#   3. the URL of the lock (DB-IP, Natural Earth).
# The SHA-256 of the lock is verified whatever the source. Installation is all
# or nothing: if any file fails its checksum (or cannot be downloaded or
# decompressed) the script exits non-zero and leaves the assets untouched. The
# assets/geo directory is generated and is replaced as a whole. `update` always
# downloads from DB-IP (a new month is not mirrored yet).
#
# Requires curl, sha256sum, sha1sum and gzip.
#
#   GEODATA_MIRROR   base URL of the mirror (https only; default: the releases
#                    of the repository on GitHub); empty = no mirror
#
# Test hooks (data/test-fetch.sh), not meant for normal use:
#   GEODATA_LOCK, GEODATA_CACHE, GEODATA_ROOT   alternative lock, cache, repository root
#   GEODATA_DBIP_PAGE                           base URL of the DB-IP download pages
#   GEODATA_INSECURE_LOCALHOST=1                also accept http://127.0.0.1:<port>/ URLs
#   GEODATA_CONFIRM=y|n                         answer to the `update` question
set -eu

here=$(cd "$(dirname "$0")" && pwd)
root=${GEODATA_ROOT:-$(dirname "$here")}
lock=${GEODATA_LOCK:-$here/geodata.lock}
cache=${GEODATA_CACHE:-$here/cache}
dbip_page=${GEODATA_DBIP_PAGE:-https://db-ip.com/db/download}
# Unset: the default mirror; set to the empty string: no mirror.
mirror=${GEODATA_MIRROR-https://github.com/ThirdChildren/hopwatch/releases/download}
mirror=${mirror%/}
asset_rel=android/app/src/main/assets/geo
assets=$root/$asset_rel

name_re='^[A-Za-z0-9][A-Za-z0-9._-]*$'
sha_re='^[0-9a-f]{64}$'
dest_re="^${asset_rel}/[A-Za-z0-9][A-Za-z0-9._-]*\$"
url_re='^https://[A-Za-z0-9.-]+(:[0-9]+)?/[A-Za-z0-9._~/%+-]*$'
local_url_re='^http://127\.0\.0\.1:[0-9]+/[A-Za-z0-9._~/%+-]*$'
dbip_re='^dbip-(country|asn|city)-lite-[0-9]{4}-[0-9]{2}\.mmdb\.gz$'
month_re='^[0-9]{4}-(0[1-9]|1[0-2])$'

log() { printf 'geodata: %s\n' "$*"; }
warn() { printf 'geodata: warning: %s\n' "$*" >&2; }
err() { printf 'geodata: error: %s\n' "$*" >&2; }
die() { err "$@"; exit 1; }

# matches VALUE ERE: VALUE (a single line) matches the extended regex.
matches() { printf '%s\n' "$1" | grep -Eq -- "$2"; }

for tool in curl sha256sum sha1sum gzip; do
  command -v "$tool" >/dev/null 2>&1 || die "'$tool' is required"
done
[ -f "$lock" ] || die "lock file not found: $lock"
if [ -n "$mirror" ] && ! matches "$mirror/geodata-2000-01/x" "$url_re"; then
  if ! { [ "${GEODATA_INSECURE_LOCALHOST:-}" = 1 ] && matches "$mirror/geodata-2000-01/x" "$local_url_re"; }; then
    die "invalid or non-https GEODATA_MIRROR '$mirror' (empty = no mirror)"
  fi
fi

mkdir -p "$cache"
work=$(mktemp -d "$cache/tmp.XXXXXX")
cleanup() { rm -rf "$work"; }
trap cleanup EXIT
trap 'exit 130' INT TERM HUP

# sha256_ok SHA FILE: FILE exists and its SHA-256 is SHA.
sha256_ok() {
  [ -f "$2" ] && printf '%s  %s\n' "$1" "$2" | sha256sum -c --status --strict -
}

sha256_of() { sha256sum "$1" | cut -d ' ' -f 1; }

# fetch URL OUT [quiet404]: download URL into OUT. On failure prints the
# reason (not for a 404 with quiet404), sets fetch_status (the HTTP status, or
# 000 without a response) and returns 1.
fetch() {
  if [ "${GEODATA_INSECURE_LOCALHOST:-}" = 1 ]; then proto='=http,https'; else proto='=https'; fi
  rc=0
  # -q: ignore ~/.curlrc, so that the download does not depend on local settings.
  fetch_status=$(curl -q --silent --show-error --fail --location \
    --proto "$proto" --proto-redir "$proto" \
    --retry 2 --connect-timeout 20 --max-time 900 --max-filesize 268435456 \
    --output "$2" --write-out '%{http_code}' "$1" 2>"$work/fetch.err") || rc=$?
  [ "$rc" -eq 0 ] && return 0
  if [ "$fetch_status" != 404 ] || [ "${3:-}" != quiet404 ]; then
    cat "$work/fetch.err" >&2
  fi
  rm -f "$2"
  return 1
}

# parse_lock OUT: validate the lock and write its entries to OUT, one
# "name url sha256 dest" line each.
parse_lock() {
  parsed=$1
  : >"$parsed"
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
    if ! matches "$4" "$dest_re"; then err "$lock:$n: dest must be a file in $asset_rel/, got '$4'"; bad=1; fi
    printf '%s %s %s %s\n' "$1" "$2" "$3" "$4" >>"$parsed"
  done <"$lock"
  [ "$bad" -eq 0 ] || die "invalid lock file $lock"
  [ -s "$parsed" ] || die "no entries in $lock"
  dups=$(cut -d ' ' -f 4 "$parsed" | sort | uniq -d)
  [ -z "$dups" ] || die "duplicate dest in $lock: $dups"
  return 0
}

# cmd_fetch: download (if needed), verify, then install all entries.
cmd_fetch() {
  entries=$work/entries
  parse_lock "$entries"

  # The mirror keeps the files of a lock under the DB-IP month of that lock.
  mirror_tag=
  if [ -n "$mirror" ]; then
    months=$(cut -d ' ' -f 1 "$entries" | grep -E "$dbip_re" |
      sed -E 's/^dbip-[a-z]+-lite-([0-9]{4}-[0-9]{2})\.mmdb\.gz$/\1/' | sort -u) || true
    if [ -z "$months" ]; then
      log "no DB-IP entry in the lock: the mirror is not used"
    elif [ "$(printf '%s\n' "$months" | wc -l)" -ne 1 ]; then
      warn "the DB-IP entries of the lock have different months ($(printf '%s' "$months" | tr '\n' ' ')): the mirror is not used"
    else
      mirror_tag=geodata-$months
    fi
  fi

  failed=0
  while read -r name url sha dest <&3; do
    cached=$cache/sha256/$sha/$name
    if sha256_ok "$sha" "$cached"; then
      log "cached     $name"
      continue
    fi
    if [ -e "$cached" ]; then
      log "mismatch   $name: the cached copy does not match the lock, downloading it again"
      rm -f "$cached"
    fi
    part=$work/$sha.part
    if [ -n "$mirror_tag" ]; then
      mirror_url=$mirror/$mirror_tag/$name
      log "download   $name (mirror $mirror_tag)"
      if fetch "$mirror_url" "$part" quiet404; then
        if sha256_ok "$sha" "$part"; then
          mkdir -p "$(dirname "$cached")"
          mv "$part" "$cached"
          continue
        fi
        warn "$mirror_url does not match the lock (SHA-256 $(sha256_of "$part")): discarded, trying $url"
        rm -f "$part"
      elif [ "$fetch_status" != 404 ]; then
        warn "$mirror_url: download failed (HTTP status $fetch_status), trying $url"
      fi
    fi
    log "download   $name"
    if ! fetch "$url" "$part"; then
      if [ "$fetch_status" = 404 ]; then
        if matches "$name" "$dbip_re"; then
          err "$url: HTTP 404. DB-IP keeps only the current and the previous month online:" \
            "run 'make geodata-update MONTH=YYYY-MM' to move the lock to a published month"
        else
          err "$url: HTTP 404. The pinned file is gone: update $lock"
        fi
      else
        err "$url: download failed (HTTP status $fetch_status)"
      fi
      failed=1
      continue
    fi
    if ! sha256_ok "$sha" "$part"; then
      err "SHA-256 mismatch for $name: lock $sha, downloaded $(sha256_of "$part")"
      rm -f "$part"
      failed=1
      continue
    fi
    mkdir -p "$(dirname "$cached")"
    mv "$part" "$cached"
  done 3<"$entries"
  [ "$failed" -eq 0 ] || die "nothing installed: fix the errors above (the assets in $asset_rel/ are unchanged)"

  # Build the complete directory first, then swap it in.
  stage=$work/geo
  mkdir -p "$stage"
  while read -r name url sha dest <&3; do
    cached=$cache/sha256/$sha/$name
    # Checked again right before use: the cache may have changed meanwhile.
    sha256_ok "$sha" "$cached" || die "SHA-256 mismatch for cached $name; nothing installed"
    out=$stage/$(basename "$dest")
    case $name in
      *.gz) gzip -dc "$cached" >"$out" || die "cannot decompress $name; nothing installed" ;;
      *) cp "$cached" "$out" ;;
    esac
  done 3<"$entries"
  chmod 755 "$stage"

  mkdir -p "$(dirname "$assets")"
  if [ -e "$assets" ]; then
    mv "$assets" "$work/geo.old"
  fi
  mv "$stage" "$assets"
  while read -r name url sha dest <&3; do
    log "installed  $dest ($(wc -c <"$root/$dest" | tr -d ' ') bytes)"
  done 3<"$entries"
}

# cmd_update MONTH: rewrite the DB-IP entries of the lock for MONTH.
cmd_update() {
  month=$1
  matches "$month" "$month_re" || die "MONTH must be YYYY-MM, got '$month'"
  entries=$work/entries
  parse_lock "$entries"
  grep -Eq '^dbip-' "$entries" || die "no DB-IP entries in $lock"

  newlock=$work/geodata.lock
  : >"$newlock"
  : >"$work/moves"
  failed=0
  while IFS= read -r line <&3 || [ -n "$line" ]; do
    trimmed=$(printf '%s' "$line" | sed 's/^[[:space:]]*//')
    case $trimmed in '' | '#'*)
      printf '%s\n' "$line" >>"$newlock"
      continue
      ;;
    esac
    set -f
    # shellcheck disable=SC2086 # split the entry into its fields on purpose
    set -- $trimmed
    set +f
    name=$1 url=$2 dest=$4
    if ! matches "$name" "$dbip_re"; then
      printf '%s\n' "$line" >>"$newlock"
      continue
    fi
    case $url in */"$name") ;; *) die "$name: url must end with /$name to be updated" ;; esac
    old_month=$(printf '%s\n' "$name" | sed -E 's/^dbip-[a-z]+-lite-([0-9]{4}-[0-9]{2})\.mmdb\.gz$/\1/')
    kind=$(printf '%s\n' "$name" | sed -E 's/^dbip-([a-z]+)-lite-.*$/\1/')
    new_name=dbip-$kind-lite-$month.mmdb.gz
    new_url=${url%"$name"}$new_name
    log "download   $new_name (was $old_month)"
    part=$work/$new_name
    if ! fetch "$new_url" "$part"; then
      if [ "$fetch_status" = 404 ]; then
        err "$new_url: HTTP 404, DB-IP has not published $month (or no longer has it)"
      else
        err "$new_url: download failed (HTTP status $fetch_status)"
      fi
      failed=1
      continue
    fi
    gzip -t "$part" 2>/dev/null || die "$new_name is not a valid gzip file"
    sha256=$(sha256_of "$part")
    sha1_mmdb=$(gzip -dc "$part" | sha1sum | cut -d ' ' -f 1)
    sha1_gz=$(sha1sum "$part" | cut -d ' ' -f 1)
    page=$dbip_page/ip-to-$kind-lite
    if [ ! -f "$work/page-$kind" ] && ! fetch "$page" "$work/page-$kind"; then
      : >"$work/page-$kind"
      page_note="could not fetch $page (HTTP status $fetch_status): compare by hand"
    elif grep -F -q -- "$sha1_mmdb" "$work/page-$kind"; then
      page_note="found on $page"
    else
      page_note="NOT found on $page: compare by hand before confirming"
    fi
    cat <<EOF

  $new_name
    url                  $new_url
    SHA1 of the .mmdb    $sha1_mmdb   <- compare with SHA1SUM (MMDB) on $page
                         ($page_note)
    SHA1 of the .gz      $sha1_gz
    SHA-256 of the .gz   $sha256   <- written to the lock
    size of the .gz      $(wc -c <"$part" | tr -d ' ') bytes

EOF
    printf '%s %s %s %s\n' "$new_name" "$new_url" "$sha256" "$dest" >>"$newlock"
    printf '%s %s\n' "$sha256" "$new_name" >>"$work/moves"
  done 3<"$lock"
  [ "$failed" -eq 0 ] || die "lock not changed"

  if [ -n "${GEODATA_CONFIRM:-}" ]; then
    answer=$GEODATA_CONFIRM
  elif [ -t 0 ]; then
    printf 'Rewrite %s with these entries? [y/N] ' "$lock"
    read -r answer || answer=
  else
    log "stdin is not a terminal: not asking"
    answer=
  fi
  case $answer in
    y | Y | yes | YES) ;;
    *) log "lock not changed"; return 0 ;;
  esac

  # Keep the verified downloads, so that `make geodata` does not fetch them again.
  while read -r sha name <&3; do
    mkdir -p "$cache/sha256/$sha"
    mv "$work/$name" "$cache/sha256/$sha/$name"
  done 3<"$work/moves"
  mv "$newlock" "$lock"
  log "rewrote $lock; run 'make geodata' to install the new files"
}

case ${1:-} in
  '') cmd_fetch ;;
  update)
    [ "$#" -eq 2 ] || die "usage: $0 update YYYY-MM"
    cmd_update "$2"
    ;;
  *) die "usage: $0 [update YYYY-MM]" ;;
esac
