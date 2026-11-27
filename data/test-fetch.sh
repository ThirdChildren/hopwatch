#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Offline self-test for data/fetch-geodata.sh (`make test-geodata`, part of
# `make ci`). Every file is synthetic and generated here; a small Python HTTP
# server on 127.0.0.1 plays DB-IP, Natural Earth and the DB-IP download
# pages. No real dataset is downloaded and nothing outside a temporary
# directory is touched.
#
# Usage: test-fetch.sh   (exit 0 when every case passes)
set -eu

here=$(cd "$(dirname "$0")" && pwd)
fetch=$here/fetch-geodata.sh

for tool in python3 curl gzip sha256sum sha1sum cmp dd; do
  command -v "$tool" >/dev/null 2>&1 || { echo "test-fetch: '$tool' is required" >&2; exit 2; }
done

tmp=$(mktemp -d)
server_pid=
cleanup() {
  if [ -n "$server_pid" ]; then kill "$server_pid" 2>/dev/null || true; fi
  rm -rf "$tmp"
}
trap cleanup EXIT
trap 'exit 130' INT TERM HUP

# Only the local server is contacted: no proxy, no ~/.curlrc (the script uses -q).
unset http_proxy https_proxy HTTP_PROXY HTTPS_PROXY ALL_PROXY all_proxy
NO_PROXY=127.0.0.1
no_proxy=127.0.0.1
export NO_PROXY no_proxy

srv=$tmp/srv        # served by the HTTP server
src=$tmp/src        # uncompressed originals, to compare the installed files
pristine=$tmp/pristine
mkdir -p "$srv/free" "$srv/ne" "$srv/db" "$src" "$pristine"

# --- HTTP server ---------------------------------------------------------------
cat >"$tmp/server.py" <<'EOF'
import functools, http.server, os, sys

served, port_file, log_file = sys.argv[1:4]

class Handler(http.server.SimpleHTTPRequestHandler):
    def log_request(self, code="-", size="-"):
        with open(log_file, "a") as f:
            f.write("%s %s %s\n" % (self.command, self.path, code))

    def log_message(self, *args):
        pass

httpd = http.server.ThreadingHTTPServer(
    ("127.0.0.1", 0), functools.partial(Handler, directory=served))
with open(port_file + ".tmp", "w") as f:
    f.write(str(httpd.server_address[1]))
os.rename(port_file + ".tmp", port_file)
httpd.serve_forever()
EOF
: >"$tmp/requests"
python3 -I "$tmp/server.py" "$srv" "$tmp/port" "$tmp/requests" &
server_pid=$!
i=0
while [ ! -s "$tmp/port" ]; do
  i=$((i + 1))
  if [ "$i" -gt 100 ] || ! kill -0 "$server_pid" 2>/dev/null; then
    echo "test-fetch: the local HTTP server did not start" >&2
    exit 2
  fi
  sleep 0.1
done
base=http://127.0.0.1:$(cat "$tmp/port")

# --- Fixtures --------------------------------------------------------------------
# mkdb KIND MONTH: synthetic "mmdb" (text, deterministic) and its .gz on the server.
mkdb() {
  f=$src/dbip-$1-lite-$2.mmdb
  : >"$f"
  n=0
  while [ "$n" -lt 300 ]; do
    printf 'synthetic %s database %s, record %d\n' "$1" "$2" "$n" >>"$f"
    n=$((n + 1))
  done
  gzip -n -c "$f" >"$srv/free/dbip-$1-lite-$2.mmdb.gz"
}
for m in 2026-11 2026-12; do
  mkdb country "$m"
  mkdb asn "$m"
done
printf '{"type":"FeatureCollection","features":[]}\n' >"$src/ne.geojson"
cp "$src/ne.geojson" "$srv/ne/ne_50m_admin_0_countries.geojson"
printf 'plain text, not gzip\n' >"$srv/free/not-gzip.mmdb.gz"
cp -R "$srv/." "$pristine/"

sha256() { sha256sum "$1" | cut -d ' ' -f 1; }
sha1() { sha1sum "$1" | cut -d ' ' -f 1; }

# Fake DB-IP download pages listing the SHA1 of the decompressed 2026-12 files.
for kind in country asn; do
  printf '<html><body>MMDB SHA1SUM %s</body></html>\n' \
    "$(sha1 "$src/dbip-$kind-lite-2026-12.mmdb")" >"$srv/db/ip-to-$kind-lite"
done

assets_rel=android/app/src/main/assets/geo
geo=android/app/src/main/assets/geo

