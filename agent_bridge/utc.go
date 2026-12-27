package main

import "C"

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"unsafe"

	"github.com/mynet-club/mynet_agent/mynet"
	"github.com/mynet-club/mynet_agent/mynet/utc/session"
)

var utcRuntime mynet.EmbeddedRuntime

// GNB resolves the Android app home with realpath. Keep the Agent spelling
// for its identity and state hashes. Only the home prefix may differ.
func agentLaunchDir(home, dir string) string {
	if !filepath.IsAbs(home) || filepath.Clean(home) != home || filepath.Clean(dir) != dir {
		return dir
	}
	root, err := filepath.EvalSymlinks(home)
	if err != nil || root == home {
		return dir
	}
	rel, err := filepath.Rel(root, dir)
	if err != nil || rel != filepath.Join("conf", "online", filepath.Base(dir)) {
		return dir
	}
	candidate := filepath.Join(home, rel)
	canonical, err := filepath.EvalSymlinks(candidate)
	if err != nil || canonical != dir {
		return dir
	}
	a, e := os.Stat(candidate)
	b, f := os.Stat(dir)
	if e != nil || f != nil || !a.IsDir() || !os.SameFile(a, b) {
		return dir
	}
	return candidate
}

// V2 returns -1 for refusal, 0 for ordinary 1 for a managed launch, 2 for explicit pause.
// The host supplies the buffer. No Go pointer or owned string escapes.
//
//export MynetUTCPrepareV2
func MynetUTCPrepareV2(dir, boot *C.char, managed, capable C.int, path *C.char, capacity C.int, gen *C.ulonglong, history *C.int) C.int {
	if dir == nil || boot == nil || path == nil || capacity <= 0 || gen == nil || history == nil {
		return -1
	}
	*path, *gen, *history = 0, 0, 0
	plan, err := utcRuntime.PrepareAndroid(agentLaunchDir(os.Getenv("MYNET_HOME"), C.GoString(dir)), C.GoString(boot), managed != 0, capable != 0)
	if plan.History {
		*history = 1
	}
	if err != nil {
		return -1
	}
	if plan.Paused {
		return 2
	}
	if plan.Generation == 0 {
		return 0
	}
	if len(plan.ConfigPath) >= int(capacity) {
		utcRuntime.Stop(plan.Generation)
		return -1
	}
	copy(unsafe.Slice((*byte)(unsafe.Pointer(path)), int(capacity)), plan.ConfigPath+"\x00")
	*gen = C.ulonglong(plan.Generation)
	return 1
}

//export MynetUTCTickV2
func MynetUTCTickV2(gen C.ulonglong, running C.int, stage *C.int) C.int {
	if stage == nil {
		return -1
	}
	result := utcRuntime.Tick(uint64(gen), running != 0)
	*stage = C.int(result.Stage)
	switch result.State {
	case session.Ready:
		return 1
	case session.Waiting:
		return 0
	default:
		return -1
	}
}

//export MynetUTCStopV2
func MynetUTCStopV2(gen C.ulonglong) { utcRuntime.Stop(uint64(gen)) }

//export MynetUTCSettings
func MynetUTCSettings(input *C.char) *C.char {
	arg := C.GoString(input)
	if arg == "local_status" {
		m, err := mynet.ActiveEmbeddedUTC()
		if err != nil {
			return errResp("请先绑定在线节点")
		}
		status := m.LocalStatus()
		return toCJSON(map[string]any{"ok": m.Current(), "node": m.Node, "status": status})
	}
	var resp map[string]any
	err := globalAgent.control.WithSession(func(ctx context.Context) error {
		m, err := mynet.ActiveEmbeddedUTCContext(ctx)
		if err != nil {
			return err
		}
		if arg == "" {
			settings, e := m.Settings()
			if e != nil {
				return e
			}
			resp = map[string]any{"ok": true, "node": m.Node, "tenant": m.Tenant, "account": m.Account, "settings": settings}
			return nil
		}
		var req mynet.UTCSettingsChange
		if json.Unmarshal([]byte(arg), &req) != nil {
			return errors.New("无效的 UTC 设置")
		}
		if e := m.ApplySettings(req); e != nil {
			return e
		}
		resp = map[string]any{"ok": true}
		return nil
	})
	if err != nil {
		var pe *os.PathError
		if errors.As(err, &pe) {
			return errResp("无法写入节点的 UTC 配置")
		}
		return errResp(err.Error())
	}
	return toCJSON(resp)
}
