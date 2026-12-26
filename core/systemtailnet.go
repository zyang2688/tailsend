package core

import (
	"context"
	"encoding/json"
	"net/netip"
	"os"
	"os/exec"
	"strings"
)

// 电脑上（Mac、Linux）不内置 Tailscale，用系统装的：tailnet 地址直接走系统路由，
// 设备列表从 `tailscale status --json` 读。

// SetSystemTailnet：打开后 100.x 地址走系统网络，并用系统 Tailscale 找 tailnet 里的设备。
func (c *Engine) SetSystemTailnet(on bool) {
	c.systemTailnet = on
	if on {
		go c.scan.pass(c.ctx, true)
	}
}

func tailscaleCLI() string {
	for _, p := range []string{"/usr/local/bin/tailscale", "/opt/homebrew/bin/tailscale", "/Applications/Tailscale.app/Contents/MacOS/Tailscale"} {
		if _, err := os.Stat(p); err == nil {
			return p
		}
	}
	if p, err := exec.LookPath("tailscale"); err == nil {
		return p
	}
	return ""
}

type systemStatus struct {
	BackendState string
	Self         *systemPeer
	Peer         map[string]*systemPeer
}

type systemPeer struct {
	HostName     string
	DNSName      string
	TailscaleIPs []string
	Online       bool
	UserID       int64
	Tags         []string
}

func systemTailnetStatus(ctx context.Context) (*systemStatus, error) {
	cli := tailscaleCLI()
	if cli == "" {
		return nil, errOffline
	}
	out, err := exec.CommandContext(ctx, cli, "status", "--json").Output()
	if err != nil {
		return nil, err
	}
	var st systemStatus
	if err := json.Unmarshal(out, &st); err != nil {
		return nil, err
	}
	return &st, nil
}

// systemPeers：系统 Tailscale 里的其他机器。第二个值：拿没拿到状态（没装、没连上都是 false）。
func systemPeers(ctx context.Context) (map[netip.Addr]tailPeer, bool) {
	st, err := systemTailnetStatus(ctx)
	if err != nil || st.BackendState != "Running" || st.Self == nil {
		return nil, false
	}
	out := map[netip.Addr]tailPeer{}
	for _, p := range st.Peer {
		own := p.UserID == st.Self.UserID && len(p.Tags) == 0
		for _, text := range p.TailscaleIPs {
			if ip, err := netip.ParseAddr(text); err == nil {
				out[ip] = tailPeer{name: strings.TrimSuffix(p.DNSName, "."), online: p.Online, own: own}
			}
		}
	}
	return out, true
}

// systemTailnetInfo：给状态显示用。
func systemTailnetInfo(ctx context.Context) map[string]any {
	st, err := systemTailnetStatus(ctx)
	if err != nil {
		return map[string]any{"state": "off", "error": "没找到系统的 Tailscale"}
	}
	out := map[string]any{"state": strings.ToLower(st.BackendState), "system": true}
	if st.BackendState == "Running" {
		out["state"] = "running"
	}
	if st.Self != nil {
		out["name"] = strings.SplitN(st.Self.DNSName, ".", 2)[0]
		if len(st.Self.TailscaleIPs) > 0 {
			out["ip"] = st.Self.TailscaleIPs[0]
		}
	}
	return out
}
