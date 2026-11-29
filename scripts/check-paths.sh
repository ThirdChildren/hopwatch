#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Fail (or warn) if build artifacts embed the build machine's home directory
# or user name. Archives (.aar, .apk, .jar, .zip) are unpacked recursively and
# every file is scanned with `strings -a`, both as 8-bit text (UTF-8, MUTF-8 in
# dex files) and as UTF-16LE (`strings -a -e l`: string pools of
# resources.arsc and binary XML can be UTF-16).
#
# Not inspected: content that is compressed inside a file rather than stored
# as a zip entry. The one known case is assets/dexopt/baseline.prof (ART
# profile, zlib-compressed by AGP): it lists class and method descriptors of
# the app, not build paths, and is not unpacked here.
#
# Usage: check-paths.sh [--strict] ARTIFACT...
#   --strict  every finding is an error and every listed artifact must exist
#             (used by `make ci`)
#   default   findings in debug artifacts are warnings; findings in release
#             APKs (*release*.apk) are always errors; missing artifacts are
#             skipped.
#
# A match of $HOME is always a finding. A match of the user name (whole word)
# is a finding unless check-paths.allow (or $CHECK_PATHS_ALLOW) lists that
# exact string for that user, artifact and archive entry: see the file header.
set -euo pipefail

strict=0
if [[ "${1:-}" == "--strict" ]]; then
  strict=1
  shift
fi

# Missing tools would make every artifact look clean: fail instead.
for tool in unzip strings find grep; do
  command -v "$tool" >/dev/null || { echo "check-paths: required tool '$tool' not found" >&2; exit 2; }
done

home="${HOME%/}"
user="$(id -un)"
if [[ -z "$home" || "$home" == "/" || -z "$user" ]]; then
  echo "check-paths: cannot determine HOME or user name" >&2
  exit 2
fi

allow_file="${CHECK_PATHS_ALLOW:-$(dirname "${BASH_SOURCE[0]}")/check-paths.allow}"
# Allowlist entries for the current user: "artifact-glob<TAB>entry-glob<TAB>string".
allow=()
if [[ -f "$allow_file" ]]; then
  while read -r a_user a_artifact a_entry a_string; do
    [[ -z "${a_user:-}" || "$a_user" == \#* ]] && continue
    [[ "$a_user" == "$user" && -n "${a_string:-}" ]] || continue
    allow+=("$a_artifact"$'\t'"$a_entry"$'\t'"$a_string")
  done <"$allow_file"
fi

# allowed ARTIFACT ENTRY STRING: 0 if an allowlist entry exempts STRING.
# Artifact name, entry path and string must all match exactly (no globs).
# Release APKs and AARs can never be exempted (ADR-025), whatever the file says.
allowed() {
  case "$1" in *release* | *.aar) return 1 ;; esac
  local e a_artifact a_entry a_string
  for e in ${allow[@]+"${allow[@]}"}; do
    IFS=$'\t' read -r a_artifact a_entry a_string <<<"$e"
    if [[ "$1" == "$a_artifact" && "$2" == "$a_entry" && "$3" == "$a_string" ]]; then
      return 0
    fi
  done
  return 1
}

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# unpack ARCHIVE DIR [top]: extract, then recurse into nested archives. A
# top-level artifact that cannot be unpacked, or unpacks to nothing, is an
# error (exit 2): it must never be reported as clean. Nested entries with an
# archive extension that are not zips are tolerated (scanned as plain files).
unpack() {
  local archive="$1" dir="$2" top="${3:-}"
  mkdir -p "$dir"
  if [[ -n "$top" ]]; then
    if ! unzip -qq -o "$archive" -d "$dir"; then
      echo "check-paths: cannot unpack $archive" >&2
      exit 2
    fi
    if [[ -z "$(find "$dir" -type f -print -quit)" ]]; then
      echo "check-paths: $archive unpacked to nothing" >&2
      exit 2
    fi
  else
    unzip -qq -o "$archive" -d "$dir" 2>/dev/null || true
  fi
  local nested
  while IFS= read -r -d '' nested; do
    unpack "$nested" "$nested.d"
  done < <(find "$dir" -type f \( -name '*.jar' -o -name '*.zip' -o -name '*.aar' -o -name '*.apk' \) -print0)
}

errors=0
warnings=0
checked=0
for artifact in "$@"; do
  if [[ ! -f "$artifact" ]]; then
    if [[ $strict -eq 1 ]]; then
      echo "check-paths: error: $artifact not found" >&2
      errors=$((errors + 1))
    fi
    continue
  fi
  checked=$((checked + 1))
  name="$(basename "$artifact")"
  work="$tmp/$checked"
  unpack "$artifact" "$work" top

  findings=""
  exempted=0
  while IFS= read -r -d '' file; do
    rel="${file#"$work"/}"
    # Candidate strings: anything containing HOME or the user name.
    while IFS= read -r s; do
      if [[ "$s" == *"$home"* ]]; then
        findings+="    $rel: ${s:0:160}"$'\n'
      elif grep -q -w -F -e "$user" <<<"$s"; then
        if allowed "$name" "$rel" "$s"; then
          exempted=$((exempted + 1))
        else
          findings+="    $rel: ${s:0:160}"$'\n'
        fi
      fi
    done < <({ strings -a "$file"; strings -a -e l "$file"; } | grep -F -e "$home" -e "$user" || true)
  done < <(find "$work" -type f -print0 | sort -z)

  note=""
  [[ $exempted -gt 0 ]] && note=" ($exempted allowlisted match(es), see $(basename "$allow_file"))"
  if [[ -z "$findings" ]]; then
    echo "check-paths: clean   $name$note"
    continue
  fi

  severity=warning
  if [[ $strict -eq 1 || "$name" == *release*.apk ]]; then
    severity=error
  fi
  echo "check-paths: $severity: $name embeds the home directory or user name$note:" >&2
  # At most 20 lines per artifact, so a real leak does not flood the log.
  head -n 20 <<<"${findings%$'\n'}" >&2
  if [[ $severity == error ]]; then errors=$((errors + 1)); else warnings=$((warnings + 1)); fi
done

if [[ $checked -eq 0 && $errors -eq 0 ]]; then
  echo "check-paths: no artifacts to check" >&2
  exit 1
fi
if [[ $errors -gt 0 ]]; then
  echo "check-paths: FAILED ($errors artifact(s) leak local paths or are missing)" >&2
  exit 1
fi
if [[ $warnings -gt 0 ]]; then
  echo "check-paths: WARNING ($warnings debug artifact(s) leak local paths; never distribute them)" >&2
fi
echo "check-paths: OK ($checked artifact(s))"
