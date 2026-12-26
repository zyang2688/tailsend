package core

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"sync"
	"time"
)

// OutFile：要发的一个文件。安卓那边传打开好的 fd（Go 用完会关掉）；电脑上测试可以传路径。
type OutFile struct {
	Name string `json:"name"`
	Size int64  `json:"size"`
	Mime string `json:"mime"`
	Fd   int    `json:"fd"`
	Path string `json:"path"`
}

type sending struct {
	id     string
	cancel context.CancelFunc
}

func randomID() string {
	b := make([]byte, 12)
	rand.Read(b)
	return hex.EncodeToString(b)
}

// Send 把文件发给设备 deviceKey，马上返回这次发送的 id，进度从 OnEvent 来（type=send）。
// files 是 OutFile 的 JSON 数组。pin 是对方要求的 PIN，不知道就传空串。
func (c *Engine) Send(deviceKey, files, pin string) (string, error) {
	var list []OutFile
	if err := json.Unmarshal([]byte(files), &list); err != nil {
		return "", err
	}
	if len(list) == 0 {
		return "", errors.New("没有要发的文件")
	}
	return c.startSend(deviceKey, list, "", pin)
}

// SendText 发一条文字消息。
func (c *Engine) SendText(deviceKey, text, pin string) (string, error) {
	if text == "" {
		return "", errors.New("没有内容")
	}
	return c.startSend(deviceKey, nil, text, pin)
}

// CancelSend 取消一次发送。
func (c *Engine) CancelSend(id string) {
	c.mu.Lock()
	s := c.sends[id]
	c.mu.Unlock()
	if s != nil {
		s.cancel()
	}
}

func (c *Engine) startSend(deviceKey string, files []OutFile, text, pin string) (string, error) {
	dev, ok := c.devices.get(deviceKey)
	if !ok {
		closeAll(files)
		return "", errors.New("设备不在列表里了")
	}
	id := randomID()
	ctx, cancel := context.WithCancel(c.ctx)
	c.mu.Lock()
	c.sends[id] = &sending{id: id, cancel: cancel}
	c.mu.Unlock()
	go func() {
		defer func() {
			cancel()
			c.mu.Lock()
			delete(c.sends, id)
			c.mu.Unlock()
		}()
		c.runSend(ctx, id, dev, files, text, pin)
	}()
	return id, nil
}

func closeAll(files []OutFile) {
	for _, f := range files {
		if f.Fd > 0 {
			os.NewFile(uintptr(f.Fd), f.Name).Close()
		}
	}
}

type outgoing struct {
	dto  FileDto
	open func() (io.ReadCloser, error)
}

