package main

import "C"

import (
	"encoding/json"
	"errors"
	"github.com/mynet-club/mynet_agent/mynet"
	"github.com/mynet-club/mynet_agent/mynet/driver"
	"github.com/mynet-club/mynet_agent/mynet/utc/endpoint"
	"os"
	"path/filepath"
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
	if mode != "online" || embedded != nil || tenant == "" || node == "" {
		return -1
	}
	nodeDir := resolveNodeConfDir(node)
	a, e1 := os.Stat(nodeDir)
	b, e2 := os.Stat(C.GoString(dir))
	if e1 != nil || e2 != nil || !os.SameFile(a, b) {
		return -2
	}
	session, err := endpoint.PrepareEmbedded(nodeDir, tenant, C.GoString(boot))
	if err != nil {
		return -3
	}
	embedded, utcTenant, utcNode, utcDir = session, tenant, node, nodeDir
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
		return C.int(-10 - embedded.Stage)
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

//export MynetUTCSettings
func MynetUTCSettings(input *C.char) *C.char {
	mode, tenant, node := readActiveMode()
	if mode != "online" || node == "" || tenant == "" {
		return errResp("请先绑定在线节点")
	}
	m := mynet.MobileUTC{Tenant: tenant, Node: node, Dir: resolveNodeConfDir(node), Current: func() bool {
		a, b, c := readActiveMode()
		return a == mode && b == tenant && c == node
	}}
	arg := C.GoString(input)
	if arg == "local_status" {
		status := "disabled"
		conf := filepath.Join(m.Dir, "utc", "utcd.conf")
		if _, err := os.Lstat(conf); err == nil {
			status = "configured"
			if !endpoint.EmbeddedEnabled(os.Getenv("MYNET_HOME"), conf) {
				status = "paused"
			}
		} else if !os.IsNotExist(err) {
			status = "unavailable"
		}
		return toCJSON(map[string]any{"ok": m.Current(), "node": node, "status": status})
	}
	if arg == "" {
		s, e := m.Settings()
		if e != nil {
			return errResp(e.Error())
		}
		return toCJSON(map[string]any{"ok": true, "node": node, "tenant": tenant, "settings": s})
	}
	var req struct {
		Tenant, Node, Peer string
		Enabled            bool
	}
	if json.Unmarshal([]byte(arg), &req) != nil || req.Node != node || req.Tenant != tenant {
		return errResp("节点已切换，请重新选择")
	}
	if e := m.Configure(req.Peer, req.Enabled); e != nil {
		var pe *os.PathError
		if errors.As(e, &pe) {
			return errResp("无法写入节点的 UTC 配置")
		}
		return errResp(e.Error())
	}
	return toCJSON(map[string]bool{"ok": true})
}
