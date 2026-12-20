package agent

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
)

// Identity 为 Agent 注册后获得的长期身份（保存在状态目录，文件权限 0600）。
type Identity struct {
	AgentID      string `json:"agentId"`
	AgentToken   string `json:"agentToken"`
	SiteCode     string `json:"siteCode"`
	CollectorURL string `json:"collectorUrl"`
}

// LoadIdentity 读取 Agent 身份文件；文件不存在时返回 found=false。
func LoadIdentity(path string) (Identity, bool, error) {
	raw, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return Identity{}, false, nil
	}
	if err != nil {
		return Identity{}, false, fmt.Errorf("读取 Agent 身份文件失败：%w", err)
	}
	var id Identity
	if err := json.Unmarshal(raw, &id); err != nil {
		return Identity{}, false, fmt.Errorf("解析 Agent 身份文件失败：%w", err)
	}
	if id.AgentID == "" || id.AgentToken == "" {
		return Identity{}, false, errors.New("Agent 身份文件缺少 agentId 或 agentToken")
	}
	return id, true, nil
}

// SaveIdentity 原子写入 Agent 身份文件（权限 0600）。
func SaveIdentity(path string, id Identity) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o750); err != nil {
		return fmt.Errorf("创建状态目录失败：%w", err)
	}
	data, err := json.MarshalIndent(id, "", "  ")
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".agent-identity-*.tmp")
	if err != nil {
		return fmt.Errorf("写入 Agent 身份文件失败：%w", err)
	}
	name := tmp.Name()
	cleanup := func() { _ = tmp.Close(); _ = os.Remove(name) }
	if err := tmp.Chmod(0o600); err != nil {
		// Windows 上 Chmod 仅影响只读属性，忽略。
		_ = err
	}
	if _, err := tmp.Write(append(data, '\n')); err != nil {
		cleanup()
		return fmt.Errorf("写入 Agent 身份文件失败：%w", err)
	}
	if err := tmp.Sync(); err != nil {
		cleanup()
		return fmt.Errorf("写入 Agent 身份文件失败：%w", err)
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(name)
		return fmt.Errorf("写入 Agent 身份文件失败：%w", err)
	}
	if err := os.Rename(name, path); err != nil {
		_ = os.Remove(name)
		return fmt.Errorf("替换 Agent 身份文件失败：%w", err)
	}
	return nil
}
