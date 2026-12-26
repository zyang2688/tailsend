package core

import (
	"slices"
	"strings"
	"sync"
	"time"
)

// 设备列表。同一台设备（同一个指纹）可能同时在局域网和 tailnet 里被找到，
// 各记一个地址，发送时先走局域网（快），不通再走 tailnet。

const deviceTTL = 2 * time.Minute

type address struct {
	Host     string    `json:"host"`
	Port     int       `json:"port"`
	Protocol string    `json:"protocol"`
	Via      string    `json:"via"` // lan | tailnet | manual
	seen     time.Time // 最近确认在线；tailnet 里的可以只凭 tailscale 的状态续上
	heard    time.Time // 最近真的跟它通过话
}

type Device struct {
	Key         string    `json:"key"` // 指纹；手动加的设备还没连上时是 fav:主机
	Alias       string    `json:"alias"`
	DeviceModel string    `json:"deviceModel"`
	DeviceType  string    `json:"deviceType"`
	Fingerprint string    `json:"fingerprint"`
	Favorite    bool      `json:"favorite"`
	FavHost     string    `json:"favHost,omitempty"`
	Online      bool      `json:"online"`
	Addresses   []address `json:"addresses"` // 好的在前
}

type deviceList struct {
	mu       sync.Mutex
	byKey    map[string]*Device
	favs     []Favorite
	onChange func()
}

func newDeviceList(onChange func()) *deviceList {
	return &deviceList{byKey: map[string]*Device{}, onChange: onChange}
}

func viaRank(via string) int {
	switch via {
	case "lan":
		return 0
	case "manual":
		return 1
	}
	return 2
}

func favKey(host string) string { return "fav:" + strings.ToLower(host) }

func (l *deviceList) setFavorites(favs []Favorite) {
	l.mu.Lock()
	l.favs = favs
	keep := map[string]bool{}
	for _, f := range favs {
		keep[strings.ToLower(f.Host)] = true
		if l.findFavLocked(f.Host) == nil {
			l.byKey[favKey(f.Host)] = &Device{Key: favKey(f.Host), Alias: f.Name, Favorite: true, FavHost: f.Host,
				Addresses: []address{{Host: f.Host, Port: portOr(f.Port), Protocol: "https", Via: "manual"}}}
		}
	}
	for key, d := range l.byKey {
		if d.Favorite && !keep[strings.ToLower(d.FavHost)] {
			if strings.HasPrefix(key, "fav:") {
				delete(l.byKey, key)
			} else {
				d.Favorite, d.FavHost = false, ""
			}
		}
	}
	for _, f := range favs { // 名字以设置里的为准
		if d := l.findFavLocked(f.Host); d != nil && f.Name != "" {
			d.Alias = f.Name
		}
	}
	l.mu.Unlock()
	l.onChange()
}

func portOr(p int) int {
	if p == 0 {
		return Port
	}
	return p
}

func (l *deviceList) findFavLocked(host string) *Device {
	for _, d := range l.byKey {
		if d.Favorite && strings.EqualFold(d.FavHost, host) {
			return d
		}
	}
	return nil
}

func (l *deviceList) favName(host string) string {
	for _, f := range l.favs {
		if strings.EqualFold(f.Host, host) {
			return f.Name
		}
	}
	return ""
}

// seen：在某个地址上见到了某台设备（组播、register、主动探测都会走到这里）。
// favHost 不为空表示这是探测手动加的设备得到的结果。
func (l *deviceList) seen(info DeviceInfo, fingerprint string, addr address, favHost string) {
	if fingerprint == "" {
		return
	}
	addr.seen = time.Now()
	addr.heard = addr.seen
	l.mu.Lock()
	d := l.byKey[fingerprint]
	if favHost != "" {
		if fav := l.findFavLocked(favHost); fav != nil && fav != d {
			if d != nil { // 之前已经在别的路上见过：把那些地址并过来
				fav.Addresses = append(fav.Addresses, d.Addresses...)
			}
			delete(l.byKey, fav.Key)
			fav.Key = fingerprint
			l.byKey[fingerprint] = fav
			d = fav
		}
	}
	if d == nil {
		d = &Device{Key: fingerprint}
		l.byKey[fingerprint] = d
	}
	d.Fingerprint = fingerprint
	if name := l.favName(d.FavHost); d.Favorite && name != "" {
		d.Alias = name
	} else {
		d.Alias = info.Alias
	}
	d.DeviceModel = deref(info.DeviceModel)
	d.DeviceType = deref(info.DeviceType)
	d.Online = true
	replaced := false
	for i := range d.Addresses {
		if d.Addresses[i].Host == addr.Host && d.Addresses[i].Via == addr.Via {
			d.Addresses[i] = addr
			replaced = true
		}
	}
	if !replaced {
		d.Addresses = append(d.Addresses, addr)
	}
	sortAddresses(d.Addresses)
	l.mu.Unlock()
	l.onChange()
}

