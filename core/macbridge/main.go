// macbridge 把 core 编成 C 库给电脑版用：Mac（Swift）是 go build -buildmode=c-archive，Linux（Python）是 c-shared。
// 字符串一律是 UTF-8 的 C 字符串；返回的字符串要用 ts_free 释放。
package main

/*
#include <stdlib.h>
typedef void (*ts_event_cb)(const char *event);
static void ts_call(ts_event_cb cb, const char *event) { if (cb) cb(event); }
*/
import "C"

import (
	"encoding/json"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"unsafe"

	"tailsend/core"
)

var (
	mu      sync.Mutex
	engine  *core.Engine
	cb      C.ts_event_cb
	saveDir string
)

// macPlatform：电脑上的 Platform。网卡用 Go 自己读的，收到的文件直接写进保存目录。
type macPlatform struct{}

func (macPlatform) Interfaces() string { return "" }
func (macPlatform) Bind(int32)         {}
func (macPlatform) Lookup(host string) (string, error) {
	addrs, err := net.LookupHost(host)
	return strings.Join(addrs, ","), err
}

func (macPlatform) OnEvent(event string) {
	mu.Lock()
	f := cb
	mu.Unlock()
	s := C.CString(event)
	C.ts_call(f, s)
	C.free(unsafe.Pointer(s))
}

func (macPlatform) OpenOutput(name, mime string) (string, error) {
	mu.Lock()
	dir := saveDir
	mu.Unlock()
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", err
	}
	path := uniquePath(dir, name)
	f, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644)
	if err != nil {
		return "", err
	}
	fd, err := syscall.Dup(int(f.Fd())) // core 那边接手这个 fd，写完自己关
	f.Close()
	if err != nil {
		os.Remove(path)
		return "", err
	}
	out, _ := json.Marshal(map[string]any{"fd": fd, "id": path, "name": filepath.Base(path)})
	return string(out), nil
}

func (macPlatform) CloseOutput(id string, ok bool) {
	if !ok {
		os.Remove(id)
	}
}

func uniquePath(dir, name string) string {
	ext := filepath.Ext(name)
	base := strings.TrimSuffix(name, ext)
	path := filepath.Join(dir, name)
	for i := 1; ; i++ {
		if _, err := os.Stat(path); os.IsNotExist(err) {
			return path
		}
		path = filepath.Join(dir, fmt.Sprintf("%s (%d)%s", base, i, ext))
	}
}

func cstr(s string) *C.char { return C.CString(s) }

func errJSON(err error) *C.char {
	text, _ := json.Marshal(map[string]string{"error": err.Error()})
	return cstr(string(text))
}

//export ts_start
func ts_start(dir, downloads *C.char, callback C.ts_event_cb) *C.char {
	mu.Lock()
	cb = callback
	saveDir = C.GoString(downloads)
	mu.Unlock()
	e, err := core.NewEngine(C.GoString(dir), macPlatform{})
	if err != nil {
		return errJSON(err)
	}
	e.SetSystemTailnet(true)
	mu.Lock()
	engine = e
	mu.Unlock()
	return cstr(`{"ok":true}`)
}

//export ts_free
func ts_free(p *C.char) { C.free(unsafe.Pointer(p)) }

func eng() *core.Engine {
	mu.Lock()
	defer mu.Unlock()
	return engine
}

//export ts_set_config
func ts_set_config(cfg *C.char) *C.char {
	if err := eng().SetConfig(C.GoString(cfg)); err != nil {
		return errJSON(err)
	}
	return cstr(`{"ok":true}`)
}

//export ts_set_save_dir
func ts_set_save_dir(dir *C.char) {
	mu.Lock()
	saveDir = C.GoString(dir)
	mu.Unlock()
}

//export ts_status
func ts_status() *C.char { return cstr(eng().Status()) }

//export ts_devices
func ts_devices() *C.char { return cstr(eng().Devices()) }

//export ts_fingerprint
func ts_fingerprint() *C.char { return cstr(eng().Fingerprint()) }

//export ts_refresh
func ts_refresh() { eng().Refresh() }

// ts_send：files 是 [{"name","mime","path"}] 的 JSON。返回 {"id":...} 或 {"error":...}。
//
//export ts_send
func ts_send(key, files, pin *C.char) *C.char {
	id, err := eng().Send(C.GoString(key), C.GoString(files), C.GoString(pin))
	if err != nil {
		return errJSON(err)
	}
	text, _ := json.Marshal(map[string]string{"id": id})
	return cstr(string(text))
}

//export ts_send_text
func ts_send_text(key, text, pin *C.char) *C.char {
	id, err := eng().SendText(C.GoString(key), C.GoString(text), C.GoString(pin))
	if err != nil {
		return errJSON(err)
	}
	out, _ := json.Marshal(map[string]string{"id": id})
	return cstr(string(out))
}

//export ts_cancel_send
func ts_cancel_send(id *C.char) { eng().CancelSend(C.GoString(id)) }

//export ts_respond
func ts_respond(id *C.char, accept C.int) { eng().Respond(C.GoString(id), accept != 0) }

//export ts_cancel_receive
func ts_cancel_receive() { eng().CancelReceive() }

func main() {}
