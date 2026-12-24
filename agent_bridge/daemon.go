package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync"

	"github.com/mynet-club/mynet_agent/mynet"
	"github.com/mynet-club/mynet_agent/mynetd"
	"github.com/mynet-club/mynet_agent/mynetd/embedded"
	"github.com/mynet-club/mynet_agent/mynetd/localapi"
	"github.com/mynet-club/mynet_agent/shared/config"
	"github.com/mynet-club/mynet_agent/shared/creds"
	"github.com/mynet-club/mynet_agent/shared/domain"
	"github.com/mynet-club/mynet_agent/shared/logger"
	"github.com/mynet-club/mynet_agent/shared/proxysync"
)

type mobileAgent struct {
	mu      sync.Mutex
	started bool
	homeDir string
	api     *localapi.Server
	cliMu   sync.Mutex
	control embedded.Runtime
}

var globalAgent = &mobileAgent{}

func writeGatewaysJSON(home string, gateways []string) error {
	confDir := filepath.Join(home, "conf")
	if err := os.MkdirAll(confDir, 0o700); err != nil {
		return err
	}
	var cleaned []string
	for _, g := range gateways {
		if norm := canonicalGatewayURL(g); norm != "" {
			cleaned = append(cleaned, norm)
		}
	}
	body, err := json.MarshalIndent(cleaned, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(filepath.Join(confDir, "gateways.json"), append(body, '\n'), 0o644)
}

func writeAndroidProxyConf() error {
	_, _, nodeID := readActiveMode()
	if nodeID == "" {
		return nil
	}
	confDir := resolveNodeConfDir(nodeID)
	if confDir == "" {
		return fmt.Errorf("no active node conf dir")
	}
	pc, err := proxysync.LoadPluginProxyConfig()
	if err != nil {
		// No plugin proxy config yet -> write proxy off cleanly
		_, _, werr := mynet.ApplyProxyToGnb(confDir, nil, false)
		return werr
	}
	written, warn, werr := mynet.ApplyProxyToGnb(confDir, pc, false)
	if werr != nil {
		return werr
	}
	if !written && warn != "" {
		return fmt.Errorf("%s", warn)
	}
	return nil
}

func (a *mobileAgent) runMynet(args []string) (string, string, int) {
	if len(args) > 0 {
		switch args[0] {
		case "auth", "node", "setup", "config":
			if len(args) > 1 && (args[1] == "login" || args[1] == "logout" || args[1] == "claim" || args[1] == "use" || args[0] == "setup") {
				out, stderr, rc, _ := a.changeIdentity(args, "")
				return out, stderr, rc
			}
		}
	}
	return a.execute(args)
}

func (a *mobileAgent) changeIdentity(args []string, gateway string) (out, stderr string, rc int, generation uint64) {
	generation, err := a.control.ChangeGeneration(func() error {
		if gateway != "" {
			if e := writeGatewaysJSON(a.homeDir, []string{gateway}); e != nil {
				return e
			}
		}
		out, stderr, rc = a.execute(args)
		return nil
	})
	if err != nil {
		return "", err.Error(), 1, 0
	}
	return
}

func (a *mobileAgent) execute(args []string) (string, string, int) {
	// Intercept OS proxy apply on Android: materialize proxy.conf for libgnb.so hot-reload
	if len(args) > 1 && args[0] == "proxy" && args[1] == "apply" {
		if err := writeAndroidProxyConf(); err != nil {
			return "", err.Error() + "\n", 1
		}
		return "android proxy.conf updated for libgnb.so\n", "", 0
	}
	// Intercept OS service commands on Android (VPN lifecycle is owned by GnbVpnService)
	if len(args) > 0 && args[0] == "service" {
		st := a.control.Status().VPN
		if len(args) > 1 && args[1] == "status" {
			if st.Running {
				return "running\n", "", 0
			}
			return "stopped\n", "", 3
		}
		return "android vpn managed by GnbVpnService\n", "", 0
	}

	a.cliMu.Lock()
	defer a.cliMu.Unlock()

	origOut := os.Stdout
	origErr := os.Stderr
	rOut, wOut, err1 := os.Pipe()
	rErr, wErr, err2 := os.Pipe()
	if err1 != nil || err2 != nil {
		rc := mynet.Run(args)
		return "", "", rc
	}
	os.Stdout = wOut
	os.Stderr = wErr

	var outBuf, errBuf bytes.Buffer
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		_, _ = io.Copy(&outBuf, rOut)
	}()
	go func() {
		defer wg.Done()
		_, _ = io.Copy(&errBuf, rErr)
	}()

	rc := mynet.Run(args)

	_ = wOut.Close()
	_ = wErr.Close()
	os.Stdout = origOut
	os.Stderr = origErr
	wg.Wait()
	_ = rOut.Close()
	_ = rErr.Close()

	return outBuf.String(), errBuf.String(), rc
}

