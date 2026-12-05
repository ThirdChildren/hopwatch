// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"crypto/x509"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"sync"
)

// The trust anchors of the DoT connections (ADR-051 point 2): the system
// CA certificates of Android, never the CAs added by the user
// (/data/misc/user/<n>/cacerts-added is not read), never a pin. A system
// CA the user disabled in the settings is left out: Android keeps a copy
// of it, under the name of its file in the system directory, in
// /data/misc/user/<n>/cacerts-removed (n = uid / 100000, the Android
// user of the process). If that directory cannot be read (SELinux may
// deny it to an app) it is ignored and the disabled CAs are trusted, as
// Go would do (ADR-079, to be checked on the Pixel).
//
// Android reads a single system directory: since Android 14 the one of
// the Conscrypt APEX, updatable without an OTA, when it exists and is not
// empty; the one of the system partition otherwise (Conscrypt
// TrustedCertificateStore). The two are never merged: a CA removed from
// the APEX by an update would still be in the system partition. Go reads
// only the second one (crypto/x509/root_linux.go), so the engine builds
// its own pool, once per process.
var systemCADirs = []string{
	"/apex/com.android.conscrypt/cacerts",
	"/system/etc/security/cacerts",
}

// perUserRange is the range of uids of one Android user
// (UserHandle.PER_USER_RANGE).
const perUserRange = 100000

// removedCADir returns the directory of the system CAs disabled by the
// Android user of uid.
func removedCADir(uid int) string {
	return "/data/misc/user/" + strconv.Itoa(uid/perUserRange) + "/cacerts-removed"
}

// Bounds of the files read from a CA directory (about 150 files of a few
// KiB each on Android 16).
const (
	maxCAFiles    = 1024
	maxCAFileSize = 64 << 10
)

// RootStore is a set of trust anchors for the DoT certificates.
type RootStore struct {
	pool *x509.CertPool
	n    int
}

// NewRootStore returns a store holding certs (tests inject their CA).
func NewRootStore(certs ...*x509.Certificate) *RootStore {
	s := &RootStore{pool: x509.NewCertPool()}
	for _, c := range certs {
		s.pool.AddCert(c)
		s.n++
	}
	return s
}

// Len returns the number of certificates of the store. An empty store
// makes every DoT handshake fail with tls_verify, without dialing.
func (s *RootStore) Len() int {
	if s == nil {
		return 0
	}
	return s.n
}

// SystemRoots returns the system trust anchors of Android, less those
// disabled by the user, loaded at the first call and kept for the life of
// the process. Unreadable files are skipped; if no certificate can be read
// the store is empty (and DoT fails with tls_verify, never without
// verification).
var SystemRoots = sync.OnceValue(func() *RootStore {
	return loadRoots(systemCADirs, removedCADir(os.Getuid()))
})

// loadRoots returns the certificates of the first directory of dirs that
// yields at least one, leaving out the files named in the directory
// removed (ignored if it cannot be read).
func loadRoots(dirs []string, removed string) *RootStore {
	skip := removedNames(removed)
	for _, dir := range dirs {
		if s := loadRootDir(dir, skip); s.Len() > 0 {
			return s
		}
	}
	return NewRootStore()
}

// removedNames returns the names of the files of dir, nil if it cannot be
// read.
func removedNames(dir string) map[string]bool {
	if dir == "" {
		return nil
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		return nil
	}
	if len(entries) > maxCAFiles {
		entries = entries[:maxCAFiles]
	}
	names := make(map[string]bool, len(entries))
	for _, e := range entries {
		names[e.Name()] = true
	}
	return names
}

// loadRootDir reads the PEM certificates of the regular files of dir
// (Android names them <subject hash>.<n>; the PEM block follows a text
// dump of the certificate, which is ignored), except those named in skip.
func loadRootDir(dir string, skip map[string]bool) *RootStore {
	s := NewRootStore()
	entries, err := os.ReadDir(dir)
	if err != nil {
		return s
	}
	if len(entries) > maxCAFiles {
		entries = entries[:maxCAFiles]
	}
	for _, e := range entries {
		if !e.Type().IsRegular() || skip[e.Name()] {
			continue
		}
		b, err := readSmallFile(filepath.Join(dir, e.Name()))
		if err != nil {
			continue
		}
		if s.pool.AppendCertsFromPEM(b) {
			s.n++ // a file holds one certificate
		}
	}
	return s
}

// readSmallFile reads at most maxCAFileSize bytes of path; a larger file
// is an error.
func readSmallFile(path string) ([]byte, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer func() { _ = f.Close() }()
	b, err := io.ReadAll(io.LimitReader(f, maxCAFileSize+1))
	if err != nil {
		return nil, err
	}
	if len(b) > maxCAFileSize {
		return nil, io.ErrShortBuffer
	}
	return b, nil
}
