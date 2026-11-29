// SPDX-License-Identifier: GPL-3.0-or-later

package mobile

import "strconv"

const (
	// engineVersion is the semantic version of the engine build.
	engineVersion = "0.2.0"
	// apiLevel is N in "+api.N". Bump it on any incompatible change to the
	// exported functions, the interfaces, the events or the JSON payloads,
	// and update docs/ENGINE_API.md in the same commit.
	apiLevel = 2
)

// Version returns the engine version as "engine/x.y.z+api.N", for example
// "engine/0.2.0+api.2". The app refuses to start an engine whose api.N it
// does not support.
func Version() string {
	return "engine/" + engineVersion + "+api." + strconv.Itoa(apiLevel)
}
