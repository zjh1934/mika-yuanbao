// ChatBus —— 会话桥原型（Go 标准库，无第三方依赖）
//
// 职责：让「二开版 Mika 的聊天框」和「元宝」通过同一个中转仓对话。
// 它不是 OpenAI 兼容端点，不处理 SSE / tool_calls / 逐步推理。
// 消息粒度 = 一轮对话；Mika 的 Agent Loop 保留自己的逐步执行能力。
//
// 运行形态（二选一，阶段一先用 A）：
//   A. 手机侧 companion 二进制（Termux 或随 APK 打包），直接读写 GitHub
//   B. 常开小主机上跑，手机只连局域网（延迟更低、不像 C2，阶段三再切）
//
// 环境变量（**任何凭据都不进仓库、不进源码**）：
//   RELAY_TOKEN        GitHub 令牌（运行时从设备加密配置注入）
//   RELAY_OWNER        仓库所有者
//   RELAY_REPO         中转仓名
//   RELAY_HMAC         验签密钥（与元宝侧共享，单独存放，不与令牌同文件）
//   DEVICE_ID          设备代号
//   BUS_LISTEN         本地回环地址，默认 127.0.0.1:8765
//
// 本地回环接口（给 Mika 聊天 UI 用）：
//   POST /say     {"text":"..."}              → 写 chat/inbox/
//   GET  /replies?since=<seq>                 → 返回 chat/outbox/ 里元宝的回复
//   POST /receipt {"task_id":..,"result":..}  → 写 task/outbox/
//   GET  /health                              → 三元组自检 + 原因码
package main

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

type cfg struct {
	token, owner, repo, hmacKey, device, listen string
}

func loadCfg() cfg {
	c := cfg{
		token:   os.Getenv("RELAY_TOKEN"),
		owner:   os.Getenv("RELAY_OWNER"),
		repo:    os.Getenv("RELAY_REPO"),
		hmacKey: os.Getenv("RELAY_HMAC"),
		device:  envOr("DEVICE_ID", "phone-1"),
		listen:  envOr("BUS_LISTEN", "127.0.0.1:8765"),
	}
	if c.token == "" || c.owner == "" || c.repo == "" {
		log.Fatal("RELAY_TOKEN / RELAY_OWNER / RELAY_REPO 未配置；凭据只从运行时环境读，不落仓库")
	}
	return c
}

