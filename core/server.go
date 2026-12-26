package core

import (
	"context"
	"crypto/sha256"
	"crypto/tls"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// 接收端：LocalSend v2 的 HTTPS 接口。局域网和 tailnet 的监听共用这一个。
// 规矩照官方（packages/core/src/http/server/v2.rs）：一次只接一个会话；PIN 同一 IP 错 3 次就不再收；
// 出示了证书的，证书指纹必须和它自己说的一样。

const maxPinAttempts = 3

type server struct {
	c    *Engine
	http *http.Server
	tls  *tls.Config

	mu       sync.Mutex
	session  *inSession
	waiting  map[string]chan bool // 等用户点“接收 / 拒绝”的请求
	pinFails map[string]int
}

type inSession struct {
	id       string
	senderIP string
	fp       string // 发送方指纹：App 按它把事件分给对应设备的悬浮球
	sender   DeviceInfo
	via      string
	files    map[string]FileDto
	tokens   map[string]string // fileId → token
	done     map[string]bool
	busy     map[string]bool // 正在传的
	total    int64
	got      int64
	last     time.Time
	accepted bool
}

func newServer(c *Engine) *server {
	s := &server{c: c, waiting: map[string]chan bool{}, pinFails: map[string]int{}}
	s.tls = &tls.Config{
		Certificates: []tls.Certificate{c.id.cert},
		ClientAuth:   tls.RequestClientCert, // 要但不强制：老版本、网页端可能不带
		NextProtos:   []string{"http/1.1"},
	}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /api/localsend/v1/info", s.handleInfo)
	mux.HandleFunc("GET "+apiPrefix+"/info", s.handleInfo)
	mux.HandleFunc("POST "+apiPrefix+"/register", s.handleRegister)
	mux.HandleFunc("POST "+apiPrefix+"/prepare-upload", s.handlePrepare)
	mux.HandleFunc("POST "+apiPrefix+"/upload", s.handleUpload)
	mux.HandleFunc("POST "+apiPrefix+"/cancel", s.handleCancel)
	s.http = &http.Server{Handler: mux, ReadHeaderTimeout: 20 * time.Second, ErrorLog: log.New(io.Discard, "", 0),
		ConnContext: func(ctx context.Context, c net.Conn) context.Context {
			if t, ok := c.(*tls.Conn); ok {
				if _, ok := t.NetConn().(tailnetConn); ok {
					return context.WithValue(ctx, viaKey{}, "tailnet")
				}
			}
			return ctx
		}}
	return s
}

func (s *server) serve(ln net.Listener) { go s.http.Serve(tls.NewListener(ln, s.tls)) }

// serveTailnet：tailnet 上的监听。从这里进来的连接打上记号，“仅自己的设备自动接收”先看这个记号（再看是不是自己的机器，见 fromMine），
// 不看对方 IP（局域网里的人可以把自己的地址设成 100.x 来冒充）。
func (s *server) serveTailnet(ln net.Listener) {
	go s.http.Serve(tls.NewListener(tailnetListener{ln}, s.tls))
}

type tailnetListener struct{ net.Listener }
type tailnetConn struct{ net.Conn }

func (l tailnetListener) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if err != nil {
		return nil, err
	}
	return tailnetConn{c}, nil
}

type viaKey struct{}

// viaOf：这个请求是从 tailnet 还是局域网进来的。
// 电脑上用系统的 Tailscale（没有自己的 tailnet 监听）：看对方是不是 tailnet 地址。
// 这样判断是可靠的：回给 100.x 的包由系统路由进 Tailscale，冒充的人收不到，TCP 连不上。
func (s *server) viaOf(r *http.Request) string {
	if v, ok := r.Context().Value(viaKey{}).(string); ok {
		return v
	}
	if s.c.systemTailnet {
		if ip, err := netip.ParseAddr(remoteIP(r)); err == nil && isTailnetIP(ip) {
			return "tailnet"
		}
	}
	return "lan"
}

// fromMine：从 tailnet 进来，而且是自己的机器。tailnet 里还可能有别人的机器和共享的服务器，它们不算。
func (s *server) fromMine(r *http.Request) bool {
	return s.viaOf(r) == "tailnet" && s.c.ownPeer(remoteIP(r))
}

func (s *server) close() { s.http.Close() }

func remoteIP(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		return ip.Unmap().String()
	}
	return host
}

// senderFingerprint：带了证书就以证书为准；没带（http、老客户端）就信它自己说的。
// ok=false 表示证书和它说的不一样。
func senderFingerprint(r *http.Request, claimed string) (string, bool) {
	fp, ok, _ := verifiedFingerprint(r, claimed)
	return fp, ok
}

