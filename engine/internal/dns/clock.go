// SPDX-License-Identifier: GPL-3.0-or-later

package dns

import "time"

// clock arms the timers of the DoT forwarder and reads the time of its
// hold-down window; tests replace it with a fake one to drive the
// timeouts and to check that no timer is armed at rest.
type clock interface {
	AfterFunc(d time.Duration, f func()) stopper
	Now() time.Time
}

// stopper is the part of *time.Timer the forwarder uses.
type stopper interface {
	Stop() bool
}

type realClock struct{}

func (realClock) AfterFunc(d time.Duration, f func()) stopper { return time.AfterFunc(d, f) }
func (realClock) Now() time.Time                              { return time.Now() }
