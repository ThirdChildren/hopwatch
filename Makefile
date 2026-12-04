# SPDX-License-Identifier: GPL-3.0-or-later
#
# HopWatch build entry points. The ci job of CI runs `make ci` and nothing else
# (ADR-016); the geodata-mirror and geodata-check jobs run one script of data/
# each (ADR-048, ADR-050). Every path and version below can be overridden on
# the command line, e.g.
# `make engine ANDROID_HOME=/opt/android-sdk JAVA17_HOME=/opt/jdk17`.

SHELL := /bin/bash
.SHELLFLAGS := -eu -o pipefail -c
.DEFAULT_GOAL := help
.DELETE_ON_ERROR:
MAKEFLAGS += --no-builtin-rules

ROOT       := $(abspath $(dir $(lastword $(MAKEFILE_LIST))))
ENGINE_DIR := $(ROOT)/engine
TOOLS_BIN  := $(ROOT)/.tools/bin
GO         ?= go

# --- Android toolchain (versions pinned in ADR-017) -------------------------
ANDROID_HOME     ?= $(HOME)/Android/Sdk
NDK_VERSION      := 30.0.16248370
# Derived from NDK_VERSION on purpose: an ANDROID_NDK_HOME exported by the
# shell for another NDK must not silently change the build.
ANDROID_NDK_HOME := $(ANDROID_HOME)/ndk/$(NDK_VERSION)
NDK_HOST_TAG     := $(shell uname -s | tr '[:upper:]' '[:lower:]')-x86_64
READELF          := $(ANDROID_NDK_HOME)/toolchains/llvm/prebuilt/$(NDK_HOST_TAG)/bin/llvm-readelf

