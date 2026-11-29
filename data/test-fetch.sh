#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Offline self-test for data/fetch-geodata.sh and data/check-geodata-age.sh
# (`make test-geodata`, part of `make ci`). Every file is synthetic and
# generated here; a small Python HTTP server on 127.0.0.1 plays DB-IP, Natural
# Earth, the DB-IP download pages and the release mirror. No real dataset is
# downloaded, the real mirror is never contacted (GEODATA_MIRROR is always
# set) and nothing outside a temporary directory is touched.
#
# Usage: test-fetch.sh   (exit 0 when every case passes)
set -eu

here=$(cd "$(dirname "$0")" && pwd)
fetch=$here/fetch-geodata.sh
age=$here/check-geodata-age.sh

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
mkdir -p "$srv/free" "$srv/ne" "$srv/db" "$srv/mirror" "$src" "$pristine"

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
  # $answer (y, n or empty) is the reply to the `update` question and $mirror
  # the mirror base URL (empty: no mirror); both are reset after each run.
  GEODATA_ROOT=$r GEODATA_CACHE=$r/data/cache GEODATA_LOCK=$l GEODATA_MIRROR=${mirror:-} \
    GEODATA_DBIP_PAGE=$base/db GEODATA_INSECURE_LOCALHOST=1 GEODATA_CONFIRM=${answer:-} \
    "$fetch" "$@" >"$out" 2>&1 </dev/null || rc=$?
  answer=
  mirror=
}
answer=
mirror=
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
GEODATA_LOCK=$lock GEODATA_ROOT=$tmp/fresh4 GEODATA_CACHE=$tmp/fresh4/cache GEODATA_MIRROR='' \
  "$fetch" bogus >"$out" 2>&1 || rc=$?
check "unknown argument rejected" failed

# --- Cases: mirror ----------------------------------------------------------------
# The mirror serves the files of the lock under geodata-<DB-IP month>/<name>.
mdir=$srv/mirror/geodata-2026-11
mkdir -p "$mdir"
cp "$srv/free/dbip-country-lite-2026-11.mmdb.gz" "$srv/free/dbip-asn-lite-2026-11.mmdb.gz" \
  "$srv/ne/ne_50m_admin_0_countries.geojson" "$mdir/"
rm -rf "$pristine" && mkdir -p "$pristine" && cp -R "$srv/." "$pristine/"
restore_server() { rm -rf "$srv" && mkdir -p "$srv" && cp -R "$pristine/." "$srv/"; }
new_requests() { tail -n +"$((before + 1))" "$tmp/requests"; } # requests since $before
origin_requests() { new_requests | grep -c -E '^GET /(free|ne)/' || true; }
mirror_requests() { new_requests | grep -c -E '^GET /mirror/' || true; }

mroot=$tmp/mirror1
before=$(requests)
mirror=$base/mirror
run "$mroot" "$lock"
check "mirror: fetch succeeds" succeeded
check "mirror: installs the three files" installed_ok "$mroot" 2026-11
check "mirror: three requests to the mirror" [ "$(mirror_requests)" -eq 3 ]
check "mirror: no request to the origin" [ "$(origin_requests)" -eq 0 ]
check "mirror: files cached by SHA-256" [ -f "$mroot/data/cache/sha256/$country_sha/dbip-country-lite-2026-11.mmdb.gz" ]
check "mirror: reports the release" says "(mirror geodata-2026-11)"

before=$(requests)
mirror=$base/mirror/
run "$mroot" "$lock"
check "mirror: the cache comes first (trailing slash accepted)" succeeded
check "mirror: the cache comes first (no request)" [ "$(requests)" -eq "$before" ]

# No release for the month yet: 404 from the mirror, silently to the origin.
rm -rf "$mdir"
before=$(requests)
mirror=$base/mirror
run "$tmp/mirror2" "$lock"
check "mirror 404: fetch succeeds" succeeded
check "mirror 404: installs the files from the origin" installed_ok "$tmp/mirror2" 2026-11
check "mirror 404: one mirror request per file" [ "$(mirror_requests)" -eq 3 ]
check "mirror 404: one origin request per file" [ "$(origin_requests)" -eq 3 ]
quiet() { ! grep -q -i -e warning -e error -e 'curl:' "$out"; }
check "mirror 404: no warning, no curl error" quiet
restore_server

