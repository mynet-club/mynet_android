package main

import (
	"fmt"
	"os"
	"path/filepath"
	"sync"

	"github.com/mynet-club/mynet_agent/mynet"
	"github.com/mynet-club/mynet_agent/mynetd"
	"github.com/mynet-club/mynet_agent/mynetd/embedded"
	"github.com/mynet-club/mynet_agent/mynetd/localapi"
	"github.com/mynet-club/mynet_agent/shared/config"
	"github.com/mynet-club/mynet_agent/shared/creds"
	"github.com/mynet-club/mynet_agent/shared/logger"
	"github.com/mynet-club/mynet_agent/shared/proxysync"
	"github.com/mynet-club/mynet_agent/shared/utils"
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
	return embedded.WriteGateways(home, gateways, canonicalGatewayURL)
}

func writeAndroidProxyConf() error {
	return embedded.MaterializeActiveProxy(
		func(nodeID string) (string, error) { return utils.NodeRuntimePath(utils.NodeFormOnline, nodeID) },
		mynet.ApplyMobileProxyConfig,
	)
}

func (a *mobileAgent) runMynet(args []string) (string, string, int) {
	return embedded.RunCommand(args, a.execute, a.changeIdentity)
}

func (a *mobileAgent) changeIdentity(args []string, gateway string) (out, stderr string, rc int, generation uint64) {
	return embedded.ChangeIdentity(args, gateway, a.control.ChangeGeneration, func(g string) error { return writeGatewaysJSON(a.homeDir, []string{g}) }, a.execute)
}

func (a *mobileAgent) execute(args []string) (string, string, int) {
	return embedded.ExecuteCLI(args, &a.cliMu, func() bool { return a.control.Status().VPN.Running }, embedded.MobileCLIOptions{
		PlatformLabel:    "android",
		VPNManagerName:   "GnbVpnService",
		ProxyUpdatedNote: "android proxy.conf updated for libgnb.so\n",
		ApplyProxy:       writeAndroidProxyConf,
		RunCLI:           mynet.Run,
	})
}

func (a *mobileAgent) opsForLocalAPI(args []string) (any, error) {
	return embedded.CommandResult(args, a.runMynet)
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
	config.MigrateLegacyModeFile(homeDir)
	_ = logger.InitFromEnv()
	mynet.GNBProxySupported = func() (bool, string) {
		return true, "embedded libgnb.so (p2-route-proxy)"
	}
	_ = writeAndroidProxyConf()

	_ = embedded.SeedGateways(homeDir, defaultGateway, canonicalGatewayURL)

	a.homeDir = homeDir
	api := localapi.NewServer(localapi.Config{
		Listen: mynetd.DefaultLocalAPI,
	})
	api.Ops = a.opsForLocalAPI
	api.DeviceFingerprint = creds.DeviceFingerprint
	api.ProxyLoad = config.LoadProxyIntent
	api.ProxySave = config.SaveProxyIntent
	api.ProxySyncPlugin = proxysync.SyncPluginProxyFromPolicy
	api.ProxyPluginExits = proxysync.PluginExits
	api.SaveLoginSession = func(sess localapi.LoginSession) error {
		return a.control.Change(func() error {
			return creds.SaveCredential(&sess)
		})
	}
	api.GatewayStatus = func() map[string]any {
		return embedded.GatewayStatusMap(a.control.Status())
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
