#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Fail (or warn) if build artifacts embed the build machine's home directory
# or user name. Archives (.aar, .apk, .jar, .zip) are unpacked recursively and
# every file is scanned with `strings -a`.
#
# Usage: check-paths.sh [--strict] ARTIFACT...
#   --strict  every finding is an error (used by `make ci`)
#   default   findings in debug artifacts are warnings; findings in release
#             APKs (*release*.apk) are always errors.
set -euo pipefail

strict=0
if [[ "${1:-}" == "--strict" ]]; then
  strict=1
  shift
fi

home="${HOME%/}"
user="$(id -un)"
if [[ -z "$home" || "$home" == "/" || -z "$user" ]]; then
  echo "check-paths: cannot determine HOME or user name" >&2
  exit 2
fi

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# unpack ARCHIVE DIR: extract, then recurse into nested archives.
unpack() {
  local archive="$1" dir="$2"
  mkdir -p "$dir"
  unzip -qq -o "$archive" -d "$dir" 2>/dev/null || true
  local nested
  while IFS= read -r -d '' nested; do
    unpack "$nested" "$nested.d"
  done < <(find "$dir" -type f \( -name '*.jar' -o -name '*.zip' -o -name '*.aar' -o -name '*.apk' \) -print0)
}

errors=0
warnings=0
checked=0
for artifact in "$@"; do
  [[ -f "$artifact" ]] || continue
  checked=$((checked + 1))
  work="$tmp/$checked"
  unpack "$artifact" "$work"
  hits="$(find "$work" -type f -print0 |
    xargs -0 -r -n 50 sh -c 'h=$1; u=$2; shift 2; for f; do
        if strings -a "$f" | grep -q -F -e "$h" || strings -a "$f" | grep -q -w -F -e "$u"; then echo "$f"; fi
      done' check "$home" "$user" |
    sort -u | sed "s|^$work/||")" || true
  [[ -z "$hits" ]] && { echo "check-paths: clean   $(basename "$artifact")"; continue; }

  severity=warning
  if [[ $strict -eq 1 || "$(basename "$artifact")" == *release*.apk ]]; then
    severity=error
  fi
  echo "check-paths: $severity: $(basename "$artifact") embeds the home directory or user name in:" >&2
  sed 's/^/    /' <<<"$hits" >&2
  if [[ $severity == error ]]; then errors=$((errors + 1)); else warnings=$((warnings + 1)); fi
done

if [[ $checked -eq 0 ]]; then
  echo "check-paths: no artifacts to check" >&2
  exit 1
fi
if [[ $errors -gt 0 ]]; then
  echo "check-paths: FAILED ($errors artifact(s) leak local paths)" >&2
  exit 1
fi
if [[ $warnings -gt 0 ]]; then
  echo "check-paths: WARNING ($warnings debug artifact(s) leak local paths; never distribute them)" >&2
fi
echo "check-paths: OK ($checked artifact(s))"
