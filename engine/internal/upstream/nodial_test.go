// SPDX-License-Identifier: GPL-3.0-or-later

package upstream

import (
	"fmt"
	"go/ast"
	"go/parser"
	"go/token"
	"io/fs"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"
)

// The guard (ADR-028, extended by ADR-047): outside internal/upstream (the
// single dial point) and internal/testutil (test-only helpers), production
// code of the engine module must not create sockets, resolve names, send
// on sockets it did not get from upstream.Dialer, or hide such code from
// this scan. Every socket created elsewhere would bypass Protect and loop
// back into the VPN (ADR-014), or leave the phone outside the upstream
// tunnel. Every rule has a counter-proof in testdata/nodial (see
// TestGuardCounterProofs).

// forbidden lists, per import path, the identifiers that create sockets,
// resolve names, send on raw sockets or start processes.
var forbidden = map[string]map[string]bool{
	"net": set("Dial", "DialTimeout", "DialTCP", "DialUDP", "DialIP", "DialUnix",
		"Dialer", "Listen", "ListenConfig", "ListenPacket", "ListenTCP", "ListenUDP",
		"ListenIP", "ListenMulticastUDP", "ListenUnix", "ListenUnixgram",
		"FileConn", "FilePacketConn", "FileListener",
		"Resolver", "DefaultResolver", "LookupAddr", "LookupCNAME", "LookupHost",
		"LookupIP", "LookupMX", "LookupNS", "LookupPort", "LookupSRV", "LookupTXT",
		"ResolveTCPAddr", "ResolveUDPAddr", "ResolveIPAddr", "ResolveUnixAddr"),
	"crypto/tls": set("Dial", "DialWithDialer", "Dialer"),
	// textproto.Dial calls net.Dial.
	"net/textproto": set("Dial"),
	"syscall": set("Socket", "Connect", "Sendto", "Sendmsg", "SendmsgN", "Socketpair",
		"ForkExec", "StartProcess", "Exec"),
	"golang.org/x/sys/unix": set("Socket", "Connect", "Sendto", "Sendmsg", "SendmsgN",
		"Socketpair", "Sendmmsg", "SendmsgBuffers", "Exec"),
	// A child process (e.g. toybox nc) would not be protected either.
	"os": set("StartProcess"),
}

// dotImportForbidden may not be dot-imported: their identifiers would no
// longer be qualified and the selector rules above would not see them.
var dotImportForbidden = set("net", "syscall", "golang.org/x/sys/unix", "crypto/tls",
	"net/textproto", "os")

// syscallPkgs export the raw system call entry points; syscallFuncs are
// those entry points. Their first argument (the system call number) must
// be a named SYS_ constant of syscall or unix that is not in
// forbiddenSysNums: a literal, a variable or any other expression cannot
// be verified and is rejected, as is any use other than a direct call.
var (
	syscallPkgs  = set("syscall", "golang.org/x/sys/unix")
	syscallFuncs = set("Syscall", "Syscall6", "Syscall9", "RawSyscall", "RawSyscall6",
		"SyscallNoError", "RawSyscallNoError", "AllThreadsSyscall", "AllThreadsSyscall6")
	forbiddenSysNums = set("SYS_SOCKET", "SYS_SOCKETPAIR", "SYS_CONNECT", "SYS_SENDTO",
		"SYS_SENDMSG", "SYS_SENDMMSG",
		// socketcall multiplexes socket, connect and send* on 32-bit
		// kernels; io_uring can issue socket and connect operations.
		"SYS_SOCKETCALL", "SYS_IO_URING_SETUP")
)

