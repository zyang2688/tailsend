package core

// 内置的 Tailscale：用 tsnet 在进程内加入 tailnet（不占系统 VPN），支持自己搭的 Headscale。
// 大部分照搬 hub-ui-android/core/core.go。

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/netmon"
	"tailscale.com/net/tsaddr"
	"tailscale.com/tsnet"
)

type tailnet struct {
	dir      string
	onState  func()
	onListen func(net.Listener) // 连上后在 tailnet 上开的监听交给服务端

	mu      sync.Mutex
	srv     *tsnet.Server
	cancel  context.CancelFunc
	state   string // off | starting | login | approval | running | stopped
	authURL string
	errText string
	ln      net.Listener
}

type iface struct {
	Name         string   `json:"name"`
	Index        int      `json:"index"`
	MTU          int      `json:"mtu"`
	Up           bool     `json:"up"`
	Loopback     bool     `json:"loopback"`
	PointToPoint bool     `json:"p2p"`
	Multicast    bool     `json:"multicast"`
	Addrs        []string `json:"addrs"` // CIDR
}

func parseInterfaces(text string) ([]netmon.Interface, error) {
	var list []iface
	if err := json.Unmarshal([]byte(text), &list); err != nil {
		return nil, err
	}
	out := make([]netmon.Interface, 0, len(list))
	for _, item := range list {
		ni := &net.Interface{Index: item.Index, MTU: item.MTU, Name: item.Name}
		if item.Up {
			ni.Flags |= net.FlagUp | net.FlagRunning
		}
		if item.Loopback {
			ni.Flags |= net.FlagLoopback
		}
		if item.PointToPoint {
			ni.Flags |= net.FlagPointToPoint
		}
		if item.Multicast {
			ni.Flags |= net.FlagMulticast
		}
		addrs := []net.Addr{} // 非 nil：告诉 netmon 不要再去问系统
		for _, text := range item.Addrs {
			if prefix, err := netip.ParsePrefix(text); err == nil {
				ip := prefix.Addr().WithZone("")
				addrs = append(addrs, &net.IPNet{IP: ip.AsSlice(), Mask: net.CIDRMask(prefix.Bits(), ip.BitLen())})
			}
		}
		out = append(out, netmon.Interface{Interface: ni, AltAddrs: addrs})
	}
	return out, nil
}

func (t *tailnet) registered() bool {
	_, err := os.Stat(filepath.Join(t.dir, "registered"))
	return err == nil
}

func (t *tailnet) start(controlURL, key, hostname string) error {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.closeLocked()
	if !t.registeredLocked() {
		// 还没登录成功过：清掉上次半截的登录状态，免得沿用上次的控制服务器
		os.RemoveAll(t.dir)
	}
	if err := os.MkdirAll(t.dir, 0o700); err != nil {
		return err
	}
	srv := &tsnet.Server{Dir: t.dir, ControlURL: controlURL, AuthKey: strings.TrimSpace(key), Hostname: hostname, UserLogf: func(string, ...any) {}}
	ctx, cancel := context.WithCancel(context.Background())
	t.srv, t.cancel, t.state, t.authURL, t.errText = srv, cancel, "starting", "", ""
	go t.run(ctx, srv)
	return nil
}

func (t *tailnet) set(srv *tsnet.Server, change func()) {
	t.mu.Lock()
	if t.srv != srv {
		t.mu.Unlock()
		return
	}
	change()
	t.mu.Unlock()
	if t.onState != nil {
		t.onState()
	}
}

func (t *tailnet) run(ctx context.Context, srv *tsnet.Server) {
	fail := func(err error) {
		if ctx.Err() == nil {
			t.set(srv, func() { t.state, t.errText = "stopped", err.Error() })
		}
	}
	if err := srv.Start(); err != nil {
		fail(err)
		return
	}
	lc, err := srv.LocalClient()
	if err != nil {
		fail(err)
		return
	}
	for ctx.Err() == nil {
		watcher, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState)
		if err != nil {
			fail(err)
			return
		}
		for {
			n, err := watcher.Next()
			if err != nil {
				break
			}
			listen := false
			t.set(srv, func() {
				if n.ErrMessage != nil && *n.ErrMessage != "" {
					t.errText = *n.ErrMessage
				}
				if n.BrowseToURL != nil {
					t.authURL = *n.BrowseToURL
				}
				if n.State == nil {
					return
				}
				switch *n.State {
				case ipn.Running:
					t.state, t.errText, t.authURL = "running", "", ""
					os.WriteFile(filepath.Join(t.dir, "registered"), nil, 0o600)
					listen = t.ln == nil
				case ipn.NeedsLogin:
					t.state = "login"
				case ipn.NeedsMachineAuth:
					t.state = "approval"
				case ipn.Stopped:
					t.state = "stopped"
				default:
					t.state = "starting"
				}
			})
			if listen {
				t.listen(srv)
			}
		}
		watcher.Close()
		select {
		case <-ctx.Done():
		case <-time.After(time.Second):
		}
	}
}

// listen：在 tailnet 地址上开 LocalSend 端口，别的机器经 tailnet 发来的文件从这里进。
func (t *tailnet) listen(srv *tsnet.Server) {
	ln, err := srv.Listen("tcp", fmt.Sprintf(":%d", Port))
	if err != nil {
		t.set(srv, func() { t.errText = "tailnet 端口打不开：" + err.Error() })
		return
	}
	t.mu.Lock()
	if t.srv != srv {
		t.mu.Unlock()
		ln.Close()
		return
	}
	t.ln = ln
	t.mu.Unlock()
	if t.onListen != nil {
		t.onListen(ln)
	}
}

