package core

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"syscall"
	"time"
)

var errFingerprint = errors.New("对方的证书指纹不对，可能不是同一台设备")

// dialAddr 连到 host:port：tailnet 的地址走内置 Tailscale，其他走手机本来的网络（绕开代理 VPN）。
func (c *Engine) dialAddr(ctx context.Context, host string, port int) (net.Conn, error) {
	ctx, cancel := context.WithTimeout(ctx, 6*time.Second)
	defer cancel()
	ip, err := netip.ParseAddr(strings.Trim(host, "[]"))
	if err != nil {
		if found := c.tn.resolve(ctx, host); found.IsValid() {
			ip = found
		} else {
			addrs, err := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
			if err != nil || len(addrs) == 0 {
				return nil, fmt.Errorf("找不到 %s", host)
			}
			ip = addrs[0]
		}
	}
	if isTailnetIP(ip) && !c.systemTailnet {
		return c.tn.dial(ctx, ip, strconv.Itoa(port))
	}
	d := &net.Dialer{}
	if c.platform != nil {
		d.Control = func(_, _ string, rc syscall.RawConn) error {
			return rc.Control(func(fd uintptr) { c.platform.Bind(int32(fd)) })
		}
	}
	return d.DialContext(ctx, "tcp", net.JoinHostPort(ip.String(), strconv.Itoa(port)))
}

// client 连某个地址用的 HTTP 客户端。want 不为空时核对对方证书的指纹（和官方 App 一样）。
func (c *Engine) client(addr address, want string) *http.Client {
	transport := &http.Transport{
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			return c.dialAddr(ctx, addr.Host, addr.Port)
		},
		TLSClientConfig: &tls.Config{
			InsecureSkipVerify: true, // 自签名证书，靠指纹认人
			// 不管服务端说接受谁签的证书，都出示自己的（官方 App 也是这样，服务端只认指纹）
			GetClientCertificate: func(*tls.CertificateRequestInfo) (*tls.Certificate, error) { return &c.id.cert, nil },
			NextProtos:           []string{"http/1.1"},
			VerifyPeerCertificate: func(raw [][]byte, _ [][]*x509.Certificate) error {
				if want != "" && (len(raw) == 0 || !strings.EqualFold(fingerprintOf(raw[0]), want)) {
					return errFingerprint
				}
				return nil
			},
		},
		TLSHandshakeTimeout: 6 * time.Second,
		ForceAttemptHTTP2:   false,
		MaxIdleConnsPerHost: 4,
		IdleConnTimeout:     30 * time.Second,
	}
	return &http.Client{Transport: transport, CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
}

func baseURL(addr address) string {
	proto := addr.Protocol
	if proto == "" {
		proto = "https"
	}
	return fmt.Sprintf("%s://%s%s", proto, net.JoinHostPort(addr.Host, strconv.Itoa(addr.Port)), apiPrefix)
}

// register：把自己介绍给对方，顺便知道对方是谁。返回对方的信息和证书指纹（http 时是它自己说的）。
func (c *Engine) register(ctx context.Context, addr address) (DeviceInfo, string, error) {
	body, _ := json.Marshal(c.info())
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, baseURL(addr)+"/register", bytes.NewReader(body))
	req.Header.Set("Content-Type", "application/json")
	client := c.client(addr, "")
	defer client.CloseIdleConnections()
	res, err := client.Do(req)
	if err != nil {
		return DeviceInfo{}, "", err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return DeviceInfo{}, "", fmt.Errorf("对方返回 %s", res.Status)
	}
	var info DeviceInfo
	if err := json.NewDecoder(io.LimitReader(res.Body, 64<<10)).Decode(&info); err != nil {
		return DeviceInfo{}, "", err
	}
	fp := info.Fingerprint
	if res.TLS != nil && len(res.TLS.PeerCertificates) > 0 {
		fp = fingerprintOf(res.TLS.PeerCertificates[0].Raw)
		if addr.Via == "tailnet" && fp != c.id.fingerprint && !c.trusted.has(fp) && c.ownPeer(addr.Host) {
			c.trusted.add(fp)
		}
	}
	return info, fp, nil
}

// probe：探测一个地址上有没有 LocalSend，有就记进设备列表。
func (c *Engine) probe(ctx context.Context, host string, port int, via, favHost string) bool {
	addr := address{Host: host, Port: port, Protocol: "https", Via: via}
	info, fp, err := c.register(ctx, addr)
	if err != nil {
		if op := (*net.OpError)(nil); errors.As(err, &op) && op.Op == "dial" {
			return false // 端口都连不上，换 http 也一样
		}
		addr.Protocol = "http" // 对方可能关了加密
		if info, fp, err = c.register(ctx, addr); err != nil {
			return false
		}
	}
	if fp == c.id.fingerprint {
		return false
	}
	c.devices.seen(info, fp, addr, favHost)
	return true
}

// httpError：对方返回的状态码换成用户看得懂的话（含义见 LocalSend 协议）。
func httpError(res *http.Response) error {
	msg, _ := io.ReadAll(io.LimitReader(res.Body, 512))
	switch res.StatusCode {
	case http.StatusUnauthorized:
		return &pinError{text: string(msg)}
	case http.StatusForbidden:
		if text := strings.TrimSpace(string(msg)); text != "" && !strings.EqualFold(text, "rejected") {
			return fmt.Errorf("对方不收：%s", text)
		}
		return errors.New("对方拒绝了")
	case http.StatusConflict:
		return errBusy
	case http.StatusTooManyRequests:
		return errors.New("PIN 输错太多次，对方暂时不收这台设备的文件")
	case http.StatusUnprocessableEntity:
		return errors.New("文件校验不对，传坏了")
	}
	text := strings.TrimSpace(string(msg))
	if text == "" {
		text = res.Status
	}
	return fmt.Errorf("对方出错：%s", text)
}

type pinError struct{ text string }

func (e *pinError) Error() string {
	if strings.Contains(strings.ToLower(e.text), "invalid") {
		return "PIN 不对"
	}
	return "对方要求输入 PIN"
}

func withQuery(base string, kv ...string) string {
	q := url.Values{}
	for i := 0; i+1 < len(kv); i += 2 {
		if kv[i+1] != "" {
			q.Set(kv[i], kv[i+1])
		}
	}
	if len(q) == 0 {
		return base
	}
	return base + "?" + q.Encode()
}
