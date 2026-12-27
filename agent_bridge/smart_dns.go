package main

import (
	"github.com/mynet-club/mynet_agent/mobilebridge"
	"net"
	"time"
)

var globalSmartDNS = mobilebridge.NewMatcher("")

// queryDomesticDNS sends a raw DNS UDP packet directly to domestic clean resolvers
// (223.5.5.5 primary, 119.29.29.29 fallback). In Android, this process's package is
// in VpnService.addDisallowedApplication(), so UDP sockets bypass tun0 natively.
func queryDomesticDNS(req []byte) ([]byte, error) {
	upstreams := []string{"223.5.5.5:53", "119.29.29.29:53"}
	var lastErr error
	for _, up := range upstreams {
		conn, err := net.DialTimeout("udp4", up, 800*time.Millisecond)
		if err != nil {
			lastErr = err
			continue
		}
		_ = conn.SetDeadline(time.Now().Add(1000 * time.Millisecond))
		if _, err := conn.Write(req); err != nil {
			lastErr = err
			_ = conn.Close()
			continue
		}
		buf := make([]byte, 2048)
		n, err := conn.Read(buf)
		_ = conn.Close()
		if err == nil && n > 12 {
			return buf[:n], nil
		}
		lastErr = err
	}
	return nil, lastErr
}