// forbiddenImport reports why the import path p may not be imported.
func forbiddenImport(p string) string {
	under := func(prefix string) bool { return p == prefix || strings.HasPrefix(p, prefix+"/") }
	switch {
	case p == "C":
		return "cgo (C code can open sockets unseen)"
	case under("net/http"), under("net/rpc"), under("net/smtp"), p == "log/syslog":
		return "opens connections"
	case strings.HasPrefix(p, "golang.org/x/net/") && p != "golang.org/x/net/dns/dnsmessage":
		return "golang.org/x/net opens connections (only dns/dnsmessage, a pure parser, is allowed)"
	case p == "os/exec", p == "plugin":
		return "runs code outside this scan"
	}
	return ""
}

// nonGoSources are files the go tool compiles or links into a package
// besides Go files: assembly can issue system calls directly, C needs cgo
// (rejected anyway), object files are linked as they are.
var nonGoSources = set(".s", ".S", ".sx", ".c", ".cc", ".cpp", ".cxx", ".h", ".hh",
	".hpp", ".hxx", ".m", ".f", ".F", ".for", ".f90", ".syso", ".swig", ".swigcxx")

// allowedDirs may use everything above: this package (the single dial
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

func inAllowedDir(rel string) bool {
	return slices.ContainsFunc(allowedDirs, func(dir string) bool { return strings.HasPrefix(rel, dir+"/") })
}

// TestNoDialOutsideUpstream scans every non-test file of the engine module
// and fails on any violation of the guard.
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
		rel, _ := filepath.Rel(root, path)
		rel = filepath.ToSlash(rel)
		if v := checkName(rel); v != "" {
			t.Error(v)
		}
		if !strings.HasSuffix(path, ".go") || strings.HasSuffix(path, "_test.go") {
			return nil
		}
		files++
		vs, err := scanFile(path, rel)
		if err != nil {
			t.Error(err)
		}
		for _, v := range vs {
			t.Error(v)
		}
		return nil
	})
	if err != nil {
		t.Fatalf("walk: %v", err)
	}
	if files < 5 {
		t.Fatalf("scanned only %d files from %s: wrong root?", files, root)
	}
}

// checkName rejects non-Go sources outside the allowed directories.
func checkName(rel string) string {
	if !nonGoSources[filepath.Ext(rel)] || inAllowedDir(rel) {
		return ""
	}
	return fmt.Sprintf("%s: non-Go source compiled into the package (assembly, C or object file)", rel)
}

// scanFile parses the Go file at path, reported as rel (slash-separated,
// relative to the module root), and returns its violations.
func scanFile(path, rel string) ([]string, error) {
	fset := token.NewFileSet()
	f, err := parser.ParseFile(fset, path, nil, parser.SkipObjectResolution|parser.ParseComments)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", rel, err)
	}
	return scanAST(fset, f, rel), nil
}