// verifiedFingerprint 同上，另外说明指纹是不是证书验证过的。
func verifiedFingerprint(r *http.Request, claimed string) (fp string, ok, verified bool) {
	if r.TLS != nil && len(r.TLS.PeerCertificates) > 0 {
		fp := fingerprintOf(r.TLS.PeerCertificates[0].Raw)
		return fp, claimed == "" || strings.EqualFold(fp, claimed), true
	}
	return claimed, true, false
}

func (s *server) myInfo() DeviceInfo {
	info := s.c.info()
	info.Port, info.Protocol = 0, "" // 官方的 info / register 回复里没有这两个
	return info
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(v)
}

func (s *server) handleInfo(w http.ResponseWriter, r *http.Request) { writeJSON(w, s.myInfo()) }

func (s *server) handleRegister(w http.ResponseWriter, r *http.Request) {
	var info DeviceInfo
	if err := json.NewDecoder(io.LimitReader(r.Body, 64<<10)).Decode(&info); err != nil {
		http.Error(w, "Invalid body", http.StatusBadRequest)
		return
	}
	if fp, ok, verified := verifiedFingerprint(r, info.Fingerprint); ok && fp != s.c.id.fingerprint {
		if verified && !s.c.trusted.has(fp) && s.fromMine(r) {
			s.c.trusted.add(fp)
		}
		ip := remoteIP(r)
		proto := info.Protocol
		if proto == "" {
			proto = "https"
		}
		s.c.devices.seen(info, fp, address{Host: ip, Port: portOr(info.Port), Protocol: proto, Via: s.viaOf(r)}, "")
	}
	writeJSON(w, s.myInfo())
}

func (s *server) checkPin(w http.ResponseWriter, r *http.Request) bool {
	want := s.c.config().PIN
	if want == "" {
		return true
	}
	ip := remoteIP(r)
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.pinFails[ip] >= maxPinAttempts {
		http.Error(w, "Too many requests", http.StatusTooManyRequests)
		return false
	}
	got := r.URL.Query().Get("pin")
	if got == "" {
		http.Error(w, "PIN required", http.StatusUnauthorized)
		return false
	}
	if got != want {
		s.pinFails[ip]++
		http.Error(w, "Invalid PIN", http.StatusUnauthorized)
		return false
	}
	delete(s.pinFails, ip)
	return true
}

// active：现在有没有正在进行的会话（太久没动静的当它断了）。
func (s *server) activeLocked() bool {
	if s.session == nil {
		return false
	}
	if time.Since(s.session.last) > 2*time.Minute {
		s.endLocked("canceled")
		return false
	}
	return true
}

