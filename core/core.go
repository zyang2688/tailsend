// Package core 是 TailSend 的 Go 部分：兼容 LocalSend v2 协议的收发、设备发现，
// 以及内置的 Tailscale（tsnet），让局域网和 tailnet 上的设备都能互传。
// 安卓那边通过 gomobile 调用，复杂的数据都用 JSON 字符串传。
package core

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"sync"
	"time"

	"tailscale.com/envknob"
	"tailscale.com/net/netmon"
	"tailscale.com/paths"
)

// Platform 由安卓那边实现。
type Platform interface {
	// Interfaces 返回网卡列表的 JSON。安卓 11 起 Go 自己读不到网卡，要由系统 API 给。空串表示用 Go 自带的。
	Interfaces() string
	// Bind 把一个套接字绑到手机本来的网络（Wi-Fi / 流量）上，绕开别的 App 开的 VPN。
	Bind(fd int32)
	// Lookup 用手机本来的网络查域名，返回逗号隔开的 IP。
	Lookup(host string) (string, error)
	// OnEvent：状态、设备、收发进度有变化（任意线程调用），内容是 JSON，见 events.md。
	OnEvent(event string)
	// OpenOutput 为收到的文件建一个输出位置（安卓用 MediaStore）。
	// 返回 JSON {"fd":12,"id":"content://..."}；fd 由 Go 写完后关掉，再调 CloseOutput。
	OpenOutput(name, mime string) (string, error)
	// CloseOutput：文件写完（ok）或失败（!ok，应删掉）。
	CloseOutput(id string, ok bool)
}

// Config：App 设置，SetConfig 用 JSON 整份传入。
type Config struct {
	Alias             string     `json:"alias"`
	DeviceModel       string     `json:"deviceModel"`
	DeviceType        string     `json:"deviceType"`
	PIN               string     `json:"pin"`               // 别人发给我要先输这个；空串不要
	AutoAccept        bool       `json:"autoAccept"`        // 不弹窗，直接收
	AutoAcceptTailnet bool       `json:"autoAcceptTailnet"` // 只对从 tailnet 进来的不弹窗
	SaveDir           string     `json:"saveDir"`           // 没有 OpenOutput 时（电脑上测试）存这里
	Favorites         []Favorite `json:"favorites"`         // 手动加的设备
	Control           string     `json:"control"`           // Headscale 地址，空串是 Tailscale 官方
	Hostname          string     `json:"hostname"`          // 在 tailnet 里的名字
	LAN               bool       `json:"lan"`               // 在局域网里收发和发现
}

type Favorite struct {
	Name string `json:"name"`
	Host string `json:"host"` // IP 或 tailnet 名字
	Port int    `json:"port"`
}

type Engine struct {
	dir      string
	platform Platform
	id       *identity
	tn       *tailnet
	server   *server
	devices  *deviceList
	trusted  *trustedSet

	mu      sync.Mutex
	cfg     Config
	lanLn   net.Listener
	lanMu   sync.Mutex
	lanPort int // 测试用；0 是 53317
	lanErr  string
	disc    *discovery
	scan    *scanner
	sends   map[string]*sending
	ctx     context.Context
	cancel  context.CancelFunc

	emitHook      func(map[string]any)           // 测试用
	peersHook     func() map[netip.Addr]tailPeer // 测试用
	systemTailnet bool                           // 测试用：电脑上开着 Tailscale，100.x 直接走系统
}

// NewEngine 准备好身份和服务端，还不连网。dir 是 App 私有目录。
func NewEngine(dir string, platform Platform) (*Engine, error) {
	envknob.SetNoLogsNoSupport() // 不往 Tailscale 官方上传日志
	state := filepath.Join(dir, "tsnet")
	if err := os.MkdirAll(state, 0o700); err != nil {
		return nil, err
	}
	os.Setenv("TS_LOGS_DIR", state)
	paths.AppSharedDir.Store(state)
	if platform != nil && platform.Interfaces() != "" {
		netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
			return parseInterfaces(platform.Interfaces())
		})
		bypassVPN(platform)
	}
	id, err := loadIdentity(filepath.Join(dir, "identity"))
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithCancel(context.Background())
	c := &Engine{dir: dir, platform: platform, id: id, sends: map[string]*sending{}, ctx: ctx, cancel: cancel}
	c.cfg = Config{Alias: "TailSend", DeviceType: "mobile", LAN: true}
	c.trusted = loadTrusted(dir)
	c.devices = newDeviceList(func() { c.emit(map[string]any{"type": "devices"}) })
	c.server = newServer(c)
	c.tn = &tailnet{dir: state}
	c.tn.onState = func() { c.emit(map[string]any{"type": "state"}) }
	c.tn.onListen = func(ln net.Listener) {
		c.server.serveTailnet(ln)
		go c.scan.pass(c.ctx, true) // 一连上就去找 tailnet 里开着 LocalSend 的机器
	}
	c.scan = &scanner{devices: c.devices, peers: c.tailPeers, favs: func() []Favorite { return c.config().Favorites },
		probe: c.probe, announce: c.announce}
	go c.scan.loop(c.ctx)
	return c, nil
}

func (c *Engine) Fingerprint() string { return c.id.fingerprint }

// SetConfig 换设置；局域网开关变了会重开监听。
func (c *Engine) SetConfig(text string) error {
	var cfg Config
	if err := json.Unmarshal([]byte(text), &cfg); err != nil {
		return err
	}
	if cfg.Alias == "" {
		cfg.Alias = "TailSend"
	}
	if cfg.DeviceType == "" {
		cfg.DeviceType = "mobile"
	}
	c.mu.Lock()
	c.cfg = cfg
	c.mu.Unlock()
	c.devices.setFavorites(cfg.Favorites)
	c.applyLAN()
	go c.scan.pass(c.ctx, false) // 新加的设备还没问过，会马上问
	return nil
}

