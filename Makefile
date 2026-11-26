# SPDX-License-Identifier: GPL-3.0-or-later
#
# HopWatch build entry points. CI runs these targets and nothing else
# (ADR-016). Every path and version below can be overridden on the command
# line, e.g. `make engine ANDROID_HOME=/opt/android-sdk JAVA17_HOME=/opt/jdk17`.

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
ENGINE_TARGETS     := android/arm64,android/amd64
ENGINE_ABIS        := arm64-v8a x86_64
ENGINE_JAVAPKG     := dev.hopwatch.engine
ENGINE_AAR         := $(ROOT)/android/core/engine/libs/engine.aar
# 16 KB page alignment of the native libraries (Android 15+ devices).
ENGINE_CGO_LDFLAGS := -Wl,-z,max-page-size=16384

.PHONY: help
help: ## Show this help
	@awk 'BEGIN {FS = ":.*## "} /^[a-zA-Z0-9_-]+:.*## / {printf "  %-14s %s\n", $$1, $$2}' $(MAKEFILE_LIST)

.PHONY: engine-tools
engine-tools: ## Install gomobile and gobind (version from engine/go.mod) into .tools/bin
	cd "$(ENGINE_DIR)" && GOBIN="$(TOOLS_BIN)" $(GO) install \
	  golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind

.PHONY: test-engine
test-engine: ## gofmt, go mod tidy check, go vet and go test -race on the engine
	@cd "$(ENGINE_DIR)" && unformatted="$$(gofmt -l .)" && \
	  if [ -n "$$unformatted" ]; then echo "gofmt: files need formatting:" >&2; echo "$$unformatted" >&2; exit 1; fi
	cd "$(ENGINE_DIR)" && $(GO) mod tidy -diff
	cd "$(ENGINE_DIR)" && $(GO) vet ./...
	cd "$(ENGINE_DIR)" && $(GO) test -race ./...

.PHONY: engine
engine: engine-tools check-ndk check-jdk17 ## Build android/core/engine/libs/engine.aar with gomobile bind
	@mkdir -p "$(dir $(ENGINE_AAR))"
	cd "$(ENGINE_DIR)" && \
	  PATH="$(TOOLS_BIN):$(JAVA17_HOME)/bin:$$PATH" \
	  JAVA_HOME="$(JAVA17_HOME)" \
	  ANDROID_HOME="$(ANDROID_HOME)" \
	  ANDROID_NDK_HOME="$(ANDROID_NDK_HOME)" \
	  CGO_LDFLAGS="$(ENGINE_CGO_LDFLAGS)" \
	  gomobile bind -target=$(ENGINE_TARGETS) -androidapi $(ENGINE_ANDROID_API) \
	    -javapkg $(ENGINE_JAVAPKG) -trimpath -ldflags="-s -w" \
	    -o "$(ENGINE_AAR)" ./mobile

.PHONY: check-16k
check-16k: check-ndk ## Verify that every .so in engine.aar has 16 KB aligned LOAD segments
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
