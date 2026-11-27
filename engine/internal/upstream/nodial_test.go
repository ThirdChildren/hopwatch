// SPDX-License-Identifier: GPL-3.0-or-later

package upstream

import (
	"go/ast"
	"go/parser"
	"go/token"
	"io/fs"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

// forbidden lists, per import path, the identifiers that create sockets,
// resolve names or otherwise open connections. Outside this package they
// would bypass Protect and loop back into the VPN (ADR-014).
var forbidden = map[string]map[string]bool{
	"net": set("Dial", "DialTimeout", "DialTCP", "DialUDP", "DialIP", "DialUnix",
		"Dialer", "Listen", "ListenConfig", "ListenPacket", "ListenTCP", "ListenUDP",
		"ListenIP", "ListenMulticastUDP", "ListenUnix", "ListenUnixgram",
		"FileConn", "FilePacketConn", "FileListener",
		"Resolver", "DefaultResolver", "LookupAddr", "LookupCNAME", "LookupHost",
		"LookupIP", "LookupMX", "LookupNS", "LookupPort", "LookupSRV", "LookupTXT"),
	"syscall":               set("Socket", "Connect", "Sendto", "Sendmsg", "Socketpair"),
	"golang.org/x/sys/unix": set("Socket", "Connect", "Sendto", "Sendmsg", "SendmsgN", "Socketpair"),
}

// forbiddenImports may not be imported at all outside this package.
var forbiddenImports = set("net/http", "net/rpc", "net/smtp")

// allowedDirs may use the identifiers above: this package (the single dial
// point) and the test-only helpers, which must never be imported by
// production code (checked below).
var allowedDirs = []string{"internal/upstream", "internal/testutil"}

const testutilImport = "github.com/ThirdChildren/hopwatch/engine/internal/testutil"

func set(names ...string) map[string]bool {
	m := make(map[string]bool, len(names))
	for _, n := range names {
		m[n] = true
	}
	return m
}

// TestNoDialOutsideUpstream scans every non-test Go file of the engine
// module and fails on any socket-creating call outside internal/upstream.
func TestNoDialOutsideUpstream(t *testing.T) {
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
			if name := d.Name(); name == "testdata" || strings.HasPrefix(name, ".") {
				return filepath.SkipDir
			}
			return nil
		}
		if !strings.HasSuffix(path, ".go") || strings.HasSuffix(path, "_test.go") {
			return nil
		}
		rel, _ := filepath.Rel(root, path)
		rel = filepath.ToSlash(rel)
		files++
		checkFile(t, path, rel)
		return nil
	})
	if err != nil {
		t.Fatalf("walk: %v", err)
	}
	if files < 5 {
		t.Fatalf("scanned only %d files from %s: wrong root?", files, root)
	}
}

func checkFile(t *testing.T, path, rel string) {
	t.Helper()
	allowed := false
	for _, dir := range allowedDirs {
		if strings.HasPrefix(rel, dir+"/") {
			allowed = true
		}
	}
	f, err := parser.ParseFile(token.NewFileSet(), path, nil, parser.SkipObjectResolution)
	if err != nil {
		t.Errorf("%s: %v", rel, err)
		return
	}
	names := map[string]string{} // local name -> import path
	for _, imp := range f.Imports {
		p, _ := strconv.Unquote(imp.Path.Value)
		if strings.HasPrefix(p, testutilImport) && !strings.HasPrefix(rel, "internal/testutil/") {
			t.Errorf("%s: production code imports the test-only package %s", rel, p)
		}
		if forbiddenImports[p] && !allowed {
			t.Errorf("%s: imports %s, which opens connections outside internal/upstream", rel, p)
		}
		if _, ok := forbidden[p]; !ok {
			continue
		}
		local := p[strings.LastIndex(p, "/")+1:]
		if imp.Name != nil {
			local = imp.Name.Name
		}
		names[local] = p
	}
	if allowed || len(names) == 0 {
		return
	}
	ast.Inspect(f, func(n ast.Node) bool {
		sel, ok := n.(*ast.SelectorExpr)
		if !ok {
			return true
		}
		id, ok := sel.X.(*ast.Ident)
		if !ok {
			return true
		}
		if p, ok := names[id.Name]; ok && forbidden[p][sel.Sel.Name] {
			t.Errorf("%s: %s.%s creates a socket outside internal/upstream (use upstream.Dialer)", rel, id.Name, sel.Sel.Name)
		}
		return true
	})
}
