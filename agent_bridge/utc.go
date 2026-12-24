package main

import "C"

import (
	"github.com/mynet-club/mynet_agent/mynet/driver"
	"github.com/mynet-club/mynet_agent/mynet/utc/endpoint"
	"os"
)

//export MynetUTCHistory
func MynetUTCHistory(dir *C.char) C.int {
	if os.Getenv("MYNET_HOME") == "" {
		return -1
	}
	d := driver.GNBDriver{ConfDir: C.GoString(dir)}
	required, err := d.EmbeddedUTCRequired()
	if err != nil {
		return -1
	}
	if required {
		return 1
	}
	return 0
}

// JNI serializes all calls through the VPN lifecycle owner.
var embedded *endpoint.EmbeddedSync
var utcTenant, utcNode, utcDir string

//export MynetUTCPrepare
func MynetUTCPrepare(dir, boot *C.char) C.int {
	mode, tenant, node := readActiveMode()
	if mode != "online" || embedded != nil || tenant == "" || node == "" || resolveNodeConfDir(node) != C.GoString(dir) {
		return -1
	}
	session, err := endpoint.PrepareEmbedded(C.GoString(dir), tenant, C.GoString(boot))
	if err != nil {
		return -1
	}
	embedded, utcTenant, utcNode, utcDir = session, tenant, node, C.GoString(dir)
	return 0
}

//export MynetUTCTick
func MynetUTCTick(running C.int) C.int {
	mode, tenant, node := readActiveMode()
	if mode != "online" || embedded == nil || tenant != utcTenant || node != utcNode || resolveNodeConfDir(node) != utcDir {
		return -1
	}
	ready, err := embedded.Tick(running != 0)
	if err != nil {
		return -1
	}
	if ready {
		return 1
	}
	return 0
}

//export MynetUTCStop
func MynetUTCStop() {
	if embedded != nil {
		embedded.Stop()
	}
	embedded, utcTenant, utcNode, utcDir = nil, "", "", ""
}
