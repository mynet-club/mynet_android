package main

import (
	"bytes"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"testing"

	"github.com/mynet-club/mynet_agent/mobilebridge"
	"github.com/mynet-club/mynet_agent/mynet"
	"github.com/mynet-club/mynet_agent/mynetd/localapi"
	"github.com/mynet-club/mynet_agent/shared/config"
	"github.com/mynet-club/mynet_agent/shared/domain"
	"github.com/mynet-club/mynet_agent/shared/proxysync"
)

func TestSetProxyPolicyAndroidWiring(t *testing.T) {
	home := t.TempDir()
	t.Setenv("MYNET_HOME", home)
	nodeID := "6033913161170581"
	nodeDir := filepath.Join(home, "conf", "online", nodeID)
	if err := os.MkdirAll(nodeDir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(home, "conf", "local"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(home, "conf", "mode.json"), []byte(`{"schema":2,"mode":"online","active":{"tenant_id":"t1","node_id":"`+nodeID+`"}}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(nodeDir, "node.conf"), []byte("nodeid "+nodeID+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(nodeDir, "route.conf"), []byte(nodeID+"|10.182.236.187|255.255.255.0\n4997342800601732|10.182.236.180|255.255.255.255\n"), 0o600); err != nil {
		t.Fatal(err)
	}

	mynet.GNBProxySupported = func() (bool, string) {
		return true, "embedded libgnb.so (p2-route-proxy)"
	}

	a := &mobileAgent{homeDir: home}
	srv := localapi.NewServer(localapi.Config{Listen: "127.0.0.1:0"})
	srv.Ops = a.opsForLocalAPI
	srv.ProxyLoad = config.LoadProxyIntent
	srv.ProxySave = config.SaveProxyIntent
	srv.ProxySyncPlugin = func(p *domain.ProxyPolicy) error {
		return proxysync.SyncPluginProxyFromPolicy(p)
	}
	srv.ProxyPluginExits = func() ([]domain.ProxyExit, int, error) {
		pc, err := proxysync.LoadPluginProxyConfig()
		if err != nil {
			return nil, 0, err
		}
		return pc.Exits, pc.MaxExits, nil
	}
	if err := srv.Start(); err != nil {
		t.Fatal(err)
	}

	defer srv.Close()
	payload := `{"policy":{"enabled":true,"local_only":true,"role":"client","region":"domestic","policy":"whitelist","exits":[{"node_id":"4997342800601732","weight":100,"order":1,"enabled":true,"via":"10.182.236.180"}]}}`
	resp, err := http.Post("http://"+srv.Addr()+"/api/v1/plugin/proxy", "application/json", bytes.NewBufferString(payload))
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)

	t.Logf("POST /api/v1/plugin/proxy -> %d: %s", resp.StatusCode, string(body))
	if resp.StatusCode != 200 {
		t.Fatalf("expected 200, got %d: %s", resp.StatusCode, string(body))
	}
	proxyConf, err := os.ReadFile(filepath.Join(nodeDir, "proxy.conf"))
	if err != nil {
		t.Fatalf("proxy.conf not written to %s: %v", nodeDir, err)
	}
	t.Logf("proxy.conf:\n%s", string(proxyConf))
}

func TestSmartDNSMatcher(t *testing.T) {
	if globalSmartDNS.ShouldProxy("www.baidu.com.") {
		t.Fatal("www.baidu.com should NOT be proxied")
	}
	if !globalSmartDNS.ShouldProxy("www.google.com.") {
		t.Fatal("www.google.com should be proxied")
	}
	if !globalSmartDNS.ShouldProxy("api.github.com") {
		t.Fatal("api.github.com should be proxied")
	}

	home := t.TempDir()
	localDir := filepath.Join(home, "conf", "local")
	if err := os.MkdirAll(localDir, 0o700); err != nil {
		t.Fatal(err)
	}
	_ = os.WriteFile(filepath.Join(localDir, "custom_proxy_domains.txt"), []byte("mycorp.internal\n"), 0o644)
	_ = os.WriteFile(filepath.Join(localDir, "custom_direct_domains.txt"), []byte("google.com\n"), 0o644)

	m := mobilebridge.NewMatcher(home)
	cp, cd, _ := m.ReloadCustom()
	if cp != 1 || cd != 1 {
		t.Fatalf("unexpected counts cp=%d cd=%d", cp, cd)
	}
	if !m.ShouldProxy("git.mycorp.internal") {
		t.Fatal("custom proxy domain should be proxied")
	}
	if m.ShouldProxy("www.google.com") {
		t.Fatal("custom direct override should force direct")
	}
}
