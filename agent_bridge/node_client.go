package main

import (
	"github.com/mynet-club/mynet_agent/shared/utils"
	"net/url"
	"strings"
)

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