# gomobile runs javac; the build is pinned to JDK 17 even when the system JDK
# is newer. Lookup order: JAVA17_HOME, JAVA_HOME_17_X64 (actions/setup-java),
# ~/.local/jdks/jdk-17*, /usr/lib/jvm/*17*.
ifeq ($(strip $(JAVA17_HOME)),)
JAVA17_HOME := $(strip $(or \
  $(JAVA_HOME_17_X64), \
  $(shell ls -d $(HOME)/.local/jdks/jdk-17* 2>/dev/null | sort -V | tail -n 1), \
  $(shell ls -d /usr/lib/jvm/*-17* /usr/lib/jvm/*17-* 2>/dev/null | sort -V | tail -n 1)))
endif

# --- Engine build ------------------------------------------------------------
ENGINE_ANDROID_API := 29
ENGINE_TARGETS     := android/arm64,android/arm,android/amd64
ENGINE_ABIS        := arm64-v8a armeabi-v7a x86_64
# 16 KB alignment is required only for 64-bit ABIs (32-bit devices use 4 KB pages).
ENGINE_ABIS_64     := arm64-v8a x86_64
ENGINE_JAVAPKG     := dev.hopwatch.engine
ENGINE_AAR         := $(ROOT)/android/core/engine/libs/engine.aar
# 16 KB page alignment of the native libraries (Android 15+ devices).
ENGINE_CGO_LDFLAGS := -Wl,-z,max-page-size=16384
# gomobile records the absolute path of the engine module in the Go build info
# (`=> <dir> (devel)`), even with -trimpath; -ffile-prefix-map does not help
# (ADR-023). The engine is therefore bound from a copy in a neutral directory
# that contains neither $$HOME nor the user name.
# Scratch space lives on disk under SCRATCH_ROOT, not in /tmp: /tmp is a tmpfs
# on the development machine and parallel builds there ran out of RAM (exit
# 137). Every scratch directory is /var/tmp/hopwatch-*, mode 700, owned by us.
# Parallel worktrees each pass their own ENGINE_STAGE (M1 §6.1), e.g.
# ENGINE_STAGE=/var/tmp/hopwatch-build-p3/engine.
SCRATCH_ROOT       ?= /var/tmp
ENGINE_STAGE       ?= $(SCRATCH_ROOT)/hopwatch-build/engine
# gomobile and the go command keep their work directories in TMPDIR; it sits
# next to the stage, inside the same private parent.
ENGINE_STAGE_PARENT = $(patsubst %/,%,$(dir $(ENGINE_STAGE)))
ENGINE_TMP          = $(ENGINE_STAGE_PARENT)/tmp

# Non-standard Go packages linked into libgojni.so (ADR-047): the engine for
# every ABI of ENGINE_TARGETS plus the gomobile glue (bind/seq, imported by the
# code gobind generates). go list compiles nothing, so no NDK is needed.
comma              := ,
ENGINE_DEPS_FILE   := $(ENGINE_DIR)/linked-packages.txt
ENGINE_DEPS_ARCHES := $(subst android/,,$(subst $(comma), ,$(ENGINE_TARGETS)))
ENGINE_DEPS_PKGS   := ./mobile golang.org/x/mobile/bind/seq
ENGINE_DEPS_FORMAT := {{if not .Standard}}{{.ImportPath}} {{with .Module}}{{.Path}}@{{.Version}}{{end}}{{end}}
ENGINE_DEPS_LIST    = cd "$(ENGINE_DIR)" && for arch in $(ENGINE_DEPS_ARCHES); do \
                        GOOS=android GOARCH=$$arch CGO_ENABLED=1 \
                        $(GO) list -deps -f '$(ENGINE_DEPS_FORMAT)' $(ENGINE_DEPS_PKGS) || exit 1; \
                      done | LC_ALL=C sort -u

# --- Android build ------------------------------------------------------------
ANDROID_DIR := $(ROOT)/android
APK_DEBUG   := $(ANDROID_DIR)/app/build/outputs/apk/debug/app-debug.apk
# Unsigned on purpose (ADR-023): no signingConfig, the user signs it locally.
APK_RELEASE := $(ANDROID_DIR)/app/build/outputs/apk/release/app-release-unsigned.apk
ADB         ?= $(ANDROID_HOME)/platform-tools/adb
# Gradle runs on the same JDK 17 as CI (Temurin 17, ADR-017); the modules also
# declare jvmToolchain(17). ANDROID_HOME is passed explicitly so that no
# local.properties (which would hold a local path) is needed.
GRADLEW      = cd "$(ANDROID_DIR)" && JAVA_HOME="$(JAVA17_HOME)" ANDROID_HOME="$(ANDROID_HOME)" \
               ./gradlew --console=plain
GRADLE_FLAGS ?=

# The wrapper jar runs before Gradle verifies anything: check-wrapper compares
# it with the SHA-256 published by Gradle for GRADLE_VERSION (ADR-053),
# https://services.gradle.org/distributions/gradle-9.6.0-wrapper.jar.sha256
# (checked on 2026-11-29). It also requires gradle-wrapper.properties to name
# exactly the official distribution URL and its SHA-256, from
# https://services.gradle.org/distributions/gradle-9.6.0-bin.zip.sha256
# (checked on 2026-11-29), each on a single line. Updating Gradle means
# updating all three values here, after checking them on the Gradle site.
GRADLE_VERSION        := 9.6.0
GRADLE_WRAPPER_SHA256 := 497c8c2a7e5031f6aa847f88104aa80a93532ec32ee17bdb8d1d2f67a194a9c7
GRADLE_DIST_SHA256    := bbaeb2fef8710818cf0e261201dab964c572f92b942812df0c3620d62a529a01
GRADLE_DIST_URL_LINE  := distributionUrl=https\://services.gradle.org/distributions/gradle-$(GRADLE_VERSION)-bin.zip
GRADLE_DIST_SHA_LINE  := distributionSha256Sum=$(GRADLE_DIST_SHA256)
GRADLE_WRAPPER_JAR    := $(ANDROID_DIR)/gradle/wrapper/gradle-wrapper.jar
GRADLE_WRAPPER_PROPS  := $(ANDROID_DIR)/gradle/wrapper/gradle-wrapper.properties

# Artifacts scanned by check-paths: missing ones are skipped, except with
# CHECK_PATHS_STRICT=1 (make ci), where every one of them must exist.
PATH_CHECK_ARTIFACTS = $(sort $(ENGINE_AAR) $(APK_DEBUG) $(APK_RELEASE) \
                         $(wildcard $(ROOT)/android/app/build/outputs/apk/*/*.apk))

# Pinned linter for .github/workflows (not part of make ci).
ACTIONLINT_VERSION := v1.7.12

# Pinned shell linter (lint-scripts, not part of make ci): static linux x86_64
# build from the GitHub release; SHA-256 = the digest of the release asset.
SHELLCHECK_VERSION := v0.11.0
SHELLCHECK_SHA256  := 8c3be12b05d5c177a04c29e3c78ce89ac86f1595681cab149b65b97c4e227198
SHELL_SCRIPTS       = $(sort $(wildcard $(ROOT)/data/*.sh $(ROOT)/scripts/*.sh))

.PHONY: help
help: ## Show this help
	@awk 'BEGIN {FS = ":.*## "} /^[a-zA-Z0-9_-]+:.*## / {printf "  %-14s %s\n", $$1, $$2}' $(MAKEFILE_LIST)

.PHONY: engine-tools
engine-tools: ## Install gomobile and gobind (version from engine/go.mod) into .tools/bin
	cd "$(ENGINE_DIR)" && GOBIN="$(TOOLS_BIN)" $(GO) install \
	  golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind

.PHONY: test-engine
test-engine: ## gofmt, go mod tidy check, go vet, check-engine-deps and go test -race on the engine
	@cd "$(ENGINE_DIR)" && unformatted="$$(gofmt -l .)" && \
	  if [ -n "$$unformatted" ]; then echo "gofmt: files need formatting:" >&2; echo "$$unformatted" >&2; exit 1; fi
	cd "$(ENGINE_DIR)" && $(GO) mod tidy -diff
	cd "$(ENGINE_DIR)" && $(GO) vet ./...
	@$(MAKE) --no-print-directory check-engine-deps
	cd "$(ENGINE_DIR)" && $(GO) test -race ./...

.PHONY: check-engine-deps
check-engine-deps: ## Fail if engine/linked-packages.txt differs from the packages linked into the engine
	@tmp="$$(mktemp)"; trap 'rm -f "$$tmp"' EXIT; \
	( $(ENGINE_DEPS_LIST) ) > "$$tmp"; \
	test -s "$$tmp" || { echo "check-engine-deps: go list returned no package" >&2; exit 1; }; \
	if ! diff -u --label linked-packages.txt --label "go list -deps" \
	     <(grep -v '^#' "$(ENGINE_DEPS_FILE)") "$$tmp"; then \
	  echo "check-engine-deps: the packages linked into the engine changed (+ new, - removed)." >&2; \
	  echo "Check the licence of every new module in docs/DATA_SOURCES.md, then run" >&2; \
	  echo "'make engine-deps-update' and commit engine/linked-packages.txt (ADR-047)." >&2; \
	  exit 1; \
	fi; \
	echo "check-engine-deps: OK ($$(wc -l < "$$tmp") packages)"

.PHONY: engine-deps-update
engine-deps-update: ## Regenerate engine/linked-packages.txt (check new licences in docs/DATA_SOURCES.md first)
	@tmp="$$(mktemp)"; trap 'rm -f "$$tmp"' EXIT; \
	{ printf '# %s\n' \
	    "Non-standard Go packages linked into the engine (libgojni.so in engine.aar)" \
	    "for $(ENGINE_DEPS_ARCHES), with the gomobile glue. Generated by" \
	    "'make engine-deps-update'; 'make test-engine' fails when it is stale (ADR-047)." \
	    "Every new line requires a licence check in docs/DATA_SOURCES.md." \
	    "Format: <import path> <module>@<version> (the engine module has no version)."; \
	  ( $(ENGINE_DEPS_LIST) ); } > "$$tmp"; \
	install -m 644 "$$tmp" "$(ENGINE_DEPS_FILE)"; \
	echo "engine-deps-update: $(ENGINE_DEPS_FILE) ($$(grep -vc '^#' "$(ENGINE_DEPS_FILE)") packages)"

.PHONY: engine
engine: engine-tools check-ndk check-jdk17 ## Build android/core/engine/libs/engine.aar with gomobile bind
	@case "$(ENGINE_STAGE)" in "$(HOME)"*|*"$$(id -un)"*|/|"") \
	  echo "ENGINE_STAGE=$(ENGINE_STAGE) must not contain HOME or the user name" >&2; exit 1;; esac
	@mkdir -p "$(dir $(ENGINE_AAR))"
	@# The stage path is predictable: it must be ours and private, or another
	@# local user could swap the sources before gomobile bind runs.
	@parent="$(ENGINE_STAGE_PARENT)"; \
	mkdir -p -m 700 "$$parent"; \
	if [ "$$(stat -c %u "$$parent")" = "$$(id -u)" ]; then chmod 700 "$$parent"; fi; \
	if [ "$$(stat -c %u "$$parent")" != "$$(id -u)" ] || [ "$$(stat -c %a "$$parent")" != 700 ]; then \
	  echo "ENGINE_STAGE parent $$parent must be owned by $$(id -un) with mode 700" >&2; exit 1; \
	fi; \
	mkdir -p "$(ENGINE_STAGE)" "$(ENGINE_TMP)"
	rsync -a --delete "$(ENGINE_DIR)/" "$(ENGINE_STAGE)/"
	cd "$(ENGINE_STAGE)" && \
	  TMPDIR="$(ENGINE_TMP)" \
	  PATH="$(TOOLS_BIN):$(JAVA17_HOME)/bin:$$PATH" \
	  JAVA_HOME="$(JAVA17_HOME)" \
	  ANDROID_HOME="$(ANDROID_HOME)" \
	  ANDROID_NDK_HOME="$(ANDROID_NDK_HOME)" \
	  CGO_LDFLAGS="$(ENGINE_CGO_LDFLAGS)" \
	  gomobile bind -target=$(ENGINE_TARGETS) -androidapi $(ENGINE_ANDROID_API) \
	    -javapkg $(ENGINE_JAVAPKG) -trimpath -ldflags="-s -w" \
	    -o "$(ENGINE_AAR)" ./mobile

.PHONY: check-16k
check-16k: check-ndk ## Verify ABIs in engine.aar; 64-bit .so must have 16 KB aligned LOAD segments
	@test -f "$(ENGINE_AAR)" || { echo "check-16k: $(ENGINE_AAR) not found, run 'make engine'" >&2; exit 1; }
	@test -x "$(READELF)" || { echo "check-16k: llvm-readelf not found at $(READELF)" >&2; exit 1; }
	@tmp="$$(mktemp -d)"; trap 'rm -rf "$$tmp"' EXIT; \
	unzip -q "$(ENGINE_AAR)" 'jni/*' -d "$$tmp"; \
	status=0; \
	for abi in $(ENGINE_ABIS); do \
	  so="$$tmp/jni/$$abi/libgojni.so"; \
	  if [ ! -f "$$so" ]; then echo "FAIL $$abi: jni/$$abi/libgojni.so missing"; status=1; continue; fi; \
	  aligns="$$("$(READELF)" -lW "$$so" | awk '$$1 == "LOAD" {print $$NF}')"; \
	  if [ -z "$$aligns" ]; then echo "FAIL $$abi: no LOAD segments"; status=1; continue; fi; \
	  case " $(ENGINE_ABIS_64) " in *" $$abi "*) ;; \
	    *) echo "$$abi: 32-bit, 16 KB not required (LOAD Align $$(echo $$aligns | tr ' ' ','))"; continue;; esac; \
	  for a in $$aligns; do \
	    if [ "$$((a))" -lt 16384 ]; then echo "FAIL $$abi: LOAD segment aligned to $$a"; status=1; fi; \
	  done; \
	  echo "$$abi: LOAD Align $$(echo $$aligns | tr ' ' ',')"; \
	done; \
	for so in $$(cd "$$tmp" && find jni -name '*.so' | sort); do \
	  case " $(ENGINE_ABIS) " in *" $$(basename "$$(dirname "$$so")") "*) ;; *) echo "FAIL unexpected library $$so"; status=1;; esac; \
	done; \
	if [ "$$status" -ne 0 ]; then echo "check-16k: FAILED" >&2; exit 1; fi; \
	echo "check-16k: OK"

.PHONY: test-android
test-android: check-jdk17 check-aar check-wrapper ## Kotlin unit tests, Android lint and ktlint
	$(GRADLEW) $(GRADLE_FLAGS) testDebugUnitTest lint ktlintCheck

# Room rewrites android/core/data/schemas/ when an entity changes: the build
# must leave it as committed (or staged), so the schema of every released
# version stays versioned for the migration tests (ADR-044). Run after a build.
.PHONY: check-schemas
check-schemas: ## Room schemas regenerated by the build are committed (or staged)
	@cd "$(ROOT)" && dir=android/core/data/schemas; \
	untracked="$$(git ls-files --others --exclude-standard -- "$$dir")"; \
	if ! git diff --quiet -- "$$dir" || [ -n "$$untracked" ]; then \
	  git status --short -- "$$dir" >&2; \
	  echo "check-schemas: the build changed $$dir: commit the exported schema with the entities (ADR-044)" >&2; exit 1; \
	fi; \
	git ls-files --error-unmatch "$$dir/dev.hopwatch.core.data.db.HopDatabase/1.json" >/dev/null; \
	echo "check-schemas: OK"

.PHONY: apk
apk: engine check-wrapper ## Build the engine, then the debug APK (android/app/build/outputs/apk/debug/)
	$(GRADLEW) $(GRADLE_FLAGS) :app:assembleDebug
	@echo "apk: $(APK_DEBUG)"

.PHONY: apk-release
apk-release: engine check-wrapper ## Build the engine, then the unsigned release APK (no signingConfig, minify off; ADR-023)
	$(GRADLEW) $(GRADLE_FLAGS) :app:assembleRelease
	@test -f "$(APK_RELEASE)" || { echo "apk-release: $(APK_RELEASE) not found" >&2; exit 1; }
	@# AGP names the output *-unsigned.apk only without a signingConfig; also
	@# reject a v1 (META-INF) or v2+ (APK Signing Block) signature.
	@entries="$$(unzip -Z1 "$(APK_RELEASE)")"; \
	if grep -E -q '^META-INF/[^/]+\.(SF|RSA|DSA|EC)$$' <<<"$$entries" || \
	   LC_ALL=C grep -a -q -F 'APK Sig Block 42' "$(APK_RELEASE)"; then \
	  echo "apk-release: $(APK_RELEASE) is signed; release builds must stay unsigned (ADR-023)" >&2; exit 1; \
	fi
	@echo "apk-release: $(APK_RELEASE) (unsigned, $$(du -h "$(APK_RELEASE)" | cut -f1))"
	@# Ties the artifact to this build log (compare before signing, see M0 §13).
	@echo "apk-release: sha256 $$(sha256sum "$(APK_RELEASE)" | cut -d' ' -f1)"

# Dependency checksums are regenerated from an empty Gradle home, so that every
# artifact is downloaded and recorded (M1 §6.1: only on main, in a commit of
# its own). One at a time: the fixed name doubles as a lock, and the directory
# (≈ 1.4 GB) is removed as soon as Gradle exits. Parallel worktrees never use
# this target; they share the normal Gradle home of the user.
GRADLE_SCRATCH_HOME ?= $(SCRATCH_ROOT)/hopwatch-gradle-home
CHECKSUM_TASKS      := help testDebugUnitTest lint ktlintCheck assembleDebug assembleRelease assembleDebugAndroidTest

.PHONY: deps-checksums
deps-checksums: check-jdk17 check-aar ## Regenerate android/gradle/verification-metadata.xml from an empty Gradle home in /var/tmp
	@home="$(GRADLE_SCRATCH_HOME)"; \
	case "$$home" in "$(HOME)"*|*"$$(id -un)"*|/|"") \
	  echo "GRADLE_SCRATCH_HOME=$$home must not contain HOME or the user name" >&2; exit 1;; esac; \
	if ! mkdir -m 700 "$$home" 2>/dev/null; then \
	  echo "deps-checksums: $$home already exists: another regeneration is running," >&2; \
	  echo "or a previous one was interrupted (check, then remove it)" >&2; exit 1; \
	fi; \
	trap 'rm -rf "$$home"' EXIT; \
	cd "$(ANDROID_DIR)" && GRADLE_USER_HOME="$$home" JAVA_HOME="$(JAVA17_HOME)" ANDROID_HOME="$(ANDROID_HOME)" \
	  ./gradlew --console=plain --no-daemon --write-verification-metadata sha256 \
	    --no-configuration-cache --rerun-tasks $(CHECKSUM_TASKS)

.PHONY: install
install: ## Install the debug APK with adb (set ANDROID_SERIAL to pick a device)
	@test -f "$(APK_DEBUG)" || { echo "install: $(APK_DEBUG) not found, run 'make apk'" >&2; exit 1; }
	"$(ADB)" install -r "$(APK_DEBUG)"

.PHONY: check-paths
check-paths: ## Scan engine.aar and APKs for $$HOME / user name (warning for debug, error for release)
	"$(ROOT)/scripts/check-paths.sh" $(if $(filter 1,$(CHECK_PATHS_STRICT)),--strict) $(PATH_CHECK_ARTIFACTS)

.PHONY: check-wrapper
check-wrapper: ## Verify android/gradle/wrapper/gradle-wrapper.jar against the SHA-256 pinned here (ADR-053)
	@test -f "$(GRADLE_WRAPPER_JAR)" || { echo "check-wrapper: $(GRADLE_WRAPPER_JAR) not found" >&2; exit 1; }
	@if ! echo "$(GRADLE_WRAPPER_SHA256)  $(GRADLE_WRAPPER_JAR)" | sha256sum -c --status --strict -; then \
	  echo "check-wrapper: $(GRADLE_WRAPPER_JAR) has SHA-256 $$(sha256sum "$(GRADLE_WRAPPER_JAR)" | cut -d ' ' -f 1)," >&2; \
	  echo "expected $(GRADLE_WRAPPER_SHA256) (Gradle $(GRADLE_VERSION)): do not run ./gradlew (ADR-053)" >&2; \
	  exit 1; \
	fi
	@# Whole lines, one of each: java.util.Properties keeps the last of
	@# duplicated keys, so a second distributionUrl= line would win.
	@props="$(GRADLE_WRAPPER_PROPS)"; \
	test -f "$$props" || { echo "check-wrapper: $$props not found" >&2; exit 1; }; \
	if [ "$$(grep -c '^[[:space:]]*distributionUrl[[:space:]]*[=:]' "$$props")" != 1 ] || \
	   [ "$$(grep -c '^[[:space:]]*distributionSha256Sum[[:space:]]*[=:]' "$$props")" != 1 ] || \
	   ! grep -q -x -F -e '$(GRADLE_DIST_URL_LINE)' "$$props" || \
	   ! grep -q -x -F -e '$(GRADLE_DIST_SHA_LINE)' "$$props"; then \
	  echo "check-wrapper: $$props must contain exactly these lines, once each:" >&2; \
	  echo "  $(GRADLE_DIST_URL_LINE)" >&2; \
	  echo "  $(GRADLE_DIST_SHA_LINE)" >&2; \
	  echo "update GRADLE_VERSION, GRADLE_WRAPPER_SHA256 and GRADLE_DIST_SHA256 together with the wrapper (ADR-053)" >&2; \
	  exit 1; \
	fi
	@echo "check-wrapper: OK (gradle-wrapper.jar and distribution of Gradle $(GRADLE_VERSION))"

.PHONY: test-scripts
test-scripts: ## Self-tests of scripts/check-paths.sh (synthetic archives) and of check-wrapper (altered jar)
	"$(ROOT)/scripts/test-check-paths.sh"
	@tmp="$$(mktemp -d)"; trap 'rm -rf "$$tmp"' EXIT; \
	cp "$(GRADLE_WRAPPER_JAR)" "$$tmp/gradle-wrapper.jar"; printf '\0' >>"$$tmp/gradle-wrapper.jar"; \
	if $(MAKE) --no-print-directory check-wrapper GRADLE_WRAPPER_JAR="$$tmp/gradle-wrapper.jar" >"$$tmp/out" 2>&1; then \
	  echo "test-scripts: check-wrapper accepted an altered gradle-wrapper.jar" >&2; exit 1; \
	fi; \
	grep -q -F 'do not run ./gradlew' "$$tmp/out" || { cat "$$tmp/out" >&2; echo "test-scripts: unexpected check-wrapper output" >&2; exit 1; }; \
	if $(MAKE) --no-print-directory check-wrapper GRADLE_WRAPPER_JAR="$$tmp/missing.jar" >/dev/null 2>&1; then \
	  echo "test-scripts: check-wrapper accepted a missing gradle-wrapper.jar" >&2; exit 1; \
	fi; \
	bad_props() { \
	  if $(MAKE) --no-print-directory check-wrapper GRADLE_WRAPPER_PROPS="$$tmp/gradle-wrapper.properties" >"$$tmp/out" 2>&1; then \
	    echo "test-scripts: check-wrapper accepted $$1" >&2; exit 1; \
	  fi; \
	  grep -q -F 'must contain exactly these lines' "$$tmp/out" || { cat "$$tmp/out" >&2; echo "test-scripts: unexpected check-wrapper output for $$1" >&2; exit 1; }; \
	}; \
	sed 's/gradle-$(GRADLE_VERSION)-bin/gradle-0.0-bin/' "$(GRADLE_WRAPPER_PROPS)" >"$$tmp/gradle-wrapper.properties"; \
	bad_props "a wrapper for another Gradle version"; \
	sed 's#services\.gradle\.org/distributions/#example.org/services.gradle.org/distributions/#' "$(GRADLE_WRAPPER_PROPS)" >"$$tmp/gradle-wrapper.properties"; \
	bad_props "another host serving the same file name"; \
	sed 's/^distributionSha256Sum=.*/distributionSha256Sum=0000000000000000000000000000000000000000000000000000000000000000/' "$(GRADLE_WRAPPER_PROPS)" >"$$tmp/gradle-wrapper.properties"; \
	bad_props "a wrong distributionSha256Sum"; \
	grep -v '^distributionSha256Sum=' "$(GRADLE_WRAPPER_PROPS)" >"$$tmp/gradle-wrapper.properties"; \
	bad_props "no distributionSha256Sum"; \
	{ cat "$(GRADLE_WRAPPER_PROPS)"; echo 'distributionUrl=https\://example.org/gradle-$(GRADLE_VERSION)-bin.zip'; } >"$$tmp/gradle-wrapper.properties"; \
	bad_props "a second distributionUrl line"; \
	echo "test-scripts: check-wrapper rejects an altered or missing jar and 5 wrong gradle-wrapper.properties"

.PHONY: geodata
geodata: ## Install the datasets of data/geodata.lock into the app assets (cache, mirror, origin; SHA-256 verified)
	"$(ROOT)/data/fetch-geodata.sh"

.PHONY: geodata-update
geodata-update: ## Move the DB-IP entries of data/geodata.lock to MONTH=YYYY-MM (asks before rewriting)
	@test -n "$(MONTH)" || { echo "usage: make geodata-update MONTH=YYYY-MM" >&2; exit 2; }
	"$(ROOT)/data/fetch-geodata.sh" update "$(MONTH)"

.PHONY: geodata-check
geodata-check: ## Monthly check of data/geodata.lock: DB-IP month = current month, HEAD on every URL (ADR-050)
	"$(ROOT)/data/check-geodata-age.sh"

.PHONY: test-geodata
test-geodata: ## Offline self-test of data/fetch-geodata.sh and data/check-geodata-age.sh (local HTTP server)
	"$(ROOT)/data/test-fetch.sh"

# Pinned shellcheck in .tools/bin, shared by lint-scripts and lint-workflows.
.PHONY: shellcheck-tool
shellcheck-tool:
	@if ! "$(TOOLS_BIN)/shellcheck" --version 2>/dev/null | grep -q -x -F 'version: $(SHELLCHECK_VERSION:v%=%)'; then \
	  tmp="$$(mktemp -d)"; trap 'rm -rf "$$tmp"' EXIT; \
	  curl -q -fsSL --proto =https --proto-redir =https -o "$$tmp/shellcheck.tar.xz" \
	    "https://github.com/koalaman/shellcheck/releases/download/$(SHELLCHECK_VERSION)/shellcheck-$(SHELLCHECK_VERSION).linux.x86_64.tar.xz"; \
	  echo "$(SHELLCHECK_SHA256)  $$tmp/shellcheck.tar.xz" | sha256sum -c --quiet --strict -; \
	  tar -xJf "$$tmp/shellcheck.tar.xz" -C "$$tmp"; \
	  mkdir -p "$(TOOLS_BIN)"; install -m 755 "$$tmp/shellcheck-$(SHELLCHECK_VERSION)/shellcheck" "$(TOOLS_BIN)/shellcheck"; \
	fi

.PHONY: lint-scripts
lint-scripts: shellcheck-tool ## shellcheck on data/*.sh and scripts/*.sh (pinned, installed into .tools/bin)
	"$(TOOLS_BIN)/shellcheck" $(SHELL_SCRIPTS)

# actionlint runs the pinned shellcheck on every `run:` block, so the inline
# publishing step of the geodata-mirror job is linted too (M1 §P11).
.PHONY: lint-workflows
lint-workflows: shellcheck-tool ## actionlint on .github/workflows, with shellcheck on run: blocks (pinned, in .tools/bin)
	@if ! "$(TOOLS_BIN)/actionlint" -version 2>/dev/null | head -n 1 | grep -q -x -F '$(ACTIONLINT_VERSION)'; then \
	  GOBIN="$(TOOLS_BIN)" $(GO) install github.com/rhysd/actionlint/cmd/actionlint@$(ACTIONLINT_VERSION); \
	fi
	cd "$(ROOT)" && "$(TOOLS_BIN)/actionlint" -shellcheck="$(TOOLS_BIN)/shellcheck"

# Same steps locally and in CI (ADR-016, ADR-020). check-paths runs last, in
# strict mode, over engine.aar and both APKs.
# check-wrapper runs before anything starts ./gradlew. test-geodata is offline
# (local server, synthetic files); geodata then installs the real datasets
# (cache, mirror, DB-IP; SHA-256 of the lock), so that both APKs ship them
# (ADR-048). It runs early: an expired lock fails in seconds, not after the build.
CI_STEPS := test-scripts check-wrapper test-geodata geodata test-engine engine check-16k test-android check-schemas apk apk-release

.PHONY: ci
ci: ## Everything CI runs; path leaks are errors here
	@echo "ci: ANDROID_HOME=$(ANDROID_HOME) NDK=$(NDK_VERSION) JAVA17_HOME=$(JAVA17_HOME) $$($(GO) version)"
	@for step in $(CI_STEPS); do $(MAKE) --no-print-directory $$step || exit 1; done
	@$(MAKE) --no-print-directory check-paths CHECK_PATHS_STRICT=1

# --- Toolchain checks ----------------------------------------------------------

.PHONY: check-ndk
check-ndk:
	@props="$(ANDROID_NDK_HOME)/source.properties"; \
	if [ ! -f "$$props" ]; then \
	  echo "NDK $(NDK_VERSION) not found in $(ANDROID_NDK_HOME)." >&2; \
	  echo "Install it with: sdkmanager 'ndk;$(NDK_VERSION)' (or set ANDROID_HOME)" >&2; exit 1; \
	fi; \
	rev="$$(sed -n 's/^Pkg.Revision *= *//p' "$$props" | tr -d '\r')"; \
	if [ "$$rev" != "$(NDK_VERSION)" ]; then \
	  echo "NDK in $(ANDROID_NDK_HOME) is $$rev, expected $(NDK_VERSION)" >&2; exit 1; \
	fi
	@test -d "$(ANDROID_HOME)/platforms" || { echo "No SDK platform in $(ANDROID_HOME)/platforms" >&2; exit 1; }

.PHONY: check-jdk17
check-jdk17:
	@if [ -z "$(JAVA17_HOME)" ] || [ ! -x "$(JAVA17_HOME)/bin/javac" ]; then \
	  echo "JDK 17 not found: set JAVA17_HOME to a JDK 17 installation" >&2; exit 1; \
	fi; \
	v="$$("$(JAVA17_HOME)/bin/javac" -version 2>&1)"; \
	case "$$v" in "javac 17"|"javac 17."*) ;; \
	  *) echo "JAVA17_HOME=$(JAVA17_HOME) is not a JDK 17 ($$v)" >&2; exit 1;; \
	esac

.PHONY: check-aar
check-aar:
	@test -f "$(ENGINE_AAR)" || { echo "$(ENGINE_AAR) not found, run 'make engine'" >&2; exit 1; }