func scanAST(fset *token.FileSet, f *ast.File, rel string) []string {
	var out []string
	report := func(n ast.Node, format string, args ...any) {
		out = append(out, fmt.Sprintf("%s:%d: ", rel, fset.Position(n.Pos()).Line)+fmt.Sprintf(format, args...))
	}
	allowed := inAllowedDir(rel)

	names := map[string]string{} // local name -> import path
	for _, imp := range f.Imports {
		p, _ := strconv.Unquote(imp.Path.Value)
		if strings.HasPrefix(p, testutilImport) && !strings.HasPrefix(rel, "internal/testutil/") {
			report(imp, "production code imports the test-only package %s", p)
		}
		if allowed {
			continue
		}
		if why := forbiddenImport(p); why != "" {
			report(imp, "imports %s outside internal/upstream: %s", p, why)
			continue
		}
		_, sel := forbidden[p]
		if !sel && !syscallPkgs[p] {
			continue
		}
		local := p[strings.LastIndex(p, "/")+1:]
		if imp.Name != nil {
			switch imp.Name.Name {
			case ".":
				if dotImportForbidden[p] {
					report(imp, "dot-import of %s hides its identifiers from the guard", p)
				}
				continue
			case "_":
				continue
			}
			local = imp.Name.Name
		}
		names[local] = p
	}
	if allowed {
		return out
	}

	for _, cg := range f.Comments {
		for _, c := range cg.List {
			if strings.HasPrefix(c.Text, "//go:linkname") {
				report(c, "//go:linkname can reach unexported socket code unseen")
			}
		}
	}
	if len(names) == 0 {
		return out
	}

	pkgOf := func(e ast.Expr) (*ast.SelectorExpr, string) {
		sel, ok := e.(*ast.SelectorExpr)
		if !ok {
			return nil, ""
		}
		id, ok := sel.X.(*ast.Ident)
		if !ok {
			return nil, ""
		}
		return sel, names[id.Name]
	}
	called := map[*ast.SelectorExpr]bool{} // raw syscall entry points checked as calls
	ast.Inspect(f, func(n ast.Node) bool {
		switch n := n.(type) {
		case *ast.CallExpr:
			sel, p := pkgOf(n.Fun)
			if sel == nil || !syscallPkgs[p] || !syscallFuncs[sel.Sel.Name] {
				return true
			}
			called[sel] = true
			name := sel.X.(*ast.Ident).Name + "." + sel.Sel.Name
			if len(n.Args) == 0 {
				report(n, "%s without a system call number", name)
				return true
			}
			num, np := pkgOf(n.Args[0])
			switch {
			case num == nil || !syscallPkgs[np] || !strings.HasPrefix(num.Sel.Name, "SYS_"):
				report(n, "%s with a non-constant system call number (use a named SYS_ constant)", name)
			case forbiddenSysNums[num.Sel.Name]:
				report(n, "%s(%s) creates or uses a socket outside internal/upstream", name, num.Sel.Name)
			}
		case *ast.SelectorExpr:
			id, ok := n.X.(*ast.Ident)
			if !ok {
				return true
			}
			p, ok := names[id.Name]
			if !ok {
				return true
			}
			if forbidden[p][n.Sel.Name] {
				report(n, "%s.%s creates a socket, resolves a name or starts a process outside internal/upstream (use upstream.Dialer)", id.Name, n.Sel.Name)
			}
			if syscallPkgs[p] && syscallFuncs[n.Sel.Name] && !called[n] {
				report(n, "%s.%s used as a value: the system call number cannot be checked", id.Name, n.Sel.Name)
			}
		}
		return true
	})
	return out
}