# entry NAME PATH DEST [SHA]: one lock line for a file served at PATH.
entry() {
  printf '%s %s/%s %s %s/%s\n' "$1" "$base" "$2" "${4:-$(sha256 "$srv/$2")}" "$geo" "$3"
}

# write_lock FILE MONTH: lock with the three standard entries for MONTH.
write_lock() {
  {
    echo '# test lock'
    entry "dbip-country-lite-$2.mmdb.gz" "free/dbip-country-lite-$2.mmdb.gz" dbip-country-lite.mmdb
    entry "dbip-asn-lite-$2.mmdb.gz" "free/dbip-asn-lite-$2.mmdb.gz" dbip-asn-lite.mmdb
    echo '  # indented comment'
    echo
    entry ne_50m_admin_0_countries.geojson ne/ne_50m_admin_0_countries.geojson ne_50m_admin_0_countries.geojson
  } >"$1"
}

# --- Harness ---------------------------------------------------------------------
pass=0
fail=0
ok() { pass=$((pass + 1)); echo "ok    $1"; }
ko() {
  fail=$((fail + 1))
  echo "FAIL  $1"
  sed 's/^/      | /' "$out"
}
check() { # DESCRIPTION COMMAND...: pass if COMMAND succeeds
  d=$1
  shift
  if "$@"; then ok "$d"; else ko "$d"; fi
}

out=$tmp/out
rc=0
# run ROOT LOCK ARGS...: run fetch-geodata.sh against the local server.
run() {
  r=$1 l=$2
  shift 2
  rc=0
  # $answer (y, n or empty) is the reply to the `update` question; reset after each run.
  GEODATA_ROOT=$r GEODATA_CACHE=$r/data/cache GEODATA_LOCK=$l \
    GEODATA_DBIP_PAGE=$base/db GEODATA_INSECURE_LOCALHOST=1 GEODATA_CONFIRM=${answer:-} \
    "$fetch" "$@" >"$out" 2>&1 </dev/null || rc=$?
  answer=
}
answer=
requests() { wc -l <"$tmp/requests" | tr -d ' '; }
digest() { # DIR: checksum of every file in DIR, or "absent"
  if [ -d "$1" ]; then (cd "$1" && find . -type f | sort | while read -r f; do sha256sum "$f"; done); else echo absent; fi
}
failed() { [ "$rc" -ne 0 ]; }
succeeded() { [ "$rc" -eq 0 ]; }
says() { grep -F -q -- "$1" "$out"; }
same() { cmp -s "$1" "$2"; }
no_leftovers() { ! find "$1/data/cache" -mindepth 1 -maxdepth 1 -name 'tmp.*' | grep -q .; }
restore_server() { cp -R "$pristine/." "$srv/"; }
flip_byte() { # FILE: overwrite byte 20 with a different value
  if [ "$(dd if="$1" bs=1 skip=20 count=1 2>/dev/null)" = Z ]; then b=Y; else b=Z; fi
  printf '%s' "$b" | dd of="$1" bs=1 seek=20 conv=notrunc 2>/dev/null
}

installed_ok() { # ROOT MONTH: the three installed files match the originals
  same "$1/$assets_rel/dbip-country-lite.mmdb" "$src/dbip-country-lite-$2.mmdb" &&
    same "$1/$assets_rel/dbip-asn-lite.mmdb" "$src/dbip-asn-lite-$2.mmdb" &&
    same "$1/$assets_rel/ne_50m_admin_0_countries.geojson" "$src/ne.geojson" &&
    [ "$(find "$1/$assets_rel" -type f | wc -l | tr -d ' ')" -eq 3 ]
}

# --- Cases: fetch ----------------------------------------------------------------
root=$tmp/repo
lock=$tmp/geodata.lock
write_lock "$lock" 2026-11
cache=$root/data/cache/sha256
country_sha=$(sha256 "$srv/free/dbip-country-lite-2026-11.mmdb.gz")
asn_sha=$(sha256 "$srv/free/dbip-asn-lite-2026-11.mmdb.gz")

before=$(requests)
run "$root" "$lock"
check "fresh fetch succeeds" succeeded
check "fresh fetch installs the three files, decompressed" installed_ok "$root" 2026-11
check "fresh fetch downloads three files" [ "$(($(requests) - before))" -eq 3 ]
check "downloads are cached by SHA-256" [ -f "$cache/$country_sha/dbip-country-lite-2026-11.mmdb.gz" ]
check "no temporary files left in the cache" no_leftovers "$root"