func (c *Engine) config() Config {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.cfg
}

// info：发给别人的自我介绍。
func (c *Engine) info() DeviceInfo {
	cfg := c.config()
	info := DeviceInfo{Alias: cfg.Alias, Version: ProtocolVersion, DeviceType: ptr(cfg.DeviceType), Fingerprint: c.id.fingerprint, Port: Port, Protocol: "https"}
	if cfg.DeviceModel != "" {
		info.DeviceModel = ptr(cfg.DeviceModel)
	}
	return info
}

// applyLAN：按设置开关局域网的 HTTPS 监听和组播发现。
func (c *Engine) applyLAN() {
	c.lanMu.Lock() // 一次只改一遍；不能拿着 c.mu 去建 discovery（它马上要读设置，会死锁）
	defer c.lanMu.Unlock()
	cfg := c.config()
	c.mu.Lock()
	ln, disc := c.lanLn, c.disc
	if !cfg.LAN {
		c.lanLn, c.disc, c.lanErr = nil, nil, ""
	}
	c.mu.Unlock()
	if !cfg.LAN {
		if ln != nil {
			ln.Close()
		}
		if disc != nil {
			disc.close()
		}
		return
	}
	if ln == nil {
		port := c.lanPort
		if port == 0 {
			port = Port
		}
		l, err := net.Listen("tcp", fmt.Sprintf(":%d", port))
		c.mu.Lock()
		if err != nil {
			c.lanErr = fmt.Sprintf("局域网端口 %d 被占用（是不是官方 LocalSend 还开着？）", port)
		} else {
			c.lanErr, c.lanLn = "", l
		}
		c.mu.Unlock()
		if err == nil {
			c.server.serve(l)
		}
	}
	if disc == nil {
		disc = newDiscovery(c)
		c.mu.Lock()
		c.disc = disc
		c.mu.Unlock()
	}
}

// Connect 连 tailnet。key 只在第一次登录时需要，不保存。
func (c *Engine) Connect(key string) error {
	cfg := c.config()
	host := cfg.Hostname
	if host == "" {
		host = "tailsend"
	}
	return c.tn.start(cfg.Control, key, host)
}

func (c *Engine) Disconnect()      { c.tn.stop(); c.emit(map[string]any{"type": "state"}) }
func (c *Engine) Forget() error    { return c.tn.forget() }
func (c *Engine) Registered() bool { return c.tn.registered() }
func (c *Engine) NetworkChanged(route string, moved bool) {
	c.tn.networkChanged(route, moved)
	c.mu.Lock()
	d := c.disc
	c.mu.Unlock()
	if d != nil {
		d.rejoin()
	}
}

// Status 返回 JSON：tailnet 的状态、本机指纹、局域网监听情况。
func (c *Engine) Status() string {
	out := c.tn.status()
	if c.systemTailnet {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		out = systemTailnetInfo(ctx)
		cancel()
	}
	out["fingerprint"] = c.id.fingerprint
	c.mu.Lock()
	out["lan"] = c.lanLn != nil
	out["lanError"] = c.lanErr
	c.mu.Unlock()
	text, _ := json.Marshal(out)
	return string(text)
}

// Devices 返回 JSON 数组，见 devices.go 的 Device。
func (c *Engine) Devices() string {
	text, _ := json.Marshal(c.devices.list())
	return string(text)
}

// Refresh：马上在局域网和 tailnet 里重新找一遍设备。
func (c *Engine) Refresh() {
	c.announce()
	go c.scan.pass(c.ctx, true)
}

// SetIdle：省电模式（安卓锁屏时用）。停掉定时的公告和扫描，设备列表保持原样，收文件照常；关掉时马上找一轮。
func (c *Engine) SetIdle(idle bool) { c.scan.setIdle(c.ctx, idle) }

// tailPeers：tailnet 里的其他机器和在不在线，读的是本机 tailscale 的状态，不会去连它们。
func (c *Engine) tailPeers(ctx context.Context) (map[netip.Addr]tailPeer, bool) {
	if c.peersHook != nil {
		return c.peersHook(), true
	}
	if c.systemTailnet {
		return systemPeers(ctx)
	}
	return c.tn.peers(ctx)
}

// ownPeer：这个 tailnet 地址是不是自己的机器（同一个用户、没打标签）。拿不到状态时当作不是，宁可多问一次。
func (c *Engine) ownPeer(host string) bool {
	ip, err := netip.ParseAddr(host)
	if err != nil {
		return false
	}
	ctx, cancel := context.WithTimeout(c.ctx, 3*time.Second)
	defer cancel()
	peers, _ := c.tailPeers(ctx)
	return peers[ip.Unmap()].own
}

// announce：在局域网里公告一次，在线的设备会回应。要定期做：只在局域网里的设备超过 deviceTTL 没消息就当离线。
func (c *Engine) announce() {
	c.mu.Lock()
	d := c.disc
	c.mu.Unlock()
	if d != nil {
		d.announce()
	}
}

func (c *Engine) emit(event map[string]any) {
	if c.emitHook != nil {
		c.emitHook(event)
	}
	if c.platform == nil {
		return
	}
	text, _ := json.Marshal(event)
	c.platform.OnEvent(string(text))
}

// Close 全部关掉（测试用）。
func (c *Engine) Close() {
	c.cancel()
	c.tn.stop()
	c.mu.Lock()
	if c.lanLn != nil {
		c.lanLn.Close()
	}
	if c.disc != nil {
		c.disc.close()
	}
	c.mu.Unlock()
	c.server.close()
}

var errBusy = errors.New("对方正在和别的设备传文件")