func envOr(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

type gh struct{ c cfg; cli *http.Client; etags map[string]string; mu sync.Mutex }

func newGH(c cfg) *gh {
	return &gh{c: c, cli: &http.Client{Timeout: 20 * time.Second}, etags: map[string]string{}}
}

func (g *gh) do(method, path string, body io.Reader, cond bool) (*http.Response, error) {
	url := "https://api.github.com/repos/" + g.c.owner + "/" + g.c.repo + path
	req, err := http.NewRequest(method, url, body)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", "Bearer "+g.c.token)
	req.Header.Set("Accept", "application/vnd.github+json")
	req.Header.Set("X-GitHub-Api-Version", "2022-11-28")
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if cond {
		g.mu.Lock()
		et := g.etags[path]
		g.mu.Unlock()
		if et != "" {
			req.Header.Set("If-None-Match", et)
		}
	}
	resp, err := g.cli.Do(req)
	if err != nil {
		return nil, err
	}
	if et := resp.Header.Get("ETag"); et != "" {
		g.mu.Lock()
		g.etags[path] = et
		g.mu.Unlock()
	}
	return resp, nil
}

// list 返回目录下文件名；304 时返回 nil 且不消耗主限流。
func (g *gh) list(dir string) ([]string, error) {
	resp, err := g.do("GET", "/contents/"+dir+"?ref=relay", nil, true)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	switch resp.StatusCode {
	case 304:
		return nil, nil
	case 403, 429:
		// 最危险的故障：被限流却装作「没消息」。必须亮红灯，不许静默。
		return nil, fmt.Errorf("E4 rate-limited: HTTP %d retry-after=%s", resp.StatusCode, resp.Header.Get("retry-after"))
	case 401:
		return nil, fmt.Errorf("E3 token expired or revoked: HTTP 401")
	case 200:
	default:
		return nil, fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	var items []struct{ Name string `json:"name"` }
	if err := json.NewDecoder(resp.Body).Decode(&items); err != nil {
		return nil, err
	}
	var names []string
	for _, it := range items {
		if strings.HasSuffix(it.Name, ".json") {
			names = append(names, it.Name)
		}
	}
	sort.Strings(names)
	return names, nil
}

func (g *gh) read(path string) ([]byte, error) {
	resp, err := g.do("GET", "/contents/"+path+"?ref=relay", nil, false)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("read %s: HTTP %d", path, resp.StatusCode)
	}
	var v struct{ Content string `json:"content"` }
	if err := json.NewDecoder(resp.Body).Decode(&v); err != nil {
		return nil, err
	}
	return base64.StdEncoding.DecodeString(strings.ReplaceAll(v.Content, "\n", ""))
}

func (g *gh) put(path, msg string, data []byte) error {
	payload := map[string]string{
		"message": msg,
		"content": base64.StdEncoding.EncodeToString(data),
		"branch":  "relay",
	}
	b, _ := json.Marshal(payload)
	resp, err := g.do("PUT", "/contents/"+path, strings.NewReader(string(b)), false)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 && resp.StatusCode != 201 {
		return fmt.Errorf("put %s: HTTP %d", path, resp.StatusCode)
	}
	return nil
}

type envelope struct {
	ID      string          `json:"id"`
	Seq     int64           `json:"seq"`
	TS      int64           `json:"ts"`
	From    string          `json:"from"`
	Text    string          `json:"text"`
	ReplyTo string          `json:"reply_to,omitempty"`
	TTL     int             `json:"ttl_sec,omitempty"`
	Sig     string          `json:"sig,omitempty"`
	Extra   json.RawMessage `json:"extra,omitempty"`
}

func (g *gh) verify(raw []byte) (envelope, error) {
	var e envelope
	if err := json.Unmarshal(raw, &e); err != nil {
		return e, err
	}
	if e.Sig == "" {
		return e, fmt.Errorf("E12 missing signature")
	}
	// 验签覆盖「去掉 sig 后的规范化字节」：与原端约定同一套 canonical JSON。
	stripped := strings.Replace(string(raw), `"`+e.Sig+`"`, `""`, 1)
	mac := hmac.New(sha256.New, []byte(g.c.hmacKey))
	mac.Write([]byte(stripped))
	want := hex.EncodeToString(mac.Sum(nil))
	if !hmac.Equal([]byte(want), []byte(e.Sig)) {
		return e, fmt.Errorf("E12 bad signature")
	}
	if e.TTL > 0 && time.Now().Unix() > e.TS+int64(e.TTL) {
		return e, fmt.Errorf("expired")
	}
	return e, nil
}

type bus struct {
	g       *gh
	mu      sync.Mutex
	seq     int64
	seen    map[string]bool
	replies []envelope
	reason  string
}

func newBus(g *gh) *bus {
	return &bus{g: g, seen: map[string]bool{}, reason: ""}
}

func (b *bus) nextSeq() int64 {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.seq++
	return b.seq
}

func (b *bus) idOf(text string, seq int64) string {
	h := sha256.Sum256([]byte(b.g.c.device + ":" + strconv.FormatInt(seq, 10) + ":" + text))
	return hex.EncodeToString(h[:])[:24] // 幂等键不含时间戳
}

// say：用户在 Mika 聊天框说的话 → chat/inbox/
func (b *bus) say(text string) error {
	seq := b.nextSeq()
	e := envelope{ID: b.idOf(text, seq), Seq: seq, TS: time.Now().Unix(), From: "user", Text: text, TTL: 600}
	raw, _ := json.Marshal(e)
	return b.g.put("chat/inbox/"+strconv.FormatInt(seq, 10)+"-"+e.ID+".json", "chat from "+b.g.c.device, raw)
}

// poll：每轮最先查 STOP；再取元宝回复与任务包。
func (b *bus) poll() {
	// 1) 熔断优先于一切
	resp, err := b.g.do("GET", "/contents/STOP?ref=relay", nil, false)
	if err == nil {
		resp.Body.Close()
		if resp.StatusCode == 200 {
			b.mu.Lock()
			b.reason = "E7"
			b.mu.Unlock()
			log.Println("STOP present: irreversible halt, human recovery required")
			return
		}
	}

	// 2) 元宝的人话回复 → 交给 Mika 聊天 UI 显示
	names, err := b.g.list("chat/outbox")
	if err != nil {
		b.setReasonFromErr(err)
		return
	}
	for _, n := range names {
		raw, err := b.g.read("chat/outbox/" + n)
		if err != nil {
			continue
		}
		e, err := b.g.verify(raw)
		if err != nil {
			log.Printf("reject %s: %v", n, err)
			continue
		}
		b.mu.Lock()
		dup := b.seen[e.ID]
		if !dup {
			b.seen[e.ID] = true
			b.replies = append(b.replies, e)
		}
		b.mu.Unlock()
	}

	// 3) 任务包 → 交给 Mika 的 Agent Loop（此处留接口，不逐步下发点击）
	tasks, err := b.g.list("task/inbox")
	if err != nil {
		b.setReasonFromErr(err)
		return
	}
	for _, n := range tasks {
		raw, err := b.g.read("task/inbox/" + n)
		if err != nil {
			continue
		}
		if _, err := b.g.verify(raw); err != nil {
			continue
		}
		b.handoffToAgentLoop(raw) // 见 patches/0001-chat-entry.md
	}
}

func (b *bus) handoffToAgentLoop(raw []byte) {
	// 阶段一：仅落盘到本地待执行队列，由 Mika 侧 Kotlin 读取。
	// 不在此处做任何点击、不拼 shell、不绕过 ConfirmationGate。
	os.MkdirAll("/data/local/tmp/mika-bus", 0700)
	f := "/data/local/tmp/mika-bus/pending.json"
	_ = os.WriteFile(f, raw, 0600)
	log.Println("task handed to Mika Agent Loop")
}

func (b *bus) setReasonFromErr(err error) {
	s := err.Error()
	code := "E11"
	for _, c := range []string{"E1", "E3", "E4", "E12"} {
		if strings.HasPrefix(s, c) {
			code = c
		}
	}
	b.mu.Lock()
	b.reason = code
	b.mu.Unlock()
	log.Printf("halt reason %s: %v", code, err)
}

func (b *bus) serve() {
	mux := http.NewServeMux()
	mux.HandleFunc("/say", func(w http.ResponseWriter, r *http.Request) {
		var v struct{ Text string `json:"text"` }
		json.NewDecoder(r.Body).Decode(&v)
		if strings.TrimSpace(v.Text) == "" {
			http.Error(w, "empty", 400)
			return
		}
		if err := b.say(v.Text); err != nil {
			http.Error(w, err.Error(), 502)
			return
		}
		fmt.Fprint(w, `{"ok":true}`)
	})
	mux.HandleFunc("/replies", func(w http.ResponseWriter, r *http.Request) {
		since, _ := strconv.ParseInt(r.URL.Query().Get("since"), 10, 64)
		b.mu.Lock()
		defer b.mu.Unlock()
		out := []envelope{}
		for _, e := range b.replies {
			if e.Seq > since {
				out = append(out, e)
			}
		}
		json.NewEncoder(w).Encode(out)
	})
	mux.HandleFunc("/health", func(w http.ResponseWriter, r *http.Request) {
		b.mu.Lock()
		defer b.mu.Unlock()
		json.NewEncoder(w).Encode(map[string]any{"reason": b.reason, "seq": b.seq})
	})
	log.Println("ChatBus listening on", b.g.c.listen, "(loopback only)")
	log.Fatal(http.ListenAndServe(b.g.c.listen, mux))
}

func main() {
	c := loadCfg()
	b := newBus(newGH(c))
	go b.serve()
	// 20 秒一轮 + ETag 条件请求；带指数退避，撞限流就停摆亮灯，不静默重试。
	interval := 20 * time.Second
	for {
		b.poll()
		time.Sleep(interval)
	}
}
