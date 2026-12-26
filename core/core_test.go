package core

import (
	"encoding/json"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

type events struct {
	mu   sync.Mutex
	list []map[string]any
	ch   chan map[string]any
}

func newEvents() *events { return &events{ch: make(chan map[string]any, 256)} }

func (e *events) add(ev map[string]any) {
	e.mu.Lock()
	e.list = append(e.list, ev)
	e.mu.Unlock()
	e.ch <- ev
}

// wait 等一个满足条件的事件。
func (e *events) wait(t *testing.T, what string, ok func(map[string]any) bool) map[string]any {
	t.Helper()
	timeout := time.After(15 * time.Second)
	for {
		select {
		case ev := <-e.ch:
			if ok(ev) {
				return ev
			}
		case <-timeout:
			t.Fatalf("等不到 %s", what)
		}
	}
}

// testCore：不开局域网监听（53317 可能被电脑上的 LocalSend 占着），在 127.0.0.1 随机端口上收。
func testCore(t *testing.T, alias string, cfg Config) (*Engine, *events, int) {
	t.Helper()
	dir := t.TempDir()
	c, err := NewEngine(dir, nil)
	if err != nil {
		t.Fatal(err)
	}
	ev := newEvents()
	c.emitHook = ev.add
	cfg.Alias = alias
	cfg.LAN = false
	cfg.SaveDir = filepath.Join(dir, "save")
	data, _ := json.Marshal(cfg)
	if err := c.SetConfig(string(data)); err != nil {
		t.Fatal(err)
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	c.server.serve(ln)
	t.Cleanup(func() { ln.Close(); c.Close() })
	return c, ev, ln.Addr().(*net.TCPAddr).Port
}

// know：让 a 知道 b 在哪（相当于发现了它）。
func know(t *testing.T, a, b *Engine, port int) string {
	t.Helper()
	info := b.info()
	a.devices.seen(info, b.id.fingerprint, address{Host: "127.0.0.1", Port: port, Protocol: "https", Via: "lan"}, "")
	return b.id.fingerprint
}

func TestSendFileAndText(t *testing.T) {
	a, aev, _ := testCore(t, "A", Config{})
	b, bev, bport := testCore(t, "B", Config{AutoAccept: true})
	key := know(t, a, b, bport)

	src := filepath.Join(t.TempDir(), "照片.png")
	content := strings.Repeat("tailsend", 100000)
	os.WriteFile(src, []byte(content), 0o644)
	files, _ := json.Marshal([]OutFile{{Name: "照片.png", Mime: "image/png", Path: src}})
	if _, err := a.Send(key, string(files), ""); err != nil {
		t.Fatal(err)
	}
	got := bev.wait(t, "收到文件", func(ev map[string]any) bool { return ev["type"] == "received" })
	data, err := os.ReadFile(got["path"].(string))
	if err != nil || string(data) != content {
		t.Fatalf("文件内容不对：%v", err)
	}
	if got["name"] != "照片.png" || got["from"] != "A" {
		t.Fatalf("事件不对：%v", got)
	}
	aev.wait(t, "发送完成", func(ev map[string]any) bool { return ev["type"] == "send" && ev["state"] == "done" })

	// 再发一次同名的，不能覆盖
	files, _ = json.Marshal([]OutFile{{Name: "照片.png", Mime: "image/png", Path: src}})
	a.Send(key, string(files), "")
	got = bev.wait(t, "第二个文件", func(ev map[string]any) bool { return ev["type"] == "received" })
	if filepath.Base(got["path"].(string)) != "照片 (1).png" {
		t.Fatalf("同名文件：%v", got["path"])
	}

	a.SendText(key, "你好，平板", "")
	msg := bev.wait(t, "文字消息", func(ev map[string]any) bool { return ev["type"] == "message" })
	if msg["text"] != "你好，平板" {
		t.Fatalf("消息不对：%v", msg)
	}
	aev.wait(t, "消息发完", func(ev map[string]any) bool {
		return ev["type"] == "send" && ev["state"] == "done" && ev["text"] == true
	})

	// b 应该从 prepare-upload 里认识了 a
	if _, ok := b.devices.get(a.id.fingerprint); !ok {
		t.Fatal("接收方没记下发送方")
	}
}

func TestAskAndReject(t *testing.T) {
	a, aev, _ := testCore(t, "A", Config{})
	b, bev, bport := testCore(t, "B", Config{})
	key := know(t, a, b, bport)
	src := filepath.Join(t.TempDir(), "a.txt")
	os.WriteFile(src, []byte("hello"), 0o644)
	files, _ := json.Marshal([]OutFile{{Name: "a.txt", Mime: "text/plain", Path: src}})

	a.Send(key, string(files), "")
	req := bev.wait(t, "收文件请求", func(ev map[string]any) bool { return ev["type"] == "request" })
	b.Respond(req["id"].(string), false)
	fail := aev.wait(t, "被拒绝", func(ev map[string]any) bool { return ev["type"] == "send" && ev["state"] == "failed" })
	if !strings.Contains(fail["error"].(string), "拒绝") {
		t.Fatalf("错误：%v", fail["error"])
	}

	a.Send(key, string(files), "")
	req = bev.wait(t, "第二次请求", func(ev map[string]any) bool { return ev["type"] == "request" })
	b.Respond(req["id"].(string), true)
	bev.wait(t, "收到", func(ev map[string]any) bool { return ev["type"] == "received" })
	aev.wait(t, "发完", func(ev map[string]any) bool { return ev["type"] == "send" && ev["state"] == "done" })
}

func TestPin(t *testing.T) {
	a, aev, _ := testCore(t, "A", Config{})
	b, _, bport := testCore(t, "B", Config{AutoAccept: true, PIN: "1234"})
	key := know(t, a, b, bport)

	a.SendText(key, "hi", "")
	ev := aev.wait(t, "要 PIN", func(ev map[string]any) bool { return ev["type"] == "send" && ev["state"] == "failed" })
	if ev["needPin"] != true {
		t.Fatalf("应该提示要 PIN：%v", ev)
	}
	for i := 0; i < 3; i++ {
		a.SendText(key, "hi", "0000")
		aev.wait(t, "PIN 错", func(ev map[string]any) bool { return ev["type"] == "send" && ev["state"] == "failed" })
	}
	a.SendText(key, "hi", "1234") // 错满 3 次，对的也不收了
	ev = aev.wait(t, "被锁", func(ev map[string]any) bool { return ev["type"] == "send" && ev["state"] == "failed" })
	if !strings.Contains(ev["error"].(string), "太多次") {
		t.Fatalf("应该被锁：%v", ev["error"])
	}
}

func TestFingerprintPinned(t *testing.T) {
	a, aev, _ := testCore(t, "A", Config{})
	b, _, bport := testCore(t, "B", Config{AutoAccept: true})
	// a 以为这个地址上是另一台设备
	a.devices.seen(b.info(), "AAAA", address{Host: "127.0.0.1", Port: bport, Protocol: "https", Via: "lan"}, "")
	a.SendText("AAAA", "hi", "")
	ev := aev.wait(t, "指纹不对", func(ev map[string]any) bool { return ev["type"] == "send" && ev["state"] == "failed" })
	if !strings.Contains(ev["error"].(string), "指纹") {
		t.Fatalf("错误：%v", ev["error"])
	}
}

func TestSafeName(t *testing.T) {
	for in, want := range map[string]string{"../../etc/passwd": "passwd", `a\b\c.txt`: "c.txt", "": "file", "..": "file", "a?b.jpg": "a_b.jpg"} {
		if got := safeName(in); got != want {
			t.Errorf("safeName(%q) = %q，想要 %q", in, got, want)
		}
	}
}

// TestLANNoDeadlock：开局域网（监听 + 组播）时不能卡住。以前 applyLAN 拿着锁建 discovery，
// discovery 一建好就公告、要读设置，又去拿同一把锁，整个 App 卡死。
func TestLANNoDeadlock(t *testing.T) {
	c, err := NewEngine(t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	free, _ := net.Listen("tcp", "127.0.0.1:0")
	c.lanPort = free.Addr().(*net.TCPAddr).Port
	free.Close()
	done := make(chan string, 1)
	go func() {
		c.SetConfig(`{"alias":"T","lan":true}`)
		done <- c.Status()
	}()
	select {
	case st := <-done:
		if !strings.Contains(st, `"lan":true`) {
			t.Fatalf("局域网没开起来：%s", st)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("SetConfig / Status 卡住了")
	}
	c.SetConfig(`{"alias":"T","lan":false}`)
	if strings.Contains(c.Status(), `"lan":true`) {
		t.Fatal("局域网没关掉")
	}
}

// TestAutoAcceptTailnetOnly：“仅 tailnet 自动接收”按连接从哪个监听口进来判断。
func TestAutoAcceptTailnetOnly(t *testing.T) {
	a, _, _ := testCore(t, "A", Config{})
	b, bev, lanPort := testCore(t, "B", Config{AutoAcceptTailnet: true})
	tln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer tln.Close()
	b.server.serveTailnet(tln) // 假装这是 tailnet 上的监听
	tailPort := tln.Addr().(*net.TCPAddr).Port

	src := filepath.Join(t.TempDir(), "a.txt")
	os.WriteFile(src, []byte("hello"), 0o644)
	files, _ := json.Marshal([]OutFile{{Name: "a.txt", Mime: "text/plain", Path: src}})

	// 从局域网口进来：要问
	know(t, a, b, lanPort)
	a.Send(b.id.fingerprint, string(files), "")
	req := bev.wait(t, "局域网的请求", func(ev map[string]any) bool { return ev["type"] == "request" })
	if req["auto"] == true || req["via"] != "lan" {
		t.Fatalf("局域网进来的不该自动收：%v", req)
	}
	b.Respond(req["id"].(string), false)

	// 从 tailnet 口进来，但是别人的机器（或者打了标签）：也要问，而且不记进信任表
	own := false
	b.peersHook = func() map[netip.Addr]tailPeer {
		return map[netip.Addr]tailPeer{netip.MustParseAddr("127.0.0.1"): {name: "a", online: true, own: own}}
	}
	a.devices.byKey = map[string]*Device{}
	know(t, a, b, tailPort)
	a.Send(b.id.fingerprint, string(files), "")
	req = bev.wait(t, "别人的请求", func(ev map[string]any) bool { return ev["type"] == "request" })
	if req["auto"] == true || req["via"] != "tailnet" || req["trusted"] == true || b.trusted.has(a.id.fingerprint) {
		t.Fatalf("tailnet 里别人的机器不该自动收：%v", req)
	}
	b.Respond(req["id"].(string), false)
	bev.wait(t, "拒绝完", func(ev map[string]any) bool { return ev["type"] == "receive" && ev["state"] == "rejected" })

	// 自己的机器：直接收
	own = true
	a.Send(b.id.fingerprint, string(files), "")
	req = bev.wait(t, "自己的请求", func(ev map[string]any) bool { return ev["type"] == "request" })
	if req["auto"] != true || req["via"] != "tailnet" || !b.trusted.has(a.id.fingerprint) {
		t.Fatalf("自己的机器应该自动收：%v", req)
	}
	bev.wait(t, "收到", func(ev map[string]any) bool { return ev["type"] == "received" })
}

// TestTrustedOverLAN：在 tailnet 上见过的设备，从局域网发来也自动收；没见过的还是要问。
func TestTrustedOverLAN(t *testing.T) {
	a, aev, _ := testCore(t, "A", Config{})
	b, bev, bport := testCore(t, "B", Config{AutoAcceptTailnet: true})
	fp := know(t, a, b, bport)
	files := sendTestFile(t)

	// 还没在 tailnet 上见过：要问
	a.Send(fp, files, "")
	bev.wait(t, "请求", func(ev map[string]any) bool { return ev["type"] == "request" && ev["auto"] != true })
	b.CancelReceive()
	aev.wait(t, "发送结束", func(ev map[string]any) bool {
		s := ev["state"]
		return ev["type"] == "send" && (s == "failed" || s == "canceled" || s == "done")
	})

	// 在 tailnet 上见过之后（这里直接记），局域网来的直接收
	b.trusted.add(a.id.fingerprint)
	if !loadTrusted(b.dir).has(a.id.fingerprint) {
		t.Fatal("信任表没存下来")
	}
	a.Send(fp, files, "")
	ev := aev.wait(t, "发完", func(ev map[string]any) bool {
		s := ev["state"]
		return ev["type"] == "send" && (s == "done" || s == "failed")
	})
	if ev["state"] != "done" {
		t.Fatalf("应该自动收：%v", ev)
	}
}

func sendTestFile(t *testing.T) string {
	src := filepath.Join(t.TempDir(), "a.txt")
	os.WriteFile(src, []byte("hello"), 0o644)
	files, _ := json.Marshal([]OutFile{{Name: "a.txt", Mime: "text/plain", Path: src}})
	return string(files)
}
