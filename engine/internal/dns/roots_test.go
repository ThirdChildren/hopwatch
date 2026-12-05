// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"encoding/pem"
	"go/ast"
	"go/parser"
	"go/token"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/ThirdChildren/hopwatch/engine/internal/testutil/dotfake"
)

// writeCA writes a CA certificate as Android stores it: a text dump, then
// the PEM block.
func writeCA(t *testing.T, dir, name string) {
	t.Helper()
	ca, err := dotfake.NewCA(name)
	if err != nil {
		t.Fatal(err)
	}
	b := []byte("Certificate:\n    Data:\n        Subject: CN=" + name + "\n")
	b = append(b, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: ca.Cert.Raw})...)
	if err := os.WriteFile(filepath.Join(dir, name+".0"), b, 0o600); err != nil {
		t.Fatal(err)
	}
}

func TestLoadRoots(t *testing.T) {
	apex, system, empty := t.TempDir(), t.TempDir(), t.TempDir()
	writeCA(t, apex, "a1")
	writeCA(t, apex, "a2")
	writeCA(t, system, "s1")
	// Junk, oversized files and directories are skipped.
	if err := os.WriteFile(filepath.Join(apex, "junk.0"), []byte("not a certificate"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(apex, "huge.0"), make([]byte, maxCAFileSize+1), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(filepath.Join(apex, "sub"), 0o700); err != nil {
		t.Fatal(err)
	}
	// The APEX directory wins: the two are never merged.
	if n := loadRoots([]string{apex, system}, "").Len(); n != 2 {
		t.Errorf("apex + system: %d certificates, want the 2 of the apex", n)
	}
	// An empty or missing APEX directory falls back to the system one.
	if n := loadRoots([]string{empty, system}, "").Len(); n != 1 {
		t.Errorf("empty apex: %d certificates, want 1", n)
	}
	if n := loadRoots([]string{filepath.Join(empty, "missing"), system}, "").Len(); n != 1 {
		t.Errorf("missing apex: %d certificates, want 1", n)
	}
	// Nothing readable: an empty store (DoT then fails with tls_verify).
	if n := loadRoots([]string{empty}, "").Len(); n != 0 {
		t.Errorf("no certificate: %d", n)
	}
	var nilStore *RootStore
	if nilStore.Len() != 0 {
		t.Error("nil store not empty")
	}
}

// TestLoadRootsRemoved: a system CA disabled by the user (a file of the
// same name in cacerts-removed) is left out; an unreadable or missing
// cacerts-removed directory is ignored.
func TestLoadRootsRemoved(t *testing.T) {
	apex, system, removed := t.TempDir(), t.TempDir(), t.TempDir()
	writeCA(t, apex, "a1")
	writeCA(t, apex, "a2")
	writeCA(t, system, "a1")
	writeCA(t, removed, "a1") // Android keeps a copy of the disabled CA
	if n := loadRoots([]string{apex, system}, removed).Len(); n != 1 {
		t.Errorf("one of two disabled: %d certificates, want 1", n)
	}
	// Only disabled CAs in the APEX: the system directory is filtered too.
	writeCA(t, removed, "a2")
	if n := loadRoots([]string{apex, system}, removed).Len(); n != 0 {
		t.Errorf("all disabled: %d certificates, want 0", n)
	}
	if n := loadRoots([]string{apex}, filepath.Join(removed, "missing")).Len(); n != 2 {
		t.Errorf("missing cacerts-removed: %d certificates, want 2", n)
	}
	if os.Getuid() != 0 {
		locked := t.TempDir()
		writeCA(t, locked, "a1")
		if err := os.Chmod(locked, 0); err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = os.Chmod(locked, 0o700) })
		if n := loadRoots([]string{apex}, locked).Len(); n != 2 {
			t.Errorf("unreadable cacerts-removed: %d certificates, want 2", n)
		}
	}
}

func TestRemovedCADir(t *testing.T) {
	for uid, want := range map[int]string{
		10123:   "/data/misc/user/0/cacerts-removed",
		1010123: "/data/misc/user/10/cacerts-removed",
		99999:   "/data/misc/user/0/cacerts-removed",
		100000:  "/data/misc/user/1/cacerts-removed",
	} {
		if got := removedCADir(uid); got != want {
			t.Errorf("uid %d: %s, want %s", uid, got, want)
		}
	}
}

func TestSystemCADirs(t *testing.T) {
	want := []string{"/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts"}
	if len(systemCADirs) != 2 || systemCADirs[0] != want[0] || systemCADirs[1] != want[1] {
		t.Errorf("systemCADirs = %v", systemCADirs)
	}
	for _, d := range systemCADirs {
		if strings.Contains(d, "/data/") || strings.Contains(d, "cacerts-added") {
			t.Errorf("%s: user CAs must never be read", d)
		}
	}
}

// forbiddenTLSFields are the crypto/tls fields that can turn the
// verification of the certificate off or replace it (ADR-051 point 2),
// or resume a session, which would link the networks of the phone
// (ADR-079).
var forbiddenTLSFields = map[string]bool{
	"InsecureSkipVerify":    true,
	"VerifyPeerCertificate": true,
	"VerifyConnection":      true,
	"ClientSessionCache":    true,
}

// TestNoVerificationBypass: no production file of the engine module (any
// package, internal/upstream included) names a field that could skip or
// replace the verification of a TLS certificate, or resume a TLS session.
// The counter-proof in testdata/tlsguard must be caught.
func TestNoVerificationBypass(t *testing.T) {
	root, err := filepath.Abs(filepath.Join("..", ".."))
	if err != nil {
		t.Fatal(err)
	}
	files := 0
	err = filepath.WalkDir(root, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if d.IsDir() {
			if n := d.Name(); n == "testdata" || strings.HasPrefix(n, ".") {
				return filepath.SkipDir
			}
			return nil
		}
		if !strings.HasSuffix(path, ".go") || strings.HasSuffix(path, "_test.go") {
			return nil
		}
		files++
		for _, v := range bypasses(t, path) {
			t.Errorf("%s: %s", path, v)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if files < 20 {
		t.Fatalf("scanned only %d files", files)
	}
	if got := bypasses(t, filepath.Join("testdata", "tlsguard", "insecure.go")); len(got) != 4 {
		t.Errorf("counter-proof: %d findings, want 4: %v", len(got), got)
	}
}

func bypasses(t *testing.T, path string) []string {
	t.Helper()
	f, err := parser.ParseFile(token.NewFileSet(), path, nil, parser.SkipObjectResolution)
	if err != nil {
		t.Fatal(err)
	}
	var out []string
	ast.Inspect(f, func(n ast.Node) bool {
		if id, ok := n.(*ast.Ident); ok && forbiddenTLSFields[id.Name] {
			out = append(out, id.Name)
		}
		return true
	})
	return out
}
