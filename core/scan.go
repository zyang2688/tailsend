package core

import (
	"context"
	"net/netip"
	"strings"
	"sync"
	"time"
)

// 定期找设备。要点是省电：tailnet 里和一台机器通一次话，WireGuard 就会每 3 秒互发心跳，45 秒没动静才停。
// 以前每 30 秒把所有在线的机器都问一遍，等于让每条连接永远停不下来。现在：
//   - 只自动找自己的机器（同一个用户、没打标签）；
//   - 机器在不在线看 tailscale 自己的状态（不产生对端流量），在线就算认识的设备还在；
//   - 认识的设备隔 recheckEvery 才真的问一次，防止对方只退出了 App。局域网里有回应、对方来问过我们，也算问过；
//   - 没开 LocalSend 的机器越问越稀；刚上线的、用户点了刷新的马上问。
// 对方打开 App 时会主动来介绍自己（/register），所以问得稀也能很快发现新打开的设备。

const (
	scanEvery     = 30 * time.Second
	recheckEvery  = 10 * time.Minute // 要明显大于 45 秒，连接才有机会歇下来
	lanCheckAfter = 75 * time.Second // 只在局域网里的设备这么久没回应公告，就直接问一次（比如对方锁屏收不到组播）
	graceOnWake   = 45 * time.Second // 从省电恢复时，给已有的设备留这么久重新确认
	forceGap      = 5 * time.Second  // 连着点刷新只算一次
	passTimeout   = 20 * time.Second
)

// 没开 LocalSend 的机器：第几次没问到，就隔多久再问
var retryAfter = []time.Duration{time.Minute, 10 * time.Minute, 30 * time.Minute, time.Hour}

// tailPeer：tailnet 里的另一台机器。
type tailPeer struct {
	name   string // DNSName，不带末尾的点
	online bool
	own    bool // 自己的机器：同一个用户、没打标签。别人的机器和服务器不自动扫，要用就手动添加
}

type target struct {
	host    string
	port    int
	via     string
	favHost string
	online  bool
}

func (t target) id() string { return t.via + "|" + t.host + "|" + t.favHost }

type probeState struct {
	online bool
	fails  int
	next   time.Time
}

type scanner struct {
	devices  *deviceList
	peers    func(context.Context) (map[netip.Addr]tailPeer, bool) // 第二个值：拿没拿到 tailnet 的状态
	favs     func() []Favorite
	probe    func(ctx context.Context, host string, port int, via, favHost string) bool
	announce func()

	passMu    sync.Mutex // 一次只跑一轮
	states    map[string]*probeState
	lastForce time.Time

	mu   sync.Mutex
	idle bool
}

func (s *scanner) isIdle() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.idle
}

func (s *scanner) loop(ctx context.Context) {
	tick := time.NewTicker(scanEvery)
	defer tick.Stop()
	for n := 1; ; n++ {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
		if s.isIdle() {
			continue
		}
		if n%2 == 0 {
			s.announce()
		}
		s.pass(ctx, false)
		if !s.isIdle() { // 这轮中途锁屏了就别删，亮屏时再说
			s.devices.expire()
		}
	}
}

// setIdle：省电模式。停掉定时的公告、扫描和“太久没见就去掉”，收文件不受影响。
// 恢复时马上找一轮；已有的设备先留着，等重新确认，免得一亮屏先消失再出现。
func (s *scanner) setIdle(ctx context.Context, idle bool) {
	s.mu.Lock()
	changed := s.idle != idle
	if changed && !idle {
		s.devices.grace(graceOnWake)
	}
	s.idle = idle
	s.mu.Unlock()
	if changed && !idle {
		s.announce()
		go s.pass(ctx, false)
	}
}

// pass 找一轮。force：不管问过没有，在线的都问一遍（用户点了刷新、刚连上 tailnet）。
func (s *scanner) pass(ctx context.Context, force bool) {
	s.passMu.Lock()
	defer s.passMu.Unlock()
	if force && !s.lastForce.IsZero() && time.Since(s.lastForce) < forceGap {
		force = false
	}
	ctx, cancel := context.WithTimeout(ctx, passTimeout)
	defer cancel()

	peers, ok := s.peers(ctx)
	var list []target
	for ip, p := range peers {
		if !p.own || !ip.Is4() {
			continue
		}
		list = append(list, target{host: ip.String(), port: Port, via: "tailnet", online: p.online})
	}
	var due []target
	for _, f := range s.favs() {
		t := target{host: f.Host, port: portOr(f.Port), via: "manual", favHost: f.Host}
		if ip, p, found := findPeer(peers, f.Host); found {
			t.host, t.online = ip.String(), p.online
			list = append(list, t)
		} else {
			due = append(due, t) // 不在 tailnet 里，没有现成的状态可看，每轮都问（不涉及 tailnet 心跳）
		}
	}
	if ok {
		due = append(due, s.plan(list, force)...)
	}
	due = append(due, s.devices.quietLAN(lanCheckAfter)...)

	results := make([]bool, len(due))
	var wg sync.WaitGroup
	for i, t := range due {
		wg.Go(func() { results[i] = s.probe(ctx, t.host, t.port, t.via, t.favHost) })
	}
	wg.Wait()
	for i, t := range due {
		st := s.states[t.id()]
		if st == nil {
			continue
		}
		if _, known := s.devices.heard(t.host, t.via); results[i] || known {
			st.fails, st.next = 0, time.Time{} // 认识的设备没问到：下一轮接着问，两分钟都没有就过期
		} else {
			st.next = time.Now().Add(retryAfter[min(st.fails, len(retryAfter)-1)])
			st.fails++
		}
	}
	if force {
		s.lastForce = time.Now()
	}
}

// plan：tailnet 里的机器这一轮要问哪些；在线、最近问过的只续上，不问。
func (s *scanner) plan(list []target, force bool) []target {
	old := s.states
	s.states = make(map[string]*probeState, len(list))
	var due []target
	asked := map[string]bool{}
	for _, t := range list {
		st := old[t.id()]
		if st == nil {
			st = &probeState{}
		}
		s.states[t.id()] = st
		appeared := t.online && !st.online
		st.online = t.online
		if appeared {
			st.fails, st.next = 0, time.Time{}
		}
		if !t.online {
			if force && t.favHost != "" { // 手动加的：状态可能慢一步，用户点了刷新就试一次
				due = append(due, t)
			}
			continue
		}
		heard, known := s.devices.heard(t.host, t.via)
		switch {
		case known && asked[t.host]: // 手动加的又在 tailnet 里：这轮已经问了，下一轮再续
		case force, known && time.Since(heard) >= recheckEvery, !known && !time.Now().Before(st.next):
			due = append(due, t)
			asked[t.host] = true
		case known:
			s.devices.touch(t.host)
		}
	}
	return due
}

// findPeer：手动加的地址是不是 tailnet 里的机器（IP、短名字、完整名字都认）。
func findPeer(peers map[netip.Addr]tailPeer, host string) (netip.Addr, tailPeer, bool) {
	host = strings.TrimSuffix(strings.ToLower(host), ".")
	if ip, err := netip.ParseAddr(strings.Trim(host, "[]")); err == nil {
		p, ok := peers[ip]
		return ip, p, ok
	}
	for ip, p := range peers {
		name := strings.ToLower(p.name)
		if ip.Is4() && name != "" && (name == host || strings.SplitN(name, ".", 2)[0] == host) {
			return ip, p, true
		}
	}
	return netip.Addr{}, tailPeer{}, false
}