// TestGuardCounterProofs feeds the guard one synthetic file per rule (in
// testdata/nodial, never compiled) as if it were production code outside
// internal/upstream. Each file must yield exactly the expected violations,
// in order; clean.go holds near misses that must pass. The same files
// inside internal/upstream pass, except for the test-only import.
func TestGuardCounterProofs(t *testing.T) {
	cases := map[string][]string{
		// ADR-028 (M0).
		"legacy.go": {"net.Dial ", "net.Listen ", "net.Dialer ", "net.ListenConfig ",
			"net.ListenPacket ", "net.FileConn ", "net.Resolver ", "net.DefaultResolver ",
			"net.LookupHost ", "net.LookupIP ", "syscall.Socket ", "syscall.Connect ",
			"unix.Sendto ", "unix.Sendmsg ", "unix.SendmsgN ", "syscall.Socketpair "},
		"alias.go":    {"imports net/http", "n.DialTimeout ", "u.Socket "},
		"testutil.go": {"test-only package"},
		// ADR-047.
		"resolve.go": {"net.ResolveTCPAddr ", "net.ResolveUDPAddr ", "net.ResolveIPAddr ", "net.ResolveUnixAddr "},
		"tls.go":     {"tls.Dial ", "tls.DialWithDialer ", "tls.Dialer "},
		"dotimport.go": {"dot-import of crypto/tls ", "dot-import of net ",
			"dot-import of syscall ", "dot-import of golang.org/x/sys/unix "},
		"sysnum.go": {"unix.Syscall(SYS_SOCKET)", "unix.Syscall6(SYS_SOCKETPAIR)",
			"syscall.RawSyscall(SYS_CONNECT)", "syscall.RawSyscall6(SYS_SENDTO)",
			"syscall.Syscall(SYS_SENDMSG)", "unix.RawSyscall6(SYS_SENDMMSG)"},
		"sysnum_nonconst.go": {"unix.Syscall with a non-constant", "unix.Syscall6 with a non-constant",
			"syscall.RawSyscall with a non-constant", "unix.Syscall with a non-constant",
			"syscall.Syscall with a non-constant", "unix.RawSyscall6 with a non-constant"},
		"sendmmsg.go": {"unix.Sendmmsg ", "unix.SendmsgBuffers "},
		"imports.go": {"imports net/http ", "imports net/http/httptest ", "imports net/http/httputil ",
			"imports golang.org/x/net/http2 ", "imports golang.org/x/net/ipv4 ", "imports golang.org/x/net/proxy ",
			"imports net/rpc ", "imports net/smtp "},
		"cgo.go": {"imports C "},
		// Additions of M1-P2 (ADR-054).
		"sysnum_extra.go": {"unix.Syscall(SYS_SOCKETCALL)", "unix.Syscall(SYS_IO_URING_SETUP)",
			"unix.SyscallNoError(SYS_SOCKET)", "unix.RawSyscallNoError(SYS_CONNECT)",
			"syscall.Syscall9(SYS_SENDMSG)", "syscall.AllThreadsSyscall(SYS_SOCKET)",
			"unix.RawSyscall used as a value", "syscall.Syscall used as a value"},
		"exec.go": {"imports log/syslog ", "imports os/exec ", "imports plugin ",
			"os.StartProcess ", "syscall.ForkExec ", "syscall.Exec ", "unix.Exec ", "textproto.Dial "},
		"dotimport_extra.go": {"dot-import of net/textproto ", "dot-import of os "},
		"linkname.go":        {"//go:linkname"},
		"clean.go":           nil,
	}
	entries, err := filepath.Glob(filepath.Join("testdata", "nodial", "*.go"))
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != len(cases) {
		t.Errorf("testdata/nodial has %d files, the table %d", len(entries), len(cases))
	}
	for _, path := range entries {
		name := filepath.Base(path)
		want, ok := cases[name]
		if !ok {
			t.Errorf("%s: no expectations in the table", name)
			continue
		}
		t.Run(name, func(t *testing.T) {
			got, err := scanFile(path, "internal/fake/"+name)
			if err != nil {
				t.Fatal(err)
			}
			if len(got) != len(want) {
				t.Errorf("got %d violations, want %d:\n%s", len(got), len(want), strings.Join(got, "\n"))
			}
			for i := range min(len(got), len(want)) {
				if !strings.Contains(got[i], want[i]) {
					t.Errorf("violation %d = %q, want it to contain %q", i, got[i], want[i])
				}
			}
			inside, err := scanFile(path, "internal/upstream/"+name)
			if err != nil {
				t.Fatal(err)
			}
			wantInside := 0
			if name == "testutil.go" {
				wantInside = 1
			}
			if len(inside) != wantInside {
				t.Errorf("inside internal/upstream: %d violations, want %d:\n%s", len(inside), wantInside, strings.Join(inside, "\n"))
			}
		})
	}
}

func TestGuardNonGoSources(t *testing.T) {
	for _, rel := range []string{"internal/fake/sock_arm64.s", "internal/fake/sock.S", "internal/fake/x.c",
		"internal/fake/x.h", "mobile/blob.syso", "internal/fake/x.cpp"} {
		if checkName(rel) == "" {
			t.Errorf("%s not reported", rel)
		}
	}
	for _, rel := range []string{"internal/upstream/sock_arm64.s", "internal/fake/README.md",
		"internal/fake/x.go", "linked-packages.txt", "go.mod"} {
		if v := checkName(rel); v != "" {
			t.Errorf("%s reported: %s", rel, v)
		}
	}
}