before=$(requests)
run "$root" "$lock"
check "second fetch succeeds" succeeded
check "second fetch uses the cache (no request)" [ "$(requests)" -eq "$before" ]
check "second fetch reports cached files" says "cached     dbip-asn-lite-2026-11.mmdb.gz"

flip_byte "$cache/$country_sha/dbip-country-lite-2026-11.mmdb.gz"
before=$(requests)
run "$root" "$lock"
check "corrupted cache entry: fetch succeeds" succeeded
check "corrupted cache entry: downloaded again (one request)" [ "$(($(requests) - before))" -eq 1 ]
check "corrupted cache entry: reported" says "mismatch   dbip-country-lite-2026-11.mmdb.gz"
check "corrupted cache entry: installed files are correct" installed_ok "$root" 2026-11

: >"$cache/$asn_sha/dbip-asn-lite-2026-11.mmdb.gz"
run "$root" "$lock"
check "empty cache entry: downloaded again, installed" installed_ok "$root" 2026-11

# A corrupted cache entry and a server that serves an altered byte: failure.
good=$(digest "$root/$assets_rel")
flip_byte "$cache/$asn_sha/dbip-asn-lite-2026-11.mmdb.gz"
flip_byte "$srv/free/dbip-asn-lite-2026-11.mmdb.gz"
run "$root" "$lock"
check "altered byte on the server: fetch fails" failed
check "altered byte on the server: SHA-256 mismatch reported" says "SHA-256 mismatch for dbip-asn-lite-2026-11.mmdb.gz"
check "altered byte on the server: assets unchanged" [ "$(digest "$root/$assets_rel")" = "$good" ]
check "altered byte on the server: nothing cached for it" [ ! -e "$cache/$asn_sha/dbip-asn-lite-2026-11.mmdb.gz" ]
check "altered byte on the server: no temporary files left" no_leftovers "$root"
restore_server

# Lock whose SHA-256 differs in one digit from the served file, fresh clone.
fresh=$tmp/fresh1
good_sha=$(sha256 "$srv/ne/ne_50m_admin_0_countries.geojson")
case $good_sha in *0) bad_sha=${good_sha%?}1 ;; *) bad_sha=${good_sha%?}0 ;; esac
{
  entry dbip-country-lite-2026-11.mmdb.gz free/dbip-country-lite-2026-11.mmdb.gz dbip-country-lite.mmdb
  entry ne_50m_admin_0_countries.geojson ne/ne_50m_admin_0_countries.geojson ne.geojson "$bad_sha"
} >"$tmp/lock-badsha"
run "$fresh" "$tmp/lock-badsha"
check "checksum mismatch: fetch fails" failed
check "checksum mismatch: nothing installed (no assets directory)" [ ! -e "$fresh/$assets_rel" ]

# 404 on a DB-IP month that is no longer published.
fresh=$tmp/fresh2
entry dbip-country-lite-2025-01.mmdb.gz free/dbip-country-lite-2025-01.mmdb.gz dbip-country-lite.mmdb \
  "$country_sha" >"$tmp/lock-404"
run "$fresh" "$tmp/lock-404"
check "404 from DB-IP: fetch fails" failed
check "404 from DB-IP: suggests make geodata-update" says "make geodata-update MONTH=YYYY-MM"
check "404 from DB-IP: nothing installed" [ ! -e "$fresh/$assets_rel" ]

# A .gz entry that is not gzip (checksum right): nothing installed.
good=$(digest "$root/$assets_rel")
{
  cat "$lock"
  entry not-gzip.mmdb.gz free/not-gzip.mmdb.gz extra.mmdb
} >"$tmp/lock-notgz"
run "$root" "$tmp/lock-notgz"
check "invalid gzip: fetch fails" failed
check "invalid gzip: assets unchanged" [ "$(digest "$root/$assets_rel")" = "$good" ]