type peer struct {
	Name   string `json:"name"`
	IP     string `json:"ip"`
	OS     string `json:"os"`
	Online bool   `json:"online"`
	Direct bool   `json:"direct"`
}

func (t *tailnet) running() (*tsnet.Server, bool) {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.srv, t.state == "running" && t.srv != nil
}

// status：state、authURL、error、ip、name、peers。
func (t *tailnet) status() map[string]any {
	t.mu.Lock()
	out := map[string]any{"state": t.state, "authURL": t.authURL, "error": t.errText, "registered": t.registeredLocked()}
	t.mu.Unlock()
	srv, ok := t.running()
	if !ok {
		return out
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	st, err := statusOf(ctx, srv)
	if err != nil || st.Self == nil {
		return out
	}
	if len(st.Self.TailscaleIPs) > 0 {
		out["ip"] = st.Self.TailscaleIPs[0].String()
	}
	out["name"] = strings.SplitN(st.Self.DNSName, ".", 2)[0]
	peers := []peer{}
	for _, p := range st.Peer {
		item := peer{Name: strings.SplitN(p.DNSName, ".", 2)[0], OS: p.OS, Online: p.Online, Direct: p.CurAddr != ""}
		if len(p.TailscaleIPs) > 0 {
			item.IP = p.TailscaleIPs[0].String()
		}
		peers = append(peers, item)
	}
	out["peers"] = peers
	return out
}

func (t *tailnet) registeredLocked() bool {
	_, err := os.Stat(filepath.Join(t.dir, "registered"))
	return err == nil
}

func statusOf(ctx context.Context, srv *tsnet.Server) (*ipnstate.Status, error) {
	lc, err := srv.LocalClient()
	if err != nil {
		return nil, err
	}
	return lc.Status(ctx)
}

// peers：其他机器的 tailnet 地址、名字和在不在线。第二个值：拿没拿到状态。
func (t *tailnet) peers(ctx context.Context) (map[netip.Addr]tailPeer, bool) {
	srv, ok := t.running()
	if !ok {
		return nil, false
	}
	st, err := statusOf(ctx, srv)
	if err != nil || st.Self == nil {
		return nil, false
	}
	out := map[netip.Addr]tailPeer{}
	for _, p := range st.Peer {
		own := p.UserID == st.Self.UserID && (p.Tags == nil || p.Tags.Len() == 0)
		for _, ip := range p.TailscaleIPs {
			out[ip] = tailPeer{name: strings.TrimSuffix(p.DNSName, "."), online: p.Online, own: own}
		}
	}
	return out, true
}

func (t *tailnet) networkChanged(route string, moved bool) {
	setDefaultRoute(route)
	t.mu.Lock()
	srv, active := t.srv, t.state != "off"
	t.mu.Unlock()
	if srv == nil || !active {
		return
	}
	defer func() { recover() }() // 还没启动完时 Sys() 里是空的
	if mon, ok := srv.Sys().NetMon.GetOK(); ok {
		mon.InjectEvent()
	}
	if ms, ok := srv.Sys().MagicSock.GetOK(); ok && moved && route != "" {
		ms.Rebind()
		ms.ReSTUN("network-changed")
	}
}

func (t *tailnet) stop() {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.closeLocked()
	t.state, t.authURL, t.errText = "off", "", ""
}

func (t *tailnet) forget() error {
	t.stop()
	return os.RemoveAll(t.dir)
}

func (t *tailnet) closeLocked() {
	if t.srv == nil {
		return
	}
	t.cancel()
	if t.ln != nil {
		t.ln.Close()
		t.ln = nil
	}
	t.srv.Close()
	t.srv = nil
}

var (
	errOffline = errors.New("还没有连上 tailnet")
	errUnknown = errors.New("tailnet 里没有这台机器")
)

func isTailnetIP(ip netip.Addr) bool { return tsaddr.IsTailscaleIP(ip.Unmap()) }

// dial 连一台 tailnet 里的机器。地址必须确实属于 tailnet 里的某台机器：
// 不认识的地址 tsnet 会改用系统网络去连，而运营商内网也用 100.64.0.0/10，会连到陌生机器。
func (t *tailnet) dial(ctx context.Context, ip netip.Addr, port string) (net.Conn, error) {
	srv, ok := t.running()
	if !ok {
		return nil, errOffline
	}
	st, err := statusOf(ctx, srv)
	if err != nil {
		return nil, err
	}
	known := false
	for _, p := range st.Peer {
		if slices.Contains(p.TailscaleIPs, ip) {
			known = true
			break
		}
	}
	if st.Self != nil && slices.Contains(st.Self.TailscaleIPs, ip) {
		known = true
	}
	if !known {
		return nil, fmt.Errorf("%w：%s", errUnknown, ip)
	}
	return srv.Dial(ctx, "tcp", net.JoinHostPort(ip.String(), port))
}

// resolve：MagicDNS 名字（mac、mac.xxx.ts.net）换成 tailnet IP，不认识返回无效地址。
func (t *tailnet) resolve(ctx context.Context, host string) netip.Addr {
	srv, ok := t.running()
	if !ok {
		return netip.Addr{}
	}
	st, err := statusOf(ctx, srv)
	if err != nil {
		return netip.Addr{}
	}
	host = strings.TrimSuffix(strings.ToLower(host), ".")
	for _, p := range st.Peer {
		name := strings.TrimSuffix(strings.ToLower(p.DNSName), ".")
		if len(p.TailscaleIPs) > 0 && (name == host || strings.SplitN(name, ".", 2)[0] == host) {
			return p.TailscaleIPs[0]
		}
	}
	return netip.Addr{}
}
