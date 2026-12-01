package main

// ToolIntent 校验器 —— 只校验，不执行。
//
// 原则：模型（元宝）只输出结构化意图，真实副作用永远发生在 Mika 宿主侧。
// 本文件不做任何点击、不拼 shell、不调用内部工具、不改写任何系统提示词。
// 校验通过后交给 Mika 的 RemoteTaskApi / MCP tools/call；失败写 audit 并标 E12。

import (
	"encoding/json"
	"fmt"
	"regexp"
	"strings"
)

// 与 relay/protocol/mika-tools.json 的 exposed_to_external_brain 保持一致。
// 上线后改为从 MCP tools/list 动态加载，不手抄。
var exposedTools = map[string]bool{
	"mika_run_task":     true,
	"mika_task_status":  true,
	"mika_wait_task":    true,
	"mika_answer":       true,
	"mika_steer_task":   true,
	"mika_cancel_task":  true,
	"mika_list_tasks":   true,
}

// 内部逐步工具一律拒绝跨界：具体怎么点由 Mika 自己决定。
var forbiddenIntentFields = []string{
	"system_prompt", "system_instruction", "developer_message", "tools", "tool_choice",
	"prompt_override", "tap", "swipe", "click", "coordinates", "shell", "adb", "script",
}

var allowedArgKeys = map[string]bool{
	"goal": true, "request_id": true, "conversation": true,
	"task_id": true, "text": true, "timeout_s": true,
}

var uuidLower = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)

type ToolIntent struct {
	ID          string         `json:"id"`
	Seq         int64          `json:"seq"`
	TS          int64          `json:"ts"`
	Name        string         `json:"name"`
	Arguments   map[string]any `json:"arguments"`
	Constraints map[string]any `json:"constraints,omitempty"`
	ReplyTo     string         `json:"reply_to,omitempty"`
	TTL         int            `json:"ttl_sec,omitempty"`
	Sig         string         `json:"sig"`
}

// RemoteTaskRequest 是交给 Mika RemoteTaskApi 的形状（真实签名待读源码后对齐）。
type RemoteTaskRequest struct {
	Goal         string `json:"goal"`
	RequestID    string `json:"request_id"`
	Conversation string `json:"conversation,omitempty"`
}

// validateIntent 做四件事：工具白名单、参数白名单、指令字段拒收、值域校验。
var allowedTopKeys = map[string]bool{
	"id": true, "seq": true, "ts": true, "name": true, "arguments": true,
	"constraints": true, "reply_to": true, "ttl_sec": true, "sig": true,
}

func validateIntent(raw []byte) (ToolIntent, error) {
	var it ToolIntent
	if err := json.Unmarshal(raw, &it); err != nil {
		return it, fmt.Errorf("E12 malformed intent: %w", err)
	}

	// 先按原始 map 检查顶层：struct Unmarshal 会静默丢弃未知字段，
	// 若只查 struct，注入的 system_prompt / tools 就会从这道缝里溜过去。
	var top map[string]any
	if err := json.Unmarshal(raw, &top); err != nil {
		return it, fmt.Errorf("E12 malformed intent: %w", err)
	}
	for k := range top {
		if !allowedTopKeys[k] {
			return it, fmt.Errorf("E12 unknown top-level field %q (schema additionalProperties=false)", k)
		}
	}

	if it.ID == "" || it.Seq <= 0 || it.Sig == "" {
		return it, fmt.Errorf("E12 missing id/seq/sig")
	}
	if !exposedTools[it.Name] {
		return it, fmt.Errorf("E12 tool not exposed to external brain: %q (internal step tools must stay on device)", it.Name)
	}

	// 拒收任何试图携带提示词或内部动作的字段（顶层 + arguments + constraints）
	for _, scan := range []map[string]any{top, it.Arguments, it.Constraints} {
		for k := range scan {
			for _, bad := range forbiddenIntentFields {
				if strings.EqualFold(k, bad) {
					return it, fmt.Errorf("E12 forbidden field %q: prompts and step-level actions never cross the bus", k)
				}
			}
		}
	}
	for k := range it.Arguments {
		if !allowedArgKeys[k] {
			return it, fmt.Errorf("E12 unknown argument %q", k)
		}
	}

	switch it.Name {
	case "mika_run_task":
		g, ok := it.Arguments["goal"].(string)
		if !ok || strings.TrimSpace(g) == "" {
			return it, fmt.Errorf("E12 mika_run_task requires non-empty goal")
		}
		if len(g) > 2000 {
			return it, fmt.Errorf("E12 goal too long")
		}
		if rid, ok := it.Arguments["request_id"]; ok {
			s, _ := rid.(string)
			if !uuidLower.MatchString(s) {
				return it, fmt.Errorf("E12 request_id must be a lowercase UUID")
			}
		}
	case "mika_answer", "mika_task_status", "mika_wait_task", "mika_steer_task", "mika_cancel_task":
		if _, ok := it.Arguments["task_id"].(string); !ok {
			return it, fmt.Errorf("E12 %s requires task_id", it.Name)
		}
	}

	if c, ok := it.Constraints["max_steps"]; ok {
		if n, ok := c.(float64); ok && n > 15 {
			return it, fmt.Errorf("E12 max_steps exceeds cap")
		}
	}
	return it, nil
}

// toRemoteTask 只做形状转换。真正执行在 Mika 侧；此处绝不调用设备工具。
func toRemoteTask(it ToolIntent) RemoteTaskRequest {
	r := RemoteTaskRequest{}
	r.Goal, _ = it.Arguments["goal"].(string)
	r.RequestID, _ = it.Arguments["request_id"].(string)
	r.Conversation, _ = it.Arguments["conversation"].(string)
	return r
}
