package core

import (
	"encoding/json"
	"os"
	"path/filepath"
	"sync"
)

// trustedSet：在 tailnet 上见过的自己的设备（按证书指纹；别人的机器不记）。这些设备以后从局域网发来，
// “仅自己的设备自动接收”也一样直接收——指纹由双向 TLS 证书验证，别人冒充不了。
// 只记证书验证过的指纹：我们连它（对方服务器证书）或它连我们（对方客户端证书）。
type trustedSet struct {
	mu   sync.Mutex
	file string
	set  map[string]bool
}

func loadTrusted(dir string) *trustedSet {
	t := &trustedSet{file: filepath.Join(dir, "trusted.json"), set: map[string]bool{}}
	if data, err := os.ReadFile(t.file); err == nil {
		var list []string
		if json.Unmarshal(data, &list) == nil {
			for _, fp := range list {
				t.set[fp] = true
			}
		}
	}
	return t
}

func (t *trustedSet) has(fp string) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	return fp != "" && t.set[fp]
}

func (t *trustedSet) add(fp string) {
	if fp == "" {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.set[fp] {
		return
	}
	t.set[fp] = true
	list := make([]string, 0, len(t.set))
	for k := range t.set {
		list = append(list, k)
	}
	data, _ := json.Marshal(list)
	os.WriteFile(t.file, data, 0o600)
}