// heard：这台设备最近一次真的有回应是什么时候（走哪条路都算：在局域网里答应了，就说明 App 开着）。
// 第二个值：认不认识这个地址。
func (l *deviceList) heard(host, via string) (time.Time, bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	for _, d := range l.byKey {
		known, last := false, time.Time{}
		for _, a := range d.Addresses {
			if a.Host == host && a.Via == via && !a.seen.IsZero() {
				known = true
			}
			if a.heard.After(last) {
				last = a.heard
			}
		}
		if known {
			return last, true
		}
	}
	return time.Time{}, false
}

// touch：tailscale 说这台机器还在线，续上，不算通过话。
func (l *deviceList) touch(host string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	for _, d := range l.byKey {
		for i := range d.Addresses {
			if a := &d.Addresses[i]; a.Host == host && !a.seen.IsZero() {
				a.seen = time.Now()
			}
		}
	}
}

// doubt：发送时连不上，下一轮就去问，不等 recheckEvery。
func (l *deviceList) doubt(key string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if d := l.byKey[key]; d != nil {
		for i := range d.Addresses {
			d.Addresses[i].heard = time.Time{}
		}
	}
}

// grace：还在列表里的设备至少再留这么久才会过期。
func (l *deviceList) grace(keep time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	floor := time.Now().Add(keep - deviceTTL)
	for _, d := range l.byKey {
		for i := range d.Addresses {
			if a := &d.Addresses[i]; !a.seen.IsZero() && a.seen.Before(floor) {
				a.seen = floor
			}
		}
	}
}

// quietLAN：只能走局域网、又有一阵没回应公告的设备，要直接问一次。
func (l *deviceList) quietLAN(after time.Duration) []target {
	l.mu.Lock()
	defer l.mu.Unlock()
	var out []target
	for _, d := range l.byKey {
		var quiet []target
		alive := false
		for _, a := range d.Addresses {
			switch {
			case a.seen.IsZero():
			case time.Since(a.seen) < after:
				alive = true
			case a.Via == "lan":
				quiet = append(quiet, target{host: a.Host, port: a.Port, via: "lan"})
			}
		}
		if !alive {
			out = append(out, quiet...)
		}
	}
	return out
}

func sortAddresses(list []address) {
	slices.SortStableFunc(list, func(a, b address) int {
		aFresh, bFresh := time.Since(a.seen) < deviceTTL, time.Since(b.seen) < deviceTTL
		if aFresh != bFresh {
			if aFresh {
				return -1
			}
			return 1
		}
		return viaRank(a.Via) - viaRank(b.Via)
	})
}

func deref(s *string) string {
	if s == nil {
		return ""
	}
	return *s
}

// expire：太久没见到的设备去掉；手动加的留着，标成离线。
func (l *deviceList) expire() {
	l.mu.Lock()
	changed := false
	for key, d := range l.byKey {
		fresh := []address{}
		for _, a := range d.Addresses {
			if time.Since(a.seen) < deviceTTL || a.Via == "manual" && a.seen.IsZero() {
				fresh = append(fresh, a)
			}
		}
		online := false
		for _, a := range fresh {
			if !a.seen.IsZero() {
				online = true
			}
		}
		if d.Favorite {
			if len(fresh) == 0 {
				fresh = []address{{Host: d.FavHost, Port: Port, Protocol: "https", Via: "manual"}}
				for _, f := range l.favs {
					if strings.EqualFold(f.Host, d.FavHost) {
						fresh[0].Port = portOr(f.Port)
					}
				}
			}
			if online != d.Online || len(fresh) != len(d.Addresses) {
				changed = true
			}
			d.Online, d.Addresses = online, fresh
			continue
		}
		if !online {
			delete(l.byKey, key)
			changed = true
		} else if len(fresh) != len(d.Addresses) {
			d.Addresses = fresh
			changed = true
		}
	}
	l.mu.Unlock()
	if changed {
		l.onChange()
	}
}

func (l *deviceList) list() []Device {
	l.mu.Lock()
	defer l.mu.Unlock()
	out := make([]Device, 0, len(l.byKey))
	for _, d := range l.byKey {
		copy := *d
		copy.Addresses = slices.Clone(d.Addresses)
		out = append(out, copy)
	}
	slices.SortFunc(out, func(a, b Device) int {
		if a.Favorite != b.Favorite {
			if a.Favorite {
				return -1
			}
			return 1
		}
		if a.Online != b.Online {
			if a.Online {
				return -1
			}
			return 1
		}
		return strings.Compare(strings.ToLower(a.Alias), strings.ToLower(b.Alias))
	})
	return out
}

func (l *deviceList) get(key string) (Device, bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	d, ok := l.byKey[key]
	if !ok {
		return Device{}, false
	}
	copy := *d
	copy.Addresses = slices.Clone(d.Addresses)
	return copy, true
}
