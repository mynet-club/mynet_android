package main

import "C"

import (
	"context"
	"encoding/json"
	"errors"
	"os"

	"unsafe"

	"github.com/mynet-club/mynet_agent/mobilebridge"
	"github.com/mynet-club/mynet_agent/mynet"
)

var utcRuntime mobilebridge.UTC

func agentLaunchDir(home, dir string) string { return mobilebridge.AgentLaunchDir(home, dir) }

// V2 returns -1 for refusal, 0 for ordinary 1 for a managed launch, 2 for explicit pause.
// The host supplies the buffer. No Go pointer or owned string escapes.
//
//export MynetUTCPrepareV2
func MynetUTCPrepareV2(dir, boot *C.char, managed, capable C.int, path *C.char, capacity C.int, gen *C.ulonglong, history *C.int) C.int {
	if dir == nil || boot == nil || path == nil || capacity <= 0 || gen == nil || history == nil {
		return -1
	}
	*gen, *history = 0, 0
	code, g, h := utcRuntime.Prepare(C.GoString(dir), C.GoString(boot), managed != 0, capable != 0, true, unsafe.Slice((*byte)(unsafe.Pointer(path)), int(capacity)))
	*gen = C.ulonglong(g)
	if h {
		*history = 1
	}
	return C.int(code)
}

//export MynetUTCTickV2
func MynetUTCTickV2(gen C.ulonglong, running C.int, stage *C.int) C.int {
	if stage == nil {
		return -1
	}
	state, step := utcRuntime.Tick(uint64(gen), running != 0)
	*stage = C.int(step)
	return C.int(state)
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