func (c *Engine) runSend(ctx context.Context, id string, dev Device, files []OutFile, text, pin string) {
	var total int64
	report := func(state string, sent int64, err error, extra map[string]any) {
		ev := map[string]any{"type": "send", "id": id, "device": dev.Key, "alias": dev.Alias, "state": state, "sent": sent, "total": total}
		if err != nil {
			ev["error"] = err.Error()
			var pe *pinError
			if errors.As(err, &pe) {
				ev["needPin"] = true
			}
		}
		for k, v := range extra {
			ev[k] = v
		}
		c.emit(ev)
	}

	// 先把要发的东西都准备好：fd 包成文件，量出大小
	items := map[string]outgoing{}
	var order []string
	var opened []*os.File
	defer func() {
		for _, f := range opened {
			f.Close()
		}
	}()
	if text != "" {
		fid := randomID()
		data := []byte(text)
		dto := FileDto{ID: fid, FileName: fid + ".txt", Size: int64(len(data)), FileType: "text/plain"}
		if len(data) <= maxMessageBytes {
			dto.Preview = ptr(text)
		}
		items[fid] = outgoing{dto: dto, open: func() (io.ReadCloser, error) { return io.NopCloser(bytes.NewReader(data)), nil }}
		order = append(order, fid)
		total = dto.Size
	}
	for _, f := range files {
		var file *os.File
		var err error
		if f.Fd > 0 {
			file = os.NewFile(uintptr(f.Fd), f.Name)
		} else {
			file, err = os.Open(f.Path)
		}
		if err != nil || file == nil {
			report("failed", 0, fmt.Errorf("打不开 %s", f.Name), nil)
			return
		}
		opened = append(opened, file)
		size := f.Size
		if st, err := file.Stat(); err == nil && st.Mode().IsRegular() {
			size = st.Size()
		}
		mime := f.Mime
		if mime == "" {
			mime = "application/octet-stream"
		}
		fid := randomID()
		dto := FileDto{ID: fid, FileName: f.Name, Size: size, FileType: mime}
		items[fid] = outgoing{dto: dto, open: func() (io.ReadCloser, error) {
			if _, err := file.Seek(0, io.SeekStart); err != nil {
				return nil, err
			}
			return io.NopCloser(file), nil
		}}
		order = append(order, fid)
		total += size
	}
	extra := map[string]any{"count": len(order)}
	if text != "" {
		extra["text"] = true
	}

	// prepare-upload：对方可能要弹窗问人，所以不设超时；连不上就换下一个地址
	body := PrepareUploadRequest{Info: c.info(), Files: map[string]FileDto{}}
	for fid, it := range items {
		body.Files[fid] = it.dto
	}
	data, _ := json.Marshal(body)
	report("waiting", 0, nil, extra)
	var res *http.Response
	var used address
	var lastErr error = errors.New("没有可用的地址")
	for _, addr := range dev.Addresses {
		client := c.client(addr, dev.Fingerprint)
		req, _ := http.NewRequestWithContext(ctx, http.MethodPost, withQuery(baseURL(addr)+"/prepare-upload", "pin", pin), bytes.NewReader(data))
		req.Header.Set("Content-Type", "application/json")
		r, err := client.Do(req)
		if err != nil {
			lastErr = err
			if ctx.Err() != nil || errors.Is(err, errFingerprint) {
				break
			}
			continue
		}
		res, used = r, addr
		break
	}
	if res == nil {
		if ctx.Err() != nil {
			report("canceled", 0, nil, extra)
		} else {
			c.devices.doubt(dev.Key) // 可能对方已经退出了，早点去确认
			report("failed", 0, lastErr, extra)
		}
		return
	}
	extra["via"] = used.Via
	client := c.client(used, dev.Fingerprint)
	defer client.CloseIdleConnections()
	if res.StatusCode == http.StatusNoContent { // 文字消息，或者对方说不用传
		res.Body.Close()
		report("done", total, nil, extra)
		return
	}
	if res.StatusCode != http.StatusOK {
		err := httpError(res)
		res.Body.Close()
		report("failed", 0, err, extra)
		return
	}
	var prepared PrepareUploadResponse
	err := json.NewDecoder(io.LimitReader(res.Body, 1<<20)).Decode(&prepared)
	res.Body.Close()
	if err != nil {
		report("failed", 0, fmt.Errorf("对方的回复看不懂：%v", err), extra)
		return
	}

	cancelRemote := func() {
		cctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		req, _ := http.NewRequestWithContext(cctx, http.MethodPost, withQuery(baseURL(used)+"/cancel", "sessionId", prepared.SessionID), nil)
		if r, err := client.Do(req); err == nil {
			r.Body.Close()
		}
	}

	// 一个一个传。对方可能只要其中一部分（没给 token 的跳过）
	var sent int64
	var mu sync.Mutex
	last := time.Time{}
	progress := func(n int64) {
		mu.Lock()
		sent += n
		now, s := time.Now(), sent
		emit := now.Sub(last) > 250*time.Millisecond
		if emit {
			last = now
		}
		mu.Unlock()
		if emit {
			report("sending", s, nil, extra)
		}
	}
	for _, fid := range order {
		token, ok := prepared.Files[fid]
		if !ok {
			continue
		}
		it := items[fid]
		reader, err := it.open()
		if err != nil {
			cancelRemote()
			report("failed", sent, err, extra)
			return
		}
		u := withQuery(baseURL(used)+"/upload", "sessionId", prepared.SessionID, "fileId", fid, "token", token)
		req, _ := http.NewRequestWithContext(ctx, http.MethodPost, u, &countingReader{r: reader, add: progress})
		req.ContentLength = it.dto.Size
		req.Header.Set("Content-Type", "application/octet-stream")
		r, err := client.Do(req)
		reader.Close()
		if err != nil {
			if ctx.Err() != nil {
				cancelRemote()
				report("canceled", sent, nil, extra)
			} else {
				report("failed", sent, err, extra)
			}
			return
		}
		if r.StatusCode != http.StatusOK {
			err := httpError(r)
			r.Body.Close()
			report("failed", sent, err, extra)
			return
		}
		r.Body.Close()
	}
	report("done", total, nil, extra)
}

type countingReader struct {
	r   io.Reader
	add func(int64)
}

func (c *countingReader) Read(p []byte) (int, error) {
	n, err := c.r.Read(p)
	if n > 0 {
		c.add(int64(n))
	}
	return n, err
}
