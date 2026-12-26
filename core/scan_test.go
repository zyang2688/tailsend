package core

import (
	"context"
	"fmt"
	"net/netip"
	"sync"
	"testing"
	"testing/synctest"
	"time"
)

// 假的 tailnet：哪些机器在线、哪些开着 App，数一数每台被问了几次。
type fakeNet struct {
	mu     sync.Mutex
	peers  map[netip.Addr]tailPeer
	down   bool            // 拿不到 tailnet 状态
	app    map[string]bool // 地址 → 开着 App
	probes map[string]int
	favs   []Favorite
	s      *scanner
}

func newFakeNet(t *testing.T, favs ...Favorite) *fakeNet {
	f := &fakeNet{favs: favs, peers: map[netip.Addr]tailPeer{}, app: map[string]bool{}, probes: map[string]int{}}
	d := newDeviceList(func() {})
	f.s = &scanner{devices: d, announce: func() {},
		peers: func(context.Context) (map[netip.Addr]tailPeer, bool) {
			f.mu.Lock()
			defer f.mu.Unlock()
			out := map[netip.Addr]tailPeer{}
			for k, v := range f.peers {
				out[k] = v
			}
			return out, !f.down
		},
		favs: func() []Favorite { return f.favs },
		probe: func(_ context.Context, host string, port int, via, fav string) bool {
			f.mu.Lock()
			f.probes[host]++
			ok := f.app[host]
			f.mu.Unlock()
			if ok {
				d.seen(DeviceInfo{Alias: host}, "FP-"+host, address{Host: host, Port: port, Protocol: "https", Via: via}, fav)
			}
			return ok
		}}
	ctx, cancel := context.WithCancel(t.Context())
	t.Cleanup(cancel)
	go f.s.loop(ctx)
	return f
}

func (f *fakeNet) node(ip string, online, app bool) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.peers[netip.MustParseAddr(ip)] = tailPeer{name: "n" + ip[len(ip)-1:] + ".tail.example", online: online, own: true}
	f.app[ip] = app
}

// others：换成别人的（或者打了标签的）机器。
func (f *fakeNet) others(ip string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	p := f.peers[netip.MustParseAddr(ip)]
	p.own = false
	f.peers[netip.MustParseAddr(ip)] = p
}

// count：到现在问了几次，然后清零。
func (f *fakeNet) count(host string) int {
	f.mu.Lock()
	defer f.mu.Unlock()
	n := f.probes[host]
	f.probes[host] = 0
	return n
}

func (f *fakeNet) has(host string) bool {
	d, ok := f.s.devices.get("FP-" + host)
	return ok && d.Online
}

func TestScanQuiet(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f := newFakeNet(t)
		f.node("100.64.0.1", true, true)
		for i := 2; i <= 9; i++ {
			f.node(fmt.Sprintf("100.64.0.%d", i), true, false)
		}
		f.s.pass(t.Context(), true)
		for range 60 {
			time.Sleep(time.Minute)
			if !f.has("100.64.0.1") {
				t.Fatal("在线的设备不见了")
			}
		}
		if n := f.count("100.64.0.1"); n < 4 || n > 7 { // 以前是 120
			t.Errorf("认识的设备一小时问了 %d 次", n)
		}
		if n := f.count("100.64.0.2"); n < 3 || n > 5 {
			t.Errorf("没开 App 的机器一小时问了 %d 次", n)
		}
		// 后来打开了 App（没主动介绍自己）：最多一小时发现；点刷新马上发现
		f.node("100.64.0.2", true, true)
		f.s.pass(t.Context(), true)
		if !f.has("100.64.0.2") {
			t.Error("刷新没找到新打开的设备")
		}
	})
}

func TestScanAppQuit(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f := newFakeNet(t)
		f.node("100.64.0.1", true, true)
		f.s.pass(t.Context(), true)
		f.node("100.64.0.1", true, false) // App 退出，机器还在线
		time.Sleep(13 * time.Minute)
		if f.has("100.64.0.1") {
			t.Error("退出 13 分钟了还显示在线")
		}
		// 发送失败过的不用等 10 分钟
		f.node("100.64.0.1", true, true)
		f.s.pass(t.Context(), true)
		f.node("100.64.0.1", true, false)
		f.s.devices.doubt("FP-100.64.0.1")
		time.Sleep(3 * time.Minute)
		if f.has("100.64.0.1") {
			t.Error("发送失败后 3 分钟还显示在线")
		}
	})
}

