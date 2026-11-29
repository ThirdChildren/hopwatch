// Counter-proof: production code may not import the test-only helpers
// (reported inside internal/upstream too).
package fake

import "github.com/ThirdChildren/hopwatch/engine/internal/testutil/netpair"

var _ = netpair.ToLoopbackPort
