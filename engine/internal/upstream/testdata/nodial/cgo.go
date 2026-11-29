// Counter-proof of ADR-047: cgo can call socket() from C.
package fake

// #include <sys/socket.h>
import "C"

func cgo() { _ = C.socket(2, 1, 0) }
