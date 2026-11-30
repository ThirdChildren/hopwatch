// SPDX-License-Identifier: GPL-3.0-or-later

package geo

import (
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/netip"
	"os"
	"runtime/debug"
	"strings"
	"sync"
	"sync/atomic"

	"github.com/oschwald/maxminddb-golang/v2"
)

// Metadata describes a loaded database; it is the JSON returned by
// mobile.LoadGeoDB. After an unload only Kind is set.
type Metadata struct {
	Kind       string `json:"kind"`
	Type       string `json:"type,omitempty"`
	BuildEpoch uint64 `json:"buildEpoch,omitempty"`
	IPVersion  uint   `json:"ipVersion,omitempty"`
}

// JSON encodes the metadata.
func (m Metadata) JSON() string {
	b, err := json.Marshal(m)
	if err != nil {
		return "{}"
	}
	return string(b)
}

// db is a loaded database. refs counts the registry slot (1 while the db
// is installed) plus every lookup in flight; the reader is closed (the
// file unmapped) when it drops to zero, so a replaced or unloaded
// database stays mapped until the last lookup using it has finished.
type db struct {
	kind Kind
	r    *maxminddb.Reader
	meta Metadata
	refs atomic.Int64
	// broken is set after a fault while reading the mapping (e.g. the
	// file was truncated in place): the db is then skipped.
	broken atomic.Bool
}

// acquire takes a reference unless the db is already closed.
func (d *db) acquire() bool {
	for {
		n := d.refs.Load()
		if n <= 0 {
			return false
		}
		if d.refs.CompareAndSwap(n, n+1) {
			return true
		}
	}
}

// release drops a reference and closes the reader with the last one.
func (d *db) release(log *slog.Logger) {
	if d.refs.Add(-1) != 0 {
		return
	}
	if err := d.r.Close(); err != nil {
		log.Warn("geo: closing database failed", "kind", d.kind.String(), "err", err)
	}
}

// Registry holds at most one database per Kind. Lookups are lock-free
// (one atomic load and two atomic adds per database) and may run
// concurrently with Load, which replaces a database atomically: lookups
// in flight finish on the old one. The zero value is not usable; use
// NewRegistry.
type Registry struct {
	log *slog.Logger
	// loadMu serialises Load and Close (file opening and swaps).
	loadMu sync.Mutex
	dbs    [numKinds]atomic.Pointer[db]
}

// NewRegistry returns an empty registry logging to log (discarded if nil).
func NewRegistry(log *slog.Logger) *Registry {
	if log == nil {
		log = slog.New(slog.DiscardHandler)
	}
	return &Registry{log: log}
}

var (
	processOnce sync.Once
	process     *Registry
)

// Default returns the registry of the process, shared by mobile.LoadGeoDB,
// mobile.LookupGeo and every engine run (ADR-043). It logs warnings and
// errors only (never an address) to stderr, i.e. logcat under gomobile.
func Default() *Registry {
	processOnce.Do(func() {
		process = NewRegistry(slog.New(slog.NewTextHandler(os.Stderr,
			&slog.HandlerOptions{Level: slog.LevelWarn})))
	})
	return process
}

// ErrUnknownKind is returned by Load for a kind other than "country" and
// "asn".
var ErrUnknownKind = errors.New("geo: unknown database kind")

// Load opens the uncompressed MaxMind DB file at path, checks that its
// database_type matches kind and installs it, replacing the previous
// database of that kind. An empty path unloads the kind. The file is
// memory-mapped: it must not be rewritten or truncated in place while
// loaded (a new version goes to a new path; the old file may be deleted
// once Load returns). On error the previous database stays installed.
func (r *Registry) Load(kind, path string) (Metadata, error) {
	k, ok := ParseKind(kind)
	if !ok {
		return Metadata{}, ErrUnknownKind
	}
	r.loadMu.Lock()
	defer r.loadMu.Unlock()
	if path == "" {
		r.install(k, nil)
		return Metadata{Kind: k.String()}, nil
	}
	d, err := r.openDB(k, path)
	if err != nil {
		return Metadata{}, err
	}
	d.refs.Store(1)
	r.install(k, d)
	return d.meta, nil
}

// openReader opens a database file (a variable for the tests).
var openReader = func(path string) (*maxminddb.Reader, error) { return maxminddb.Open(path) }

// openDB opens and checks the database at path. Opening reads the metadata
// through the new mapping: a file truncated meanwhile faults (SIGBUS),
// which becomes an error instead of a crash of the process.
func (r *Registry) openDB(k Kind, path string) (d *db, err error) {
	defer func() {
		if p := recover(); p != nil {
			d, err = nil, fmt.Errorf("geo: open %s database: file unreadable (%T)", k, p)
		}
	}()
	prev := debug.SetPanicOnFault(true)
	defer debug.SetPanicOnFault(prev)
	rd, err := openReader(path)
	if err != nil {
		return nil, fmt.Errorf("geo: open %s database: %w", k, err)
	}
	m := rd.Metadata
	typ := cleanType(m.DatabaseType)
	if !strings.Contains(typ, k.typeMarker()) {
		_ = rd.Close()
		return nil, fmt.Errorf("geo: database type %q is not a %s database", typ, k)
	}
	return &db{kind: k, r: rd, meta: Metadata{
		Kind:       k.String(),
		Type:       typ,
		BuildEpoch: uint64(m.BuildEpoch),
		IPVersion:  m.IPVersion,
	}}, nil
}

// install puts d (nil: nothing) in the slot of k and releases the
// registry reference of the previous database.
func (r *Registry) install(k Kind, d *db) {
	if old := r.dbs[k].Swap(d); old != nil {
		old.release(r.log)
	}
}

