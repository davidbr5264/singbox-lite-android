package libbox

import (
	"runtime"
	"runtime/debug"
)

// Go cannot see environment variables in an Android shared library, so GOGC must be set here.
func init() {
	debug.SetGCPercent(50)
	// The app never shows heap profiles, so do not spend memory recording samples.
	runtime.MemProfileRate = 0
}

// ReleaseMemory collects garbage and returns free heap pages to Android (screen off).
func ReleaseMemory() {
	debug.FreeOSMemory()
}