func (a *mobileAgent) opsForLocalAPI(args []string) (any, error) {
	stdout, stderr, rc := a.runMynet(args)
	res := map[string]any{
		"ok":        rc == 0,
		"exit_code": rc,
		"stdout":    stdout,
		"stderr":    stderr,
	}
	if rc != 0 {
		msg := strings.TrimSpace(stderr)
		if msg == "" {
			msg = strings.TrimSpace(stdout)
		}
		if msg == "" {
			msg = fmt.Sprintf("mynet %v exited %d", args, rc)
		}
		return res, fmt.Errorf("%s", msg)
	}
	return res, nil
}

func (a *mobileAgent) Start(homeDir, defaultGateway, deviceName string) error {
	a.mu.Lock()
	defer a.mu.Unlock()

	if a.started {
		return nil
	}
	if homeDir == "" {
		return fmt.Errorf("homeDir is required")
	}
	for _, sub := range []string{"conf", "var", "logs"} {
		if err := os.MkdirAll(filepath.Join(homeDir, sub), 0o700); err != nil {
			return fmt.Errorf("mkdir %s: %w", sub, err)
		}
	}
	_ = os.Setenv("MYNET_HOME", homeDir)
	_ = logger.InitFromEnv()
	mynet.GNBProxySupported = func() (bool, string) {
		return true, "embedded libgnb.so (p2-route-proxy)"
	}
	_ = writeAndroidProxyConf()

	// Seed gateways.json if absent and caller supplied a default gateway；
	// 存量文件也过一遍归一（旧版存的是 relay 基址，拨号需要 WS 拨号 URL）。
	gwPath := filepath.Join(homeDir, "conf", "gateways.json")
	if _, err := os.Stat(gwPath); os.IsNotExist(err) && strings.TrimSpace(defaultGateway) != "" {
		_ = writeGatewaysJSON(homeDir, strings.Split(defaultGateway, ","))
	} else if raw, err := os.ReadFile(gwPath); err == nil {
		var list []string
		if json.Unmarshal(raw, &list) == nil {
			_ = writeGatewaysJSON(homeDir, list)
		}
	}

	a.homeDir = homeDir
	api := localapi.NewServer(localapi.Config{
		Listen: mynetd.DefaultLocalAPI,
	})
	api.Ops = a.opsForLocalAPI
	api.DeviceFingerprint = creds.DeviceFingerprint
	api.ProxyLoad = config.LoadProxyIntent
	api.ProxySave = config.SaveProxyIntent
	api.ProxySyncPlugin = func(p *domain.ProxyPolicy) error {
		return proxysync.SyncPluginProxyFromPolicy(p)
	}
	api.ProxyPluginExits = func() ([]domain.ProxyExit, int, error) {
		pc, err := proxysync.LoadPluginProxyConfig()
		if err != nil {
			return nil, 0, err
		}
		return pc.Exits, pc.MaxExits, nil
	}
	api.SaveLoginSession = func(sess localapi.LoginSession) error {
		return a.control.Change(func() error {
			return creds.SaveCredential(&creds.Credential{
				UserID:            sess.UserID,
				UserEmail:         sess.UserEmail,
				Token:             sess.Token,
				RefreshToken:      sess.RefreshToken,
				MachineID:         sess.MachineID,
				DeviceFingerprint: sess.DeviceFingerprint,
				TenantID:          sess.TenantID,
				CreatedAt:         sess.CreatedAt,
				AuthExpiresAt:     sess.AuthExpiresAt,
				RefreshExpiresAt:  sess.RefreshExpiresAt,
			})
		})
	}
	api.GatewayStatus = func() map[string]any {
		st := a.control.Status()
		return map[string]any{"connected": st.Connected, "gateway": st.Gateway, "last_error": st.LastError}
	}
	if err := api.Start(); err != nil {
		return fmt.Errorf("start localapi: %w", err)
	}
	err := a.control.Start(embedded.Config{DeviceName: deviceName, Platform: "android", Interface: "tun0", Apply: func() error {
		a.cliMu.Lock()
		defer a.cliMu.Unlock()
		return mynet.ApplyFromActive(false)
	}})
	if err != nil {
		_ = api.Close()
		return err
	}
	globalSmartDNS.InitFromHome(homeDir)
	a.api = api
	a.started = true
	return nil
}

func (a *mobileAgent) Stop() {
	a.mu.Lock()
	defer a.mu.Unlock()
	if !a.started {
		return
	}
	a.started = false
	globalSmartDNS.Stop()
	a.control.Stop()
	_ = a.api.Close()
	a.api = nil
}

func (a *mobileAgent) isStarted() bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.started
}