func (s *server) handlePrepare(w http.ResponseWriter, r *http.Request) {
	var req PrepareUploadRequest
	if err := json.NewDecoder(io.LimitReader(r.Body, 8<<20)).Decode(&req); err != nil || len(req.Files) == 0 {
		http.Error(w, "Invalid body", http.StatusBadRequest)
		return
	}
	fp, ok, verified := verifiedFingerprint(r, req.Info.Fingerprint)
	if !ok {
		http.Error(w, "Fingerprint does not match the client certificate", http.StatusForbidden)
		return
	}
	if !s.checkPin(w, r) {
		return
	}
	ip := remoteIP(r)
	via := s.viaOf(r)
	// 在 tailnet 上见过的自己的设备：从局域网来也算
	trusted := verified && s.c.trusted.has(fp)
	if !trusted && s.fromMine(r) {
		trusted = true
		if verified {
			s.c.trusted.add(fp)
		}
	}
	if req.Info.Port != 0 {
		s.c.devices.seen(req.Info, fp, address{Host: ip, Port: req.Info.Port, Protocol: orHTTPS(req.Info.Protocol), Via: via}, "")
	}

	if msg, ok := isMessage(req.Files); ok {
		s.c.emit(map[string]any{"type": "message", "from": req.Info.Alias, "fingerprint": fp, "via": via, "trusted": trusted, "text": *msg.Preview})
		w.WriteHeader(http.StatusNoContent)
		return
	}

	s.mu.Lock()
	if s.activeLocked() {
		s.mu.Unlock()
		http.Error(w, "Blocked by another session", http.StatusConflict)
		return
	}
	sess := &inSession{id: randomID(), senderIP: ip, fp: fp, sender: req.Info, via: via, files: req.Files,
		tokens: map[string]string{}, done: map[string]bool{}, busy: map[string]bool{}, last: time.Now()}
	for _, f := range req.Files {
		sess.total += f.Size
	}
	s.session = sess
	s.mu.Unlock()

	files := []map[string]any{}
	for _, f := range req.Files {
		files = append(files, map[string]any{"id": f.ID, "name": f.FileName, "size": f.Size, "type": f.FileType})
	}
	event := map[string]any{"type": "request", "id": sess.id, "from": req.Info.Alias, "fingerprint": fp, "via": via, "trusted": trusted, "files": files, "total": sess.total}

	cfg := s.c.config()
	accept := cfg.AutoAccept || (cfg.AutoAcceptTailnet && trusted)
	if !accept {
		decision := make(chan bool, 1)
		s.mu.Lock()
		s.waiting[sess.id] = decision
		s.mu.Unlock()
		s.c.emit(event)
		select {
		case accept = <-decision:
		case <-r.Context().Done(): // 对方不等了
		case <-time.After(5 * time.Minute):
		}
		s.mu.Lock()
		delete(s.waiting, sess.id)
		s.mu.Unlock()
		if !accept {
			s.mu.Lock()
			if s.session == sess {
				s.endLocked("rejected")
			}
			s.mu.Unlock()
			http.Error(w, "Rejected", http.StatusForbidden)
			return
		}
	} else {
		event["auto"] = true
		s.c.emit(event)
	}

	s.mu.Lock()
	if s.session != sess { // 等的时候被取消了
		s.mu.Unlock()
		http.Error(w, "Rejected", http.StatusForbidden)
		return
	}
	sess.accepted = true
	sess.last = time.Now()
	res := PrepareUploadResponse{SessionID: sess.id, Files: map[string]string{}}
	for id := range req.Files {
		token := randomID()
		sess.tokens[id] = token
		res.Files[id] = token
	}
	s.mu.Unlock()
	writeJSON(w, res)
}

func orHTTPS(p string) string {
	if p == "" {
		return "https"
	}
	return p
}

// Respond：用户对收文件的请求点了“接收”或“拒绝”。
func (c *Engine) Respond(requestID string, accept bool) {
	c.server.mu.Lock()
	ch := c.server.waiting[requestID]
	c.server.mu.Unlock()
	if ch != nil {
		select {
		case ch <- accept:
		default:
		}
	}
}

// CancelReceive：用户在这边取消正在收的文件。
func (c *Engine) CancelReceive() {
	c.server.mu.Lock()
	if c.server.session != nil {
		c.server.endLocked("canceled")
	}
	c.server.mu.Unlock()
}

func (s *server) endLocked(state string) {
	sess := s.session
	s.session = nil
	if sess == nil {
		return
	}
	if ch := s.waiting[sess.id]; ch != nil {
		select {
		case ch <- false:
		default:
		}
	}
	go s.c.emit(map[string]any{"type": "receive", "id": sess.id, "from": sess.sender.Alias, "fingerprint": sess.fp, "state": state, "got": sess.got, "total": sess.total})
}

func (s *server) handleUpload(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	sid, fid, token := q.Get("sessionId"), q.Get("fileId"), q.Get("token")
	if sid == "" || fid == "" || token == "" {
		http.Error(w, "Missing parameters", http.StatusBadRequest)
		return
	}
	s.mu.Lock()
	sess := s.session
	if sess == nil || sess.id != sid || !sess.accepted || sess.tokens[fid] != token || sess.senderIP != remoteIP(r) || sess.busy[fid] || sess.done[fid] {
		s.mu.Unlock()
		http.Error(w, "Invalid token or IP address", http.StatusForbidden)
		return
	}
	sess.busy[fid] = true
	sess.last = time.Now()
	file := sess.files[fid]
	s.mu.Unlock()

	saved, err := s.receiveFile(r.Context(), sess, file, r.Body)

	s.mu.Lock()
	delete(sess.busy, fid)
	if err != nil {
		s.mu.Unlock()
		status := http.StatusInternalServerError
		if errors.Is(err, errChecksum) {
			status = http.StatusUnprocessableEntity
		}
		http.Error(w, err.Error(), status)
		return
	}
	sess.done[fid] = true
	finished := s.session == sess && len(sess.done) == len(sess.tokens)
	if finished {
		s.session = nil
	}
	s.mu.Unlock()
	s.c.emit(map[string]any{"type": "received", "session": sess.id, "from": sess.sender.Alias, "fingerprint": sess.fp, "via": sess.via,
		"name": saved.name, "uri": saved.uri, "path": saved.path, "mime": file.FileType, "size": file.Size})
	if finished {
		s.c.emit(map[string]any{"type": "receive", "id": sess.id, "from": sess.sender.Alias, "fingerprint": sess.fp, "state": "done", "got": sess.total, "total": sess.total})
	}
	w.WriteHeader(http.StatusOK)
}

