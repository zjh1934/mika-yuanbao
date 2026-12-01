package main

// Mika 本地任务客户端 —— 用 upstream 真实签名接线。
//
// 源码核验（wangzan101/Mika HEAD 834f331）：
//   RemoteTaskApi.kt:275   const val ROOT = "/api/v1"
//   RemoteTaskApi.kt:95    if (req.path == "$ROOT/tasks") { ... }   // POST 建任务
//   RemoteTaskService.kt   fun start(goal, conversation?, requestId?, attachments): RemoteTask
//   RemoteTasks.kt:51      fun start(goal, conversation, requestId?, attachments): StartOutcome
//   McpTaskTools.kt:187    const val RUN = "mika_run_task"（唯一必填 goal）
//
// 因此 bridge 不需要改 Mika 一行 Kotlin：把校验过的 ToolIntent 转成
// POST /api/v1/tasks 即可。任务会在 Mika 的对话界面里可见（mika_run_task 描述原文）。
//
// 认证由 RemoteHost 统一执行；本机回环请求不携带 GitHub 令牌。
// 真实执行、确认闸、黑名单全在 Mika 侧，本文件只提交一个「目标」。

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"time"
)

const apiRoot = "/api/v1"

type mikaClient struct {
	base  string        // 例：http://127.0.0.1:<port>
	token string        // Mika 本地 HTTP 的 bearer（不是 GitHub 令牌）
	cli   *http.Client
}

func newMikaClient(base, localToken string) *mikaClient {
	return &mikaClient{
		base:  base,
		token: localToken,
		cli:   &http.Client{Timeout: 30 * time.Second},
	}
}

type startTaskRequest struct {
	Goal         string `json:"goal"`
	Conversation string `json:"conversation,omitempty"`
	RequestID    string `json:"request_id,omitempty"`
}

type startTaskResponse struct {
	TaskID string `json:"task_id"`
	Status string `json:"status,omitempty"`
	Raw    json.RawMessage `json:"-"`
}

// start 把 ToolIntent 的 goal 交给 Mika。request_id 复用幂等键，
// 丢回复后可用它当 task_id 查状态（McpTaskTools 描述原文）。
func (m *mikaClient) start(r RemoteTaskRequest) (string, error) {
	body, _ := json.Marshal(startTaskRequest{
		Goal:         r.Goal,
		Conversation: r.Conversation,
		RequestID:    r.RequestID,
	})
	req, err := http.NewRequest(http.MethodPost, m.base+apiRoot+"/tasks", bytes.NewReader(body))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Accept", "application/json")
	if m.token != "" {
		req.Header.Set("Authorization", "Bearer "+m.token)
	}
	resp, err := m.cli.Do(req)
	if err != nil {
		// 本机服务没起来 ≠ 网络故障，不能退避重试刷屏。
		return "", fmt.Errorf("E10 mika local api unreachable: %w", err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	switch resp.StatusCode {
	case 200, 201, 202:
	case 409:
		return "", fmt.Errorf("E5 BLOCKED (needs phone / confirmation): %s", string(raw))
	case 503:
		return "", fmt.Errorf("E8 paused or unavailable: %s", string(raw))
	case 429:
		return "", fmt.Errorf("E4 local rate limit: %s", string(raw))
	default:
		return "", fmt.Errorf("mika start HTTP %d: %s", resp.StatusCode, string(raw))
	}
	var out map[string]any
	_ = json.Unmarshal(raw, &out)
	id, _ := out["task_id"].(string)
	if id == "" {
		// 上游返回形状以真实响应为准；拿不到就回退 request_id。
		id = r.RequestID
	}
	return id, nil
}

// status 只读查询。waiting_for_answer 时原样带回问题，绝不代答。
func (m *mikaClient) status(taskID string) (map[string]any, error) {
	req, err := http.NewRequest(http.MethodGet, m.base+apiRoot+"/tasks/"+taskID, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	if m.token != "" {
		req.Header.Set("Authorization", "Bearer "+m.token)
	}
	resp, err := m.cli.Do(req)
	if err != nil {
		return nil, fmt.Errorf("E10 %w", err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("status HTTP %d: %s", resp.StatusCode, string(raw))
	}
	var out map[string]any
	if err := json.Unmarshal(raw, &out); err != nil {
		return nil, err
	}
	return out, nil
}

// classify 把 Mika 的状态归成回执类别。AMBIGUOUS 禁止重试。
func classify(s map[string]any) string {
	st, _ := s["status"].(string)
	switch st {
	case "waiting_for_answer", "needs_phone":
		return "HANDOFF" // 原样带回问题，不代答、不批准
	case "blocked", "refused":
		return "BLOCKED"
	case "failed", "error":
		return "TRANSIENT"
	case "done", "completed", "answered":
		return "DONE"
	default:
		return "RUNNING"
	}
}
