// SPDX-License-Identifier: GPL-3.0-or-later

package mobile

import (
	"regexp"
	"testing"
)

var versionRE = regexp.MustCompile(`^engine/\d+\.\d+\.\d+\+api\.\d+$`)

func TestVersionFormat(t *testing.T) {
	v := Version()
	if !versionRE.MatchString(v) {
		t.Errorf("Version() = %q, does not match %s", v, versionRE)
	}
}

func TestVersionAPILevel(t *testing.T) {
	if got, want := Version(), "engine/0.1.0+api.1"; got != want {
		t.Errorf("Version() = %q, want %q", got, want)
	}
}