# Invalid lock files are rejected before any download.
z64=0000000000000000000000000000000000000000000000000000000000000000
bad_lock() { # DESCRIPTION LINE
  printf '%s\n' "$2" >"$tmp/lock-invalid"
  before=$(requests)
  run "$tmp/fresh3" "$tmp/lock-invalid"
  if failed && [ "$(requests)" -eq "$before" ] && [ ! -e "$tmp/fresh3/$assets_rel" ]; then ok "invalid lock rejected: $1"; else ko "invalid lock rejected: $1"; fi
}
bad_lock "dest outside the assets" "a.geojson $base/ne/ne_50m_admin_0_countries.geojson $z64 $geo/../../../x"
bad_lock "dest in another directory" "a.geojson $base/ne/ne_50m_admin_0_countries.geojson $z64 android/app/src/main/res/x"
bad_lock "plain http to another host" "a.geojson http://example.org/a.geojson $z64 $geo/a.geojson"
bad_lock "malformed sha256" "a.geojson $base/ne/ne_50m_admin_0_countries.geojson ABC $geo/a.geojson"
bad_lock "three fields" "a.geojson $base/ne/ne_50m_admin_0_countries.geojson $z64"
bad_lock "name with a slash" "../a.geojson $base/ne/ne_50m_admin_0_countries.geojson $z64 $geo/a.geojson"
bad_lock "duplicate dest" "a.geojson $base/a $z64 $geo/a.geojson
b.geojson $base/b $z64 $geo/a.geojson"
bad_lock "no entries" "# only a comment"

rc=0
GEODATA_LOCK=$lock GEODATA_ROOT=$tmp/fresh4 GEODATA_CACHE=$tmp/fresh4/cache \
  "$fetch" bogus >"$out" 2>&1 || rc=$?
check "unknown argument rejected" failed

# --- Cases: update -----------------------------------------------------------------
cp "$lock" "$tmp/lock-before"

run "$root" "$lock" update 2026-12
check "update without a terminal: succeeds" succeeded
check "update without a terminal: lock unchanged" same "$lock" "$tmp/lock-before"

answer=n; run "$root" "$lock" update 2026-12
check "update answered no: succeeds" succeeded
check "update answered no: lock unchanged" same "$lock" "$tmp/lock-before"
check "update prints the SHA1 of the decompressed mmdb" says "$(sha1 "$src/dbip-country-lite-2026-12.mmdb")"
check "update prints the SHA-256 of the .gz" says "$(sha256 "$srv/free/dbip-asn-lite-2026-12.mmdb.gz")"
check "update finds the SHA1 on the DB-IP page" says "(found on $base/db/ip-to-asn-lite)"

before=$(requests)
answer=y; run "$root" "$lock" update 2026-12
check "update answered yes: succeeds" succeeded
check "update answered yes: DB-IP entries moved to 2026-12" \
  [ "$(grep -c -- '-lite-2026-12\.mmdb\.gz ' "$lock")" -eq 2 ]
check "update answered yes: no 2026-11 entry left" [ "$(grep -c -- '2026-11' "$lock")" -eq 0 ]
kept_lines() { # OLD NEW: the Natural Earth entry and the comments are unchanged
  grep -F -x -q -- "$(grep '^ne_' "$1")" "$2" && grep -F -x -q '# test lock' "$2" &&
    grep -F -x -q '  # indented comment' "$2"
}
check "update answered yes: Natural Earth entry and comments kept" kept_lines "$tmp/lock-before" "$lock"
requests_after_update=$(requests)
run "$root" "$lock"
check "fetch after update: succeeds" succeeded
check "fetch after update: reuses the files downloaded by update" [ "$(requests)" -eq "$requests_after_update" ]
check "fetch after update: installs the 2026-12 files" installed_ok "$root" 2026-12
check "update downloaded the new month" [ "$before" -lt "$requests_after_update" ]

cp "$lock" "$tmp/lock-before"
answer=y; run "$root" "$lock" update 2027-01
check "update to an unpublished month: fails" failed
check "update to an unpublished month: lock unchanged" same "$lock" "$tmp/lock-before"

cp "$srv/free/dbip-country-lite-2026-12.mmdb.gz" "$srv/free/dbip-country-lite-2027-02.mmdb.gz"
cp "$srv/free/not-gzip.mmdb.gz" "$srv/free/dbip-asn-lite-2027-02.mmdb.gz"
answer=y; run "$root" "$lock" update 2027-02
check "update to a month with an invalid gzip: fails" failed
check "update to a month with an invalid gzip: lock unchanged" same "$lock" "$tmp/lock-before"

answer=y; run "$root" "$lock" update 2026-13
check "update with an invalid month: fails" failed
check "update with an invalid month: lock unchanged" same "$lock" "$tmp/lock-before"

printf '<html>no checksum here</html>\n' >"$srv/db/ip-to-country-lite"
answer=n; run "$root" "$lock" update 2026-12
check "update warns when the SHA1 is not on the page" says "NOT found on $base/db/ip-to-country-lite"
check "no temporary files left after update" no_leftovers "$root"

echo
echo "test-fetch: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
