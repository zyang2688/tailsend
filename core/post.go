package core

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"sync"
	"time"
)

// 给 App 用的通用 POST：发一段内容，回答一行一行地来（对方边算边发）。地址由 App 传，核心里不写任何地址。
// 走哪个网络和 Fetch 一样（见 fetch.go）。

const (
	postLine = 1 << 20          // 一行最长 1 MB
	postIdle = 45 * time.Second // 这么久一个字节都没来（对方应该隔一会儿发个空行）就当断了
)

// Lines 收回答的每一行（不含换行）；空行不给。
type Lines interface {
	OnLine(text string)
}

var post struct {
	mu     sync.Mutex
	cancel context.CancelFunc
}

// Post：POST 一个地址，每来一行就叫一次 lines.OnLine，对方发完才返回。非 2xx 返回错误，
// 内容是 {"error":"…"} 时用它的文字。同一时间只有一个，再叫会取消上一个；CancelPost 可以取消。
func (c *Engine) Post(url, contentType string, body []byte, lines Lines) error {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	post.mu.Lock()
	if post.cancel != nil {
		post.cancel()
	}
	post.cancel = cancel // 函数不能比较，所以结束时不清空：再叫一次 cancel 没有副作用
	post.mu.Unlock()

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, bytes.NewReader(body))
	if err != nil {
		return fmt.Errorf("地址不对：%v", err)
	}
	req.Header.Set("Content-Type", contentType)
	client := c.httpClient()
	defer client.CloseIdleConnections()
	res, err := client.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			return errFetchCanceled
		}
		if errors.Is(err, errOffline) {
			return errOffline
		}
		return err
	}
	defer res.Body.Close()
	if res.StatusCode < 200 || res.StatusCode > 299 {
		var said struct {
			Error string `json:"error"`
		}
		text, _ := io.ReadAll(io.LimitReader(res.Body, 64<<10))
		if json.Unmarshal(text, &said) == nil && said.Error != "" {
			return errors.New(said.Error)
		}
		return fmt.Errorf("服务器返回 %s", res.Status)
	}

	silent := false
	var mu sync.Mutex
	idle := time.AfterFunc(postIdle, func() {
		mu.Lock()
		silent = true
		mu.Unlock()
		cancel()
	})
	defer idle.Stop()
	in := bufio.NewScanner(res.Body)
	in.Buffer(make([]byte, 0, 64<<10), postLine)
	for in.Scan() {
		idle.Reset(postIdle)
		if ctx.Err() != nil {
			break
		}
		if text := in.Text(); text != "" {
			lines.OnLine(text)
		}
	}
	mu.Lock()
	defer mu.Unlock()
	if silent {
		return errors.New("对方没有动静了")
	}
	if ctx.Err() != nil {
		return errFetchCanceled
	}
	return in.Err()
}

// CancelPost：取消正在进行的 Post（它会返回“已取消”）。
func (c *Engine) CancelPost() {
	post.mu.Lock()
	defer post.mu.Unlock()
	if post.cancel != nil {
		post.cancel()
	}
}
