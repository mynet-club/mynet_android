package main

import (
	"encoding/json"
	"github.com/mynet-club/mynet_agent/shared/config"
	"github.com/mynet-club/mynet_agent/shared/utils"
	"net/url"
	"os"
	"path/filepath"
	"strings"
)

func readActiveMode() (mode, tenantID, nodeID string) {
	home := os.Getenv("MYNET_HOME")
	if home == "" {
		return "", "", ""
	}
	config.MigrateLegacyModeFile(home)
	raw, err := os.ReadFile(filepath.Join(home, "conf", "mode.json"))
	if err != nil {
		return "", "", ""
	}
	var m struct {
		Mode   string `json:"mode"`
		Active struct {
			TenantID string `json:"tenant_id"`
			NodeID   string `json:"node_id"`
		} `json:"active"`
	}
	if json.Unmarshal(raw, &m) != nil {
		return "", "", ""
	}
	return strings.TrimSpace(m.Mode), strings.TrimSpace(m.Active.TenantID), strings.TrimSpace(m.Active.NodeID)
}

func resolveNodeConfDir(nodeID string) string {
	if nodeID == "" {
		_, _, nodeID = readActiveMode()
	}
	if nodeID == "" {
		return ""
	}
	if dir, err := utils.NodeRuntimePath(utils.NodeFormOnline, nodeID); err == nil {
		if _, err := os.Stat(filepath.Join(dir, "node.conf")); err == nil {
			return dir
		}
		// Return expected dir even before first apply so caller knows target path
		return dir
	}
	return ""
}

// canonicalGatewayURL 把用户输入/简写归一成 **WS 拨号 URL**（wss://host/v1/node/connect）。
// gateways.json 的权威形态 = WS 拨号 URL（utils.DefaultGateway 约定）；
// transport 直接把它当拨号地址，relay 基址另由 relayBaseFromGateway 推导。
func canonicalGatewayURL(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return ""
	}
	if !strings.Contains(s, "://") {
		s = "wss://" + s
	}
	u, err := url.Parse(s)
	if err != nil || u.Host == "" {
		return ""
	}
	scheme := "wss"
	switch strings.ToLower(u.Scheme) {
	case "ws", "http":
		scheme = "ws"
	case "wss", "https":
		scheme = "wss"
	default:
		return ""
	}
	return utils.NormalizeGatewayURL(scheme + "://" + u.Host + u.Path)
}
