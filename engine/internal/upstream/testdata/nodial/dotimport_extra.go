// Counter-proof of ADR-054: dot-imports of the other packages with
// forbidden identifiers.
package fake

import (
	. "net/textproto"
	. "os"
)

func dotExtra() {
	_, _ = Dial("tcp", "192.0.2.1:25")
	_, _ = StartProcess("/system/bin/toybox", nil, nil)
}
