// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import (
	"bytes"
	_ "embed" // the curated table of ECH fronts
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"sync"
	"time"

	"github.com/ThirdChildren/hopwatch/engine/internal/sniff"
)

// Known ECH fronts that do not come from the answers of the run (ADR-075
// point 3): (a) the curated table of the engine, echfronts.json, embedded
// in the binary, and (c) the public names learnt in the previous runs,
// passed by the app with the echFronts key of the configuration. Both
// hold for the whole run, never expire and are never evicted: only the
// names learnt in the run (ECHNames, bounded) are. They apply with the
// fake DNS off too.

// MaxConfiguredFronts bounds the echFronts key of the configuration.
const MaxConfiguredFronts = 1024

// curatedJSON is the curated table: an array of CuratedFront. A new entry
// needs a verified source and a review (ADR-075); TestCuratedFronts
// rejects an entry without an https source, without an ISO date or with an
// invalid name.
//
//go:embed echfronts.json
var curatedJSON []byte

// CuratedFront is an entry of the curated table.
type CuratedFront struct {
	// Name is the public_name of the front (ADR-067 rules: lower case,
	// no trailing dot, not an IP literal).
	Name string `json:"name"`
	// Operator runs the front.
	Operator string `json:"operator"`
	// Source is the https URL of the document that names the front.
	Source string `json:"source"`
	// VerifiedOn is the day the source was checked (YYYY-MM-DD).
	VerifiedOn string `json:"verifiedOn"`
}

// validate checks an entry of the curated table.
func (c CuratedFront) validate() error {
	if n, ok := sniff.HostName([]byte(c.Name)); !ok || n != c.Name {
		return errors.New("name is not a valid lower-case host name")
	}
	if c.Operator == "" {
		return errors.New("no operator")
	}
	u, err := url.Parse(c.Source)
	if err != nil || u.Scheme != "https" || u.Host == "" || u.User != nil {
		return errors.New("source is not an https URL")
	}
	if d, err := time.Parse(time.DateOnly, c.VerifiedOn); err != nil || d.Format(time.DateOnly) != c.VerifiedOn {
		return errors.New("verifiedOn is not a YYYY-MM-DD date")
	}
	return nil
}

// parseCurated decodes and validates a curated table: unknown keys, an
// invalid entry or a duplicate name are errors.
func parseCurated(b []byte) ([]CuratedFront, error) {
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	var list []CuratedFront
	if err := dec.Decode(&list); err != nil {
		return nil, fmt.Errorf("curated ech fronts: %w", err)
	}
	if dec.More() {
		return nil, errors.New("curated ech fronts: trailing data")
	}
	seen := make(map[string]bool, len(list))
	for i, c := range list {
		if err := c.validate(); err != nil {
			return nil, fmt.Errorf("curated ech fronts: entry %d: %w", i, err)
		}
		if seen[c.Name] {
			return nil, fmt.Errorf("curated ech fronts: entry %d: duplicate name", i)
		}
		seen[c.Name] = true
	}
	return list, nil
}

// curatedFronts is the set of the curated names, read once per process. A
// table that does not validate yields no name (and fails the tests).
var curatedFronts = sync.OnceValue(func() map[string]struct{} {
	list, err := parseCurated(curatedJSON)
	if err != nil {
		return nil
	}
	m := make(map[string]struct{}, len(list))
	for _, c := range list {
		m[c.Name] = struct{}{}
	}
	return m
})

// Fronts holds the known ECH fronts that are not learnt in the run: the
// curated table and the configured names. Immutable; a nil *Fronts holds
// the curated table only.
type Fronts struct {
	configured map[string]struct{}
}

// NewFronts returns the curated table plus names (the echFronts of the
// configuration): names that are not valid host names (ADR-067) are
// ignored, the others are taken in lower case, at most
// MaxConfiguredFronts.
func NewFronts(names []string) *Fronts {
	f := &Fronts{configured: make(map[string]struct{}, min(len(names), MaxConfiguredFronts))}
	for _, s := range names {
		if len(f.configured) >= MaxConfiguredFronts {
			break
		}
		if n, ok := sniff.HostName([]byte(s)); ok {
			f.configured[n] = struct{}{}
		}
	}
	return f
}

// NormalizeFronts returns the valid names of list in lower case, without
// duplicates, in their order (the echFronts of a configuration).
func NormalizeFronts(list []string) []string {
	out := make([]string, 0, len(list))
	seen := make(map[string]bool, len(list))
	for _, s := range list {
		if n, ok := sniff.HostName([]byte(s)); ok && !seen[n] {
			seen[n] = true
			out = append(out, n)
		}
	}
	return out
}

// Curated reports whether name is in the curated table.
func (f *Fronts) Curated(name string) bool {
	_, ok := curatedFronts()[name]
	return ok
}

// Configured reports whether name is one of the configured names.
func (f *Fronts) Configured(name string) bool {
	if f == nil {
		return false
	}
	_, ok := f.configured[name]
	return ok
}

// Len returns the number of configured names.
func (f *Fronts) Len() int {
	if f == nil {
		return 0
	}
	return len(f.configured)
}
