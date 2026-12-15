package libbox

import "runtime/debug"

// Go cannot see environment variables in an Android shared library, so GOGC must be set here.
func init() {
	debug.SetGCPercent(25)
}