# A mirror copy with a wrong byte: warning, then the origin.
flip_byte "$mdir/dbip-country-lite-2026-11.mmdb.gz"
before=$(requests)
mirror=$base/mirror
run "$tmp/mirror3" "$lock"
check "mirror with wrong bytes: fetch succeeds" succeeded
check "mirror with wrong bytes: warns" \
  says "warning: $base/mirror/geodata-2026-11/dbip-country-lite-2026-11.mmdb.gz does not match the lock"
check "mirror with wrong bytes: installs the original" installed_ok "$tmp/mirror3" 2026-11
check "mirror with wrong bytes: only that file from the origin" [ "$(origin_requests)" -eq 1 ]
check "mirror with wrong bytes: the bad copy is not cached" \
  [ "$(find "$tmp/mirror3/data/cache/sha256" -type f | wc -l | tr -d ' ')" -eq 3 ]

# Mirror and origin both wrong: error, assets of a previous install untouched.
flip_byte "$srv/free/dbip-country-lite-2026-11.mmdb.gz"
good=$(digest "$mroot/$assets_rel")
rm -f "$mroot/data/cache/sha256/$country_sha/dbip-country-lite-2026-11.mmdb.gz"
mirror=$base/mirror
run "$mroot" "$lock"
check "mirror and origin wrong: fetch fails" failed
check "mirror and origin wrong: warns about the mirror" says "does not match the lock (SHA-256"
check "mirror and origin wrong: SHA-256 mismatch of the origin reported" \
  says "SHA-256 mismatch for dbip-country-lite-2026-11.mmdb.gz"
check "mirror and origin wrong: assets unchanged" [ "$(digest "$mroot/$assets_rel")" = "$good" ]
check "mirror and origin wrong: nothing cached for it" \
  [ ! -e "$mroot/data/cache/sha256/$country_sha/dbip-country-lite-2026-11.mmdb.gz" ]
check "mirror and origin wrong: no temporary files left" no_leftovers "$mroot"
restore_server

# A lock whose DB-IP month is gone from DB-IP (404) still builds from the mirror.
mkdir -p "$srv/mirror/geodata-2025-01"
cp "$srv/free/dbip-country-lite-2026-11.mmdb.gz" "$srv/mirror/geodata-2025-01/dbip-country-lite-2025-01.mmdb.gz"
before=$(requests)
mirror=$base/mirror
run "$tmp/mirror4" "$tmp/lock-404"
check "expired month on the mirror: fetch succeeds" succeeded
check "expired month on the mirror: no request to DB-IP" [ "$(origin_requests)" -eq 0 ]
restore_server
mirror=$base/mirror
run "$tmp/mirror5" "$tmp/lock-404"
check "expired month, mirror 404: fails" failed
check "expired month, mirror 404: suggests make geodata-update" says "make geodata-update MONTH=YYYY-MM"
check "expired month, mirror 404: nothing installed" [ ! -e "$tmp/mirror5/$assets_rel" ]

# DB-IP entries with different months: no mirror tag, origin only.
{
  entry dbip-country-lite-2026-11.mmdb.gz free/dbip-country-lite-2026-11.mmdb.gz dbip-country-lite.mmdb
  entry dbip-asn-lite-2026-12.mmdb.gz free/dbip-asn-lite-2026-12.mmdb.gz dbip-asn-lite.mmdb
} >"$tmp/lock-mixed"
before=$(requests)
mirror=$base/mirror
run "$tmp/mirror6" "$tmp/lock-mixed"
check "mixed DB-IP months: fetch succeeds" succeeded
check "mixed DB-IP months: no request to the mirror" [ "$(mirror_requests)" -eq 0 ]
check "mixed DB-IP months: warns that the mirror is not used" says "the mirror is not used"

# A mirror that is not https (or the local test server) is rejected up front.
before=$(requests)
mirror=http://example.org/releases
run "$tmp/mirror7" "$lock"
check "plain http mirror: fails" failed
check "plain http mirror: reported" says "invalid or non-https GEODATA_MIRROR"
check "plain http mirror: no request" [ "$(requests)" -eq "$before" ]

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

