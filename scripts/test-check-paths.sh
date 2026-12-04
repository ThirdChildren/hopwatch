#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Self-test for scripts/check-paths.sh. Builds small synthetic archives (no real
# build output, no real paths) and runs the checker under a fake identity: HOME
# is overridden and `id -un` is shadowed by a stub on PATH (other `id` calls go
# to the real one, wherever it is installed). The default identity
# mirrors the GitHub runner (HOME=/home/runner, user `runner`), where the user
# name is a dictionary word that also occurs as a code identifier.
#
# Usage: test-check-paths.sh   (exit 0 when every case passes)
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
checker="$here/check-paths.sh"
real_allow="$here/check-paths.allow"

for tool in zip unzip strings; do
  command -v "$tool" >/dev/null || { echo "test-check-paths: '$tool' is required" >&2; exit 2; }
done

real_id="$(command -v id)"
[[ "$real_id" == /* ]] || { echo "test-check-paths: 'id' not found as a command" >&2; exit 2; }

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin"
cat >"$tmp/bin/id" <<'EOF'
#!/bin/sh
if [ "$1" = "-un" ]; then echo "$FAKE_USER"; else exec "$REAL_ID" "$@"; fi
EOF
chmod +x "$tmp/bin/id"

# Test-only allowlist: same format as check-paths.allow.
cat >"$tmp/allow" <<'EOF'
# fixture: a dex string table entry equal to the user name
runner  runner
# entries with a '/' are ignored: never a HOME match, never a path-like string
runner  /home/runner/work
runner  /home/runner/work/hopwatch/hopwatch/engine
runner  see runner/cache
EOF

# mkzip OUT NAME=CONTENT...: zip archive whose entries hold the given text.
mkzip() {
  local out="$1" d
  shift
  d="$(mktemp -d "$tmp/z.XXXXXX")"
  local spec
  for spec in "$@"; do
    mkdir -p "$d/$(dirname "${spec%%=*}")"
    printf '%s\n' "${spec#*=}" >"$d/${spec%%=*}"
  done
  (cd "$d" && zip -q -r "$out" .)
}

# mkzip16 OUT NAME=CONTENT: like mkzip, one entry holding CONTENT as UTF-16LE
# between two NUL-padded binary blocks (as in a resources.arsc string pool).
mkzip16() {
  local out="$1" spec="$2" d s i
  d="$(mktemp -d "$tmp/z.XXXXXX")"
  s="${spec#*=}"
  mkdir -p "$d/$(dirname "${spec%%=*}")"
  {
    printf '\001\002\000\000'
    for ((i = 0; i < ${#s}; i++)); do printf '%s\000' "${s:i:1}"; done
    printf '\000\000\003\004'
  } >"$d/${spec%%=*}"
  (cd "$d" && zip -q -r "$out" .)
}

pass=0
fail=0
# expect NAME WANT_EXIT USER ALLOWFILE ARGS...: run the checker and compare the exit code.
expect() {
  local name="$1" want="$2" user="$3" allow="$4"
  shift 4
  local got=0 out
  out="$(FAKE_USER="$user" REAL_ID="$real_id" HOME="/home/$user" PATH="$tmp/bin:$PATH" CHECK_PATHS_ALLOW="$allow" \
    "$checker" "$@" 2>&1)" || got=$?
  if [[ "$got" == "$want" ]]; then
    pass=$((pass + 1))
    echo "ok   $name"
  else
    fail=$((fail + 1))
    echo "FAIL $name: exit $got, want $want"
    # shellcheck disable=SC2001 # prefixes every line, which ${out//} cannot do
    sed 's/^/       | /' <<<"$out"
  fi
}

f="$tmp/f"
mkdir -p "$f/clean" "$f/home" "$f/ident" "$f/manifest" "$f/word" "$f/homeexact" "$f/alice" "$f/rel" \
  "$f/relpath" "$f/aarword" "$f/otherdex" "$f/paging" "$f/paginglong" "$f/u16home" "$f/u16rel" "$f/u16word" "$f/u16clean"

mkzip "$f/inner-clean.jar" "a/B.class=hello world"
mkzip "$f/clean/engine.aar" "classes.jar.txt=placeholder"
(cd "$f" && zip -q clean/engine.aar inner-clean.jar)
mkzip "$f/inner-home.jar" "x/Info.txt=built from /home/runner/work/hopwatch/hopwatch/engine"
mkzip "$f/home/engine.aar" "R.txt=int id 1"
(cd "$f" && zip -q home/engine.aar inner-home.jar)
mkzip "$f/ident/app-debug.apk" "classes10.dex=runner" "classes.dex=running runnable TestRunner runners"
mkzip "$f/manifest/app-debug.apk" "META-INF/MANIFEST.MF=Built-By: runner"
mkzip "$f/word/app-debug.apk" "classes2.dex=see runner/cache"
mkzip "$f/homeexact/app-debug.apk" "classes3.dex=/home/runner/work"
mkzip "$f/rel/app-release-unsigned.apk" "classes10.dex=runner"
mkzip "$f/alice/app-debug.apk" "classes10.dex=alice"
# Fake runner build path in a release APK and the bare word in an AAR.
mkzip "$f/relpath/app-release-unsigned.apk" "classes10.dex=/home/runner/work/hopwatch/hopwatch/engine"
mkzip "$f/aarword/engine.aar" "classes.jar=runner"
# The identifier in any dex; the paging message, exact and with extra text.
mkzip "$f/otherdex/app-debug.apk" "classes7.dex=runner"
mkzip "$f/paging/app-release-unsigned.apk" "classes2.dex=Cancelled isolated runner"
mkzip "$f/paginglong/app-release-unsigned.apk" "classes2.dex=Cancelled isolated runner now"
# UTF-16LE strings, invisible to plain `strings -a`.
mkzip16 "$f/u16home/app-debug.apk" "resources.arsc=/home/runner/work/hopwatch/hopwatch/engine"
mkzip16 "$f/u16rel/app-release-unsigned.apk" "resources.arsc=/home/runner/work/hopwatch/hopwatch/engine"
mkzip16 "$f/u16word/app-release-unsigned.apk" "res/layout/a.xml=built by runner"
mkzip16 "$f/u16clean/app-release-unsigned.apk" "resources.arsc=HopWatch connections"

none="$tmp/no-allow"
: >"$none"

expect "clean nested archive"                 0 runner "$none" --strict "$f/clean/engine.aar"
expect "HOME in nested jar is an error"       1 runner "$none" --strict "$f/home/engine.aar"
expect "HOME leak in debug is a warning"      0 runner "$none" "$f/home/engine.aar"
expect "user word in a release APK, no flag"  1 runner "$none" "$f/rel/app-release-unsigned.apk"
expect "identifier without allowlist fails"   1 runner "$none" --strict "$f/ident/app-debug.apk"
expect "allowlisted exact identifier is ok"   0 runner "$tmp/allow" --strict "$f/ident/app-debug.apk"
expect "allowlist is exact: Built-By fails"   1 runner "$tmp/allow" --strict "$f/manifest/app-debug.apk"
expect "allowlist is exact: path-like fails"  1 runner "$tmp/allow" --strict "$f/word/app-debug.apk"
expect "allowlist never exempts HOME"         1 runner "$tmp/allow" --strict "$f/homeexact/app-debug.apk"
expect "allowlisted word in a release APK"    0 runner "$tmp/allow" --strict "$f/rel/app-release-unsigned.apk"
expect "allowlist is per user"                1 alice  "$tmp/allow" --strict "$f/alice/app-debug.apk"
expect "strict: missing artifact fails"       1 runner "$none" --strict "$f/clean/engine.aar" "$f/missing.apk"
expect "default: missing artifact skipped"    0 runner "$none" "$f/clean/engine.aar" "$f/missing.apk"
expect "no artifacts at all fails"            1 runner "$none" "$f/missing.apk"
# The committed allowlist must cover the known runner false positive (dex identifier).
expect "committed allowlist: runner identifier" 0 runner "$real_allow" --strict "$f/ident/app-debug.apk"
expect "committed allowlist: Built-By fails"    1 runner "$real_allow" --strict "$f/manifest/app-debug.apk"
# ADR-025 (update of 2026-12-04): exact strings for the user, in any entry of
# a debug or release APK; never HOME, never a '/', never an AAR.
expect "committed allowlist: runner path in release fails" 1 runner "$real_allow" --strict "$f/relpath/app-release-unsigned.apk"
expect "committed allowlist: runner path in release, no flag" 1 runner "$real_allow" "$f/relpath/app-release-unsigned.apk"
expect "committed allowlist: runner word in release is ok" 0 runner "$real_allow" --strict "$f/rel/app-release-unsigned.apk"
expect "committed allowlist: runner word in aar fails"     1 runner "$real_allow" --strict "$f/aarword/engine.aar"
expect "committed allowlist: identifier in any dex"        0 runner "$real_allow" --strict "$f/otherdex/app-debug.apk"
expect "committed allowlist: paging message in release"    0 runner "$real_allow" --strict "$f/paging/app-release-unsigned.apk"
expect "committed allowlist: longer string fails"          1 runner "$real_allow" --strict "$f/paginglong/app-release-unsigned.apk"
expect "committed allowlist: other user is not exempted"   1 alice  "$real_allow" --strict "$f/alice/app-debug.apk"
expect "slash entry never exempts a path-like string"      1 runner "$tmp/allow" --strict "$f/word/app-debug.apk"
expect "slash entry never exempts a release path"          1 runner "$tmp/allow" --strict "$f/relpath/app-release-unsigned.apk"
expect "aar is never exempted"                             1 runner "$tmp/allow" --strict "$f/aarword/engine.aar"
# 1d(b): UTF-16LE strings are scanned too.
expect "UTF-16LE: HOME in a debug APK, strict, fails"     1 runner "$none" --strict "$f/u16home/app-debug.apk"
expect "UTF-16LE: HOME in a debug APK is a warning"       0 runner "$none" "$f/u16home/app-debug.apk"
expect "UTF-16LE: HOME in a release APK fails"            1 runner "$real_allow" "$f/u16rel/app-release-unsigned.apk"
expect "UTF-16LE: user word in a release APK fails"       1 runner "$real_allow" --strict "$f/u16word/app-release-unsigned.apk"
expect "UTF-16LE: other user, same file, is clean"        0 alice  "$none" --strict "$f/u16word/app-release-unsigned.apk"
expect "UTF-16LE: clean text is clean"                    0 runner "$none" --strict "$f/u16clean/app-release-unsigned.apk"

echo "test-check-paths: $pass passed, $fail failed"
[[ $fail -eq 0 ]]