// Close unloads every database (tests; the process registry lives as
// long as the process).
func (r *Registry) Close() {
	r.loadMu.Lock()
	defer r.loadMu.Unlock()
	for k := range numKinds {
		r.install(k, nil)
	}
}

// Loaded reports which databases are installed and usable (Stats.geo).
func (r *Registry) Loaded() (country, asn bool) {
	usable := func(k Kind) bool {
		d := r.dbs[k].Load()
		return d != nil && !d.broken.Load()
	}
	return usable(KindCountry), usable(KindASN)
}

// acquire returns the database of kind k with a reference held, or nil.
// The loop ends: a db whose references dropped to zero has already been
// swapped out of the slot.
func (r *Registry) acquire(k Kind) *db {
	for {
		d := r.dbs[k].Load()
		if d == nil {
			return nil
		}
		if d.broken.Load() {
			return nil
		}
		if d.acquire() {
			return d
		}
	}
}

// handle holds references to the databases for a series of lookups.
type handle struct {
	r       *Registry
	country *db
	asn     *db
}

func (r *Registry) open() handle {
	return handle{r: r, country: r.acquire(KindCountry), asn: r.acquire(KindASN)}
}

func (h handle) close() {
	if h.country != nil {
		h.country.release(h.r.log)
	}
	if h.asn != nil {
		h.asn.release(h.r.log)
	}
}

// Lookup returns the location of a. ok is false when nothing was looked
// up because no database is loaded (the flow then has no geo, and the app
// may call LookupGeo later). A private or special address (see Special)
// is never looked up and gives Info{Acc: AccNone} with ok true, loaded
// databases or not.
func (r *Registry) Lookup(a netip.Addr) (info Info, ok bool) {
	a = Normalize(a)
	if Special(a) {
		return Info{Acc: AccNone}, true
	}
	h := r.open()
	defer h.close()
	return h.lookup(a)
}

// lookup looks up a normalized, non-special address.
func (h handle) lookup(a netip.Addr) (Info, bool) {
	if h.country == nil && h.asn == nil {
		return Info{}, false
	}
	info := Info{Acc: AccNone}
	if h.country != nil {
		var rec countryRecord
		if h.r.decode(h.country, a, &rec) && validCC(rec.Country.ISOCode) {
			info.CC, info.Acc = rec.Country.ISOCode, AccCountry
		}
	}
	if h.asn != nil {
		var rec asnRecord
		if h.r.decode(h.asn, a, &rec) && rec.Number != 0 {
			info.ASN, info.Org = rec.Number, cleanOrg(rec.Org)
		}
	}
	return info, true
}

// decode looks a up in d and decodes the record into v. It reports
// whether a record was found and decoded. A fault while reading the
// mapping (the file truncated under it: SIGBUS) or a panic in the decoder
// marks the database broken instead of crashing the process; the warning
// carries no address.
func (r *Registry) decode(d *db, a netip.Addr, v any) (found bool) {
	defer func() {
		if p := recover(); p != nil {
			found = false
			if d.broken.CompareAndSwap(false, true) {
				r.log.Warn("geo: database unusable, lookups disabled", "kind", d.kind.String(), "panic", fmt.Sprintf("%T", p))
			}
		}
	}()
	prev := debug.SetPanicOnFault(true)
	defer debug.SetPanicOnFault(prev)
	res := d.r.Lookup(a)
	if !res.Found() {
		// Not in the database, or an IPv6 address in an IPv4-only one.
		return false
	}
	if err := res.Decode(v); err != nil {
		r.log.Debug("geo: decoding record failed", "kind", d.kind.String(), "err", err)
		return false
	}
	return true
}

// MaxLookupBatch is the maximum number of addresses of a LookupJSON call.
const MaxLookupBatch = 4096

// maxLookupInput bounds the JSON accepted by LookupJSON: 4096 addresses
// of up to 45 characters plus a zone, quotes, separators and spacing.
const maxLookupInput = MaxLookupBatch * 128

// lookupResult is an element of the LookupJSON answer.
type lookupResult struct {
	IP  string `json:"ip"`
	CC  string `json:"cc,omitempty"`
	ASN uint32 `json:"asn,omitempty"`
	Org string `json:"org,omitempty"`
	Acc string `json:"acc,omitempty"`
}

// LookupJSON implements mobile.LookupGeo: ipsJSON is a JSON array of at
// most MaxLookupBatch IP strings; the answer is a JSON array with one
// object per valid address, in input order, whose "ip" is the input
// string unchanged:
//
//	[{"ip":"192.0.2.1","acc":"none"},
//	 {"ip":"81.2.69.160","cc":"GB","asn":64500,"org":"Example Org","acc":"country"}]
//
// Fields are omitted when unknown; with no database loaded a public
// address has "ip" only. Strings that are not IP addresses are skipped.
// Malformed input (not an array of strings, too many addresses, too
// large) gives "[]".
func (r *Registry) LookupJSON(ipsJSON string) string {
	if len(ipsJSON) > maxLookupInput {
		return "[]"
	}
	var ips []string
	if err := json.Unmarshal([]byte(ipsJSON), &ips); err != nil || len(ips) > MaxLookupBatch {
		return "[]"
	}
	out := make([]lookupResult, 0, len(ips))
	h := r.open()
	defer h.close()
	for _, s := range ips {
		a, err := netip.ParseAddr(s)
		if err != nil {
			continue
		}
		res := lookupResult{IP: s}
		a = Normalize(a)
		var info Info
		if Special(a) {
			info = Info{Acc: AccNone}
		} else {
			info, _ = h.lookup(a)
		}
		res.CC, res.ASN, res.Org, res.Acc = info.CC, info.ASN, info.Org, info.Acc
		out = append(out, res)
	}
	b, err := json.Marshal(out)
	if err != nil {
		return "[]"
	}
	return string(b)
}