# --- Cases: check-geodata-age.sh --------------------------------------------------
# run_age LOCK TODAY: run the monthly check against the local server.
run_age() {
  rc=0
  GEODATA_LOCK=$1 GEODATA_TODAY=$2 GEODATA_INSECURE_LOCALHOST=1 GITHUB_ACTIONS='' \
    "$age" >"$out" 2>&1 </dev/null || rc=$?
}
head_requests() { new_requests | grep -c '^HEAD ' || true; }
get_requests() { new_requests | grep -c '^GET ' || true; }
write_lock "$tmp/lock-age" 2026-11
write_lock "$tmp/lock-age-dec" 2026-12

before=$(requests)
run_age "$tmp/lock-age" 2026-11-03
check "age: current month succeeds" succeeded
check "age: one HEAD request per entry" [ "$(head_requests)" -eq 3 ]
check "age: nothing downloaded" [ "$(get_requests)" -eq 0 ]

run_age "$tmp/lock-age" 2026-12-03
check "age: previous month fails" failed
check "age: previous month suggests the new month" says "make geodata-update MONTH=2026-12"
check "age: previous month says when the lock stops working" says "stops working at the end of 2026-12"

run_age "$tmp/lock-age-dec" 2027-01-03
check "age: previous month across a new year fails" failed
check "age: previous month across a new year suggests 2027-01" says "make geodata-update MONTH=2027-01"

run_age "$tmp/lock-age" 2027-01-03
check "age: older month fails" failed
check "age: older month is reported as expired" says "the lock has expired"
check "age: older month names the months DB-IP serves" says "DB-IP serves only 2026-12 and 2027-01"

run_age "$tmp/lock-age-dec" 2026-11-30
check "age: lock month after today fails" failed
check "age: lock month after today reported" says "after the current month"

# 08 and 09 must not be read as octal numbers.
run_age "$tmp/lock-age" 2026-09-15
check "age: month 09 is not octal (lock after today)" says "after the current month (2026-09)"

run_age "$tmp/lock-age" 2026-11-31x
check "age: invalid GEODATA_TODAY rejected" failed
check "age: invalid GEODATA_TODAY reported" says "GEODATA_TODAY must be YYYY-MM-DD"

# 404 on a URL of the lock.
run_age "$tmp/lock-404" 2025-01-10
check "age: 404 on a DB-IP URL fails" failed
check "age: 404 on a DB-IP URL reported" says "HTTP 404"
sed 's#/ne/ne_50m_admin_0_countries\.geojson #/ne/missing.geojson #' "$tmp/lock-age" >"$tmp/lock-age-ne404"
run_age "$tmp/lock-age-ne404" 2026-11-03
check "age: 404 on the Natural Earth URL fails" failed
check "age: 404 on the Natural Earth URL reported" says "missing.geojson: HTTP 404"

# Malformed locks fail without any request.
bad_age() { # DESCRIPTION LOCK-CONTENT
  printf '%s\n' "$2" >"$tmp/lock-age-bad"
  before=$(requests)
  run_age "$tmp/lock-age-bad" 2026-11-03
  if failed && [ "$(requests)" -eq "$before" ]; then ok "age: malformed lock rejected: $1"; else ko "age: malformed lock rejected: $1"; fi
}
bad_age "three fields" "dbip-asn-lite-2026-11.mmdb.gz $base/free/dbip-asn-lite-2026-11.mmdb.gz $z64"
bad_age "no DB-IP entry" "a.geojson $base/ne/ne_50m_admin_0_countries.geojson $z64 $geo/a.geojson"
bad_age "only comments" "# nothing"
bad_age "plain http to another host" "dbip-asn-lite-2026-11.mmdb.gz http://example.org/a.gz $z64 $geo/a.mmdb"
bad_age "malformed sha256" "dbip-asn-lite-2026-11.mmdb.gz $base/free/dbip-asn-lite-2026-11.mmdb.gz XYZ $geo/a.mmdb"
bad_age "different DB-IP months" "$(cat "$tmp/lock-mixed")"

rc=0
GEODATA_LOCK=$tmp/missing.lock GEODATA_TODAY=2026-11-03 "$age" >"$out" 2>&1 </dev/null || rc=$?
check "age: missing lock fails" failed

echo
echo "test-fetch: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