func TestScanNodeOfflineAndBack(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f := newFakeNet(t)
		f.node("100.64.0.1", true, true)
		f.s.pass(t.Context(), true)
		f.node("100.64.0.1", false, false)
		f.count("100.64.0.1")
		time.Sleep(3 * time.Minute)
		if f.has("100.64.0.1") || f.count("100.64.0.1") != 0 {
			t.Error("机器离线：应该去掉，而且不去连它")
		}
		f.node("100.64.0.1", true, true)
		time.Sleep(31 * time.Second)
		if !f.has("100.64.0.1") {
			t.Error("重新上线后没有马上找到")
		}
		// tailscale 状态一时拿不到，不能把所有机器当成刚上线的再问一遍
		f.count("100.64.0.1")
		f.mu.Lock()
		f.down = true
		f.mu.Unlock()
		time.Sleep(time.Minute)
		f.mu.Lock()
		f.down = false
		f.mu.Unlock()
		time.Sleep(time.Minute)
		if n := f.count("100.64.0.1"); n != 0 || !f.has("100.64.0.1") {
			t.Errorf("状态断了一下就重新问了 %d 次", n)
		}
	})
}

func TestScanIdle(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f := newFakeNet(t)
		f.node("100.64.0.1", true, true)
		f.node("100.64.0.2", true, true)
		f.node("100.64.0.3", true, false)
		f.s.pass(t.Context(), true)
		f.s.setIdle(t.Context(), true)
		for _, ip := range []string{"100.64.0.1", "100.64.0.2", "100.64.0.3"} {
			f.count(ip)
		}
		time.Sleep(3 * time.Hour)
		if f.count("100.64.0.1")+f.count("100.64.0.3") != 0 {
			t.Error("省电时还在问")
		}
		f.node("100.64.0.2", true, false) // 锁屏期间退出了
		f.s.setIdle(t.Context(), false)
		if !f.has("100.64.0.1") || !f.has("100.64.0.2") {
			t.Error("亮屏时设备先消失了")
		}
		synctest.Wait()
		if f.count("100.64.0.1") != 1 {
			t.Error("亮屏后没有马上确认")
		}
		time.Sleep(90 * time.Second)
		if !f.has("100.64.0.1") || f.has("100.64.0.2") {
			t.Error("确认结果不对")
		}
		// 频繁亮屏锁屏不会每次都问
		f.count("100.64.0.1")
		for range 10 {
			f.s.setIdle(t.Context(), true)
			time.Sleep(20 * time.Second)
			f.s.setIdle(t.Context(), false)
			time.Sleep(5 * time.Second)
		}
		if n := f.count("100.64.0.1"); n != 0 {
			t.Errorf("4 分钟里反复亮屏问了 %d 次", n)
		}
	})
}

func TestScanLANOnly(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f := newFakeNet(t)
		set := func(on bool) {
			f.mu.Lock()
			f.down, f.app["192.168.1.9"] = true, on
			f.mu.Unlock()
		}
		set(true) // 锁屏了，收不到组播，但直接连得上
		f.s.devices.seen(DeviceInfo{}, "FP-192.168.1.9", address{Host: "192.168.1.9", Port: Port, Protocol: "https", Via: "lan"}, "")
		for range 20 {
			time.Sleep(time.Minute)
			if !f.has("192.168.1.9") {
				t.Fatal("局域网设备不见了")
			}
		}
		set(false)
		time.Sleep(3 * time.Minute)
		if f.has("192.168.1.9") {
			t.Error("关掉以后还显示在线")
		}
	})
}

func TestScanOthers(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f := newFakeNet(t, Favorite{Name: "服务器", Host: "100.64.0.8"})
		for _, ip := range []string{"100.64.0.7", "100.64.0.8"} {
			f.node(ip, true, true)
			f.others(ip)
		}
		f.s.devices.setFavorites(f.favs)
		f.s.pass(t.Context(), true)
		time.Sleep(time.Hour)
		f.s.pass(t.Context(), true)
		if n := f.count("100.64.0.7"); n != 0 {
			t.Errorf("别人的机器被问了 %d 次", n)
		}
		if !f.has("100.64.0.8") {
			t.Error("手动加了就应该能用")
		}
	})
}

func TestScanFavorites(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		f := newFakeNet(t, Favorite{Name: "平板", Host: "N1"}, Favorite{Name: "旧电脑", Host: "100.64.0.2"}, Favorite{Name: "局域网", Host: "192.168.1.5"})
		f.node("100.64.0.1", true, true)
		f.node("100.64.0.2", false, false)
		f.s.devices.setFavorites(f.favs)
		f.s.pass(t.Context(), false)
		time.Sleep(time.Hour)
		d, ok := f.s.devices.get("FP-100.64.0.1")
		if !ok || !d.Online || !d.Favorite || d.Alias != "平板" {
			t.Errorf("手动加的设备没对上：%+v", d)
		}
		if n := f.count("100.64.0.1"); n > 9 {
			t.Errorf("手动加的 tailnet 设备一小时问了 %d 次", n)
		}
		if n := f.count("100.64.0.2"); n != 0 {
			t.Errorf("离线的机器被问了 %d 次", n)
		}
		if n := f.count("192.168.1.5"); n < 100 {
			t.Errorf("局域网里手动加的只问了 %d 次", n)
		}
	})
}