func (s *server) handleCancel(w http.ResponseWriter, r *http.Request) {
	sid := r.URL.Query().Get("sessionId")
	s.mu.Lock()
	if s.session != nil && (sid == "" || s.session.id == sid) && s.session.senderIP == remoteIP(r) {
		s.endLocked("canceled")
	}
	s.mu.Unlock()
	w.WriteHeader(http.StatusOK)
}

var errChecksum = errors.New("Checksum mismatch")

type savedFile struct{ name, uri, path string }

// receiveFile 把上传的内容写到输出位置：安卓上是 MediaStore，电脑上是 SaveDir。
func (s *server) receiveFile(ctx context.Context, sess *inSession, f FileDto, body io.Reader) (savedFile, error) {
	name := safeName(f.FileName)
	var out *os.File
	var saved savedFile
	finish := func(bool) {}
	if p := s.c.platform; p != nil {
		res, err := p.OpenOutput(name, f.FileType)
		if err != nil {
			return saved, err
		}
		var target struct {
			Fd   int    `json:"fd"`
			ID   string `json:"id"`
			Name string `json:"name"`
		}
		if err := json.Unmarshal([]byte(res), &target); err != nil || target.Fd <= 0 {
			return saved, fmt.Errorf("建不了文件：%s", res)
		}
		out = os.NewFile(uintptr(target.Fd), name)
		saved.uri = target.ID
		saved.name = name
		if target.Name != "" {
			saved.name = target.Name
		}
		finish = func(ok bool) { p.CloseOutput(target.ID, ok) }
	} else {
		dir := s.c.config().SaveDir
		if dir == "" {
			dir = filepath.Join(s.c.dir, "received")
		}
		if err := os.MkdirAll(dir, 0o755); err != nil {
			return saved, err
		}
		path := uniquePath(dir, name)
		var err error
		if out, err = os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644); err != nil {
			return saved, err
		}
		saved.path, saved.name = path, filepath.Base(path)
		finish = func(ok bool) {
			if !ok {
				os.Remove(path)
			}
		}
	}

	hash := sha256.New()
	last := time.Now()
	var copied int64
	buf := make([]byte, 256<<10)
	var err error
	for {
		n, rerr := body.Read(buf)
		if n > 0 {
			if _, werr := out.Write(buf[:n]); werr != nil {
				err = werr
				break
			}
			hash.Write(buf[:n])
			copied += int64(n)
			s.mu.Lock()
			sess.got += int64(n)
			sess.last = time.Now()
			got, total := sess.got, sess.total
			s.mu.Unlock()
			if time.Since(last) > 250*time.Millisecond {
				last = time.Now()
				s.c.emit(map[string]any{"type": "receive", "id": sess.id, "from": sess.sender.Alias, "fingerprint": sess.fp, "state": "receiving", "got": got, "total": total, "name": name})
			}
		}
		if rerr == io.EOF {
			break
		}
		if rerr != nil {
			err = rerr
			break
		}
		if ctx.Err() != nil {
			err = ctx.Err()
			break
		}
	}
	if err == nil && f.SHA256 != nil && *f.SHA256 != "" && !strings.EqualFold(hex.EncodeToString(hash.Sum(nil)), *f.SHA256) {
		err = errChecksum
	}
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	finish(err == nil)
	if err != nil {
		s.mu.Lock()
		sess.got -= copied
		s.mu.Unlock()
	}
	return saved, err
}

// safeName：对方给的文件名可能带路径，只留最后一段。
func safeName(name string) string {
	name = strings.ReplaceAll(name, "\\", "/")
	name = filepath.Base(name)
	name = strings.Map(func(r rune) rune {
		if r < 32 || strings.ContainsRune(`<>:"|?*`, r) {
			return '_'
		}
		return r
	}, name)
	if name == "" || name == "." || name == ".." || name == "/" {
		name = "file"
	}
	return name
}

func uniquePath(dir, name string) string {
	ext := filepath.Ext(name)
	base := strings.TrimSuffix(name, ext)
	path := filepath.Join(dir, name)
	for i := 1; ; i++ {
		if _, err := os.Stat(path); os.IsNotExist(err) {
			return path
		}
		path = filepath.Join(dir, fmt.Sprintf("%s (%d)%s", base, i, ext))
	}
}
