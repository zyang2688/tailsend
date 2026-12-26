package core

import (
	"context"
	"encoding/json"
	"net"
	"net/netip"
	"strings"
	"sync"
	"syscall"
	"time"

	"golang.org/x/net/ipv4"
)

// 局域网发现：UDP 组播 224.0.0.167:53317。收到别人的公告就记下它，再用 HTTPS /register 回应
// （对方就能看到我们）；回应失败时按 2.0 的老办法用组播回一条 announce=false。
// tailnet 里没有组播，那边靠 scan.go 挨个问。

type discovery struct {
	c      *Engine
	mu     sync.Mutex
	conn   net.PacketConn
	pc     *ipv4.PacketConn
	ifaces []*net.Interface
	closed bool
}

var groupAddr = &net.UDPAddr{IP: net.ParseIP(MulticastGroup), Port: Port}

func newDiscovery(c *Engine) *discovery {
	d := &discovery{c: c}
	d.open()
	return d
}

func reuse(_, _ string, rc syscall.RawConn) error {
	return rc.Control(func(fd uintptr) {
		syscall.SetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_REUSEADDR, 1)
		setReusePort(int(fd))
	})
}

func (d *discovery) open() {
	lc := net.ListenConfig{Control: reuse}
	conn, err := lc.ListenPacket(context.Background(), "udp4", ":53317")
	if err != nil {
		return
	}
	pc := ipv4.NewPacketConn(conn)
	pc.SetMulticastLoopback(false)
	pc.SetMulticastTTL(1)
	d.mu.Lock()
	d.conn, d.pc = conn, pc
	d.mu.Unlock()
	d.join()
	go d.read(conn, pc)
	d.announce()
}

// lanInterfaces：能发组播的局域网网卡（不要 VPN、蜂窝、回环）。
func (d *discovery) lanInterfaces() []*net.Interface {
	var list []*net.Interface
	consider := func(ni *net.Interface, addrs []net.Addr) {
		name := strings.ToLower(ni.Name)
		if ni.Flags&net.FlagUp == 0 || ni.Flags&net.FlagLoopback != 0 || ni.Flags&net.FlagPointToPoint != 0 || ni.Flags&net.FlagMulticast == 0 {
			return
		}
		for _, bad := range []string{"tun", "utun", "tailscale", "rmnet", "ccmni", "dummy", "p2p", "llw", "awdl", "bridge", "docker", "veth"} {
			if strings.HasPrefix(name, bad) {
				return
			}
		}
		for _, a := range addrs {
			if ipn, ok := a.(*net.IPNet); ok && ipn.IP.To4() != nil {
				if ip, ok := netip.AddrFromSlice(ipn.IP.To4()); ok && (ip.IsPrivate() || ip.IsLinkLocalUnicast()) && !isTailnetIP(ip) {
					list = append(list, ni)
					return
				}
			}
		}
	}
	if p := d.c.platform; p != nil && p.Interfaces() != "" {
		items, err := parseInterfaces(p.Interfaces())
		if err == nil {
			for _, it := range items {
				consider(it.Interface, it.AltAddrs)
			}
		}
		return list
	}
	all, _ := net.Interfaces()
	for i := range all {
		addrs, _ := all[i].Addrs()
		consider(&all[i], addrs)
	}
	return list
}

func (d *discovery) join() {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.pc == nil {
		return
	}
	for _, ni := range d.ifaces {
		d.pc.LeaveGroup(ni, groupAddr)
	}
	d.ifaces = d.lanInterfaces()
	for _, ni := range d.ifaces {
		d.pc.JoinGroup(ni, groupAddr)
	}
}

// rejoin：换网以后重新加入组播组、重新公告。
func (d *discovery) rejoin() {
	d.join()
	d.announce()
}

func (d *discovery) send(info DeviceInfo) {
	data, _ := json.Marshal(info)
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.pc == nil {
		return
	}
	for _, ni := range d.ifaces {
		if err := d.pc.SetMulticastInterface(ni); err == nil {
			d.pc.WriteTo(data, nil, groupAddr)
		}
	}
}

func (d *discovery) announce() {
	info := d.c.info()
	info.Announce = ptr(true)
	d.send(info)
}

func (d *discovery) read(conn net.PacketConn, pc *ipv4.PacketConn) {
	buf := make([]byte, 64<<10)
	recent := map[string]time.Time{} // 同一台设备短时间内只回应一次
	for {
		n, _, src, err := pc.ReadFrom(buf)
		if err != nil {
			return
		}
		var info DeviceInfo
		if json.Unmarshal(buf[:n], &info) != nil || info.Fingerprint == "" || info.Fingerprint == d.c.id.fingerprint {
			continue
		}
		udp, ok := src.(*net.UDPAddr)
		if !ok {
			continue
		}
		ip := udp.IP.String()
		addr := address{Host: ip, Port: portOr(info.Port), Protocol: orHTTPS(info.Protocol), Via: "lan"}
		d.c.devices.seen(info, info.Fingerprint, addr, "")
		if info.Announce != nil && !*info.Announce {
			continue // 这是别人对我们的回应
		}
		if t, ok := recent[info.Fingerprint]; ok && time.Since(t) < 5*time.Second {
			continue
		}
		recent[info.Fingerprint] = time.Now()
		go func() {
			ctx, cancel := context.WithTimeout(d.c.ctx, 10*time.Second)
			defer cancel()
			if !d.c.probe(ctx, ip, addr.Port, "lan", "") {
				reply := d.c.info()
				reply.Announce = ptr(false)
				d.send(reply)
			}
		}()
	}
}

func (d *discovery) close() {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.closed = true
	if d.conn != nil {
		d.conn.Close()
		d.conn, d.pc = nil, nil
	}
}
