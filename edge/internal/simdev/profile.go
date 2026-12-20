// Package simdev 实现本机模拟网络设备（SNMP v1 / v2c 应答器），用于 M0 联调与冒烟测试：
// 直接读取中心 platform-core 的 Profile YAML，按其中声明的 OID 生成应答，避免模拟器与 Profile 各自维护一份 OID。
// 模拟器只用于测试环境，不随生产安装包分发。
package simdev

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"

	"gopkg.in/yaml.v3"
)

// ProfileMatch 对应 Profile 的 match 段（只取模拟所需字段）。
type ProfileMatch struct {
	OIDPrefixes     []string `yaml:"oidPrefixes"`
	DescrContains   []string `yaml:"descrContains"`
	ModelContains   []string `yaml:"modelContains"`
	VersionPrefixes []string `yaml:"versionPrefixes"`
}

// ProfileMetric 对应 Profile 的单个指标定义。
type ProfileMetric struct {
	Name string `yaml:"name"`
	OID  string `yaml:"oid"`
	Op   string `yaml:"op"`
	Type string `yaml:"type"`
	Unit string `yaml:"unit"`
}

// ProfileInterfaceTable 对应 Profile 的 interfaceTable 段。
type ProfileInterfaceTable struct {
	Name    string            `yaml:"name"`
	MaxRows int               `yaml:"maxRows"`
	Columns map[string]string `yaml:"columns"`
}

// Profile 为按 extends 链合并后的 Profile。
type Profile struct {
	Code           string                 `yaml:"code"`
	Name           string                 `yaml:"name"`
	Vendor         string                 `yaml:"vendor"`
	Extends        string                 `yaml:"extends"`
	Match          ProfileMatch           `yaml:"match"`
	InterfaceTable *ProfileInterfaceTable `yaml:"interfaceTable"`
	Metrics        []ProfileMetric        `yaml:"metrics"`
}

// LoadProfiles 读取目录下全部 *.yml / *.yaml 并按 extends 合并，返回 code → 合并后的 Profile。
func LoadProfiles(dir string) (map[string]*Profile, error) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return nil, fmt.Errorf("读取 Profile 目录失败：%w", err)
	}
	raw := map[string]*Profile{}
	for _, e := range entries {
		name := e.Name()
		if e.IsDir() || !(strings.HasSuffix(name, ".yml") || strings.HasSuffix(name, ".yaml")) {
			continue
		}
		data, err := os.ReadFile(filepath.Join(dir, name))
		if err != nil {
			return nil, fmt.Errorf("读取 Profile %s 失败：%w", name, err)
		}
		var p Profile
		if err := yaml.Unmarshal(data, &p); err != nil {
			return nil, fmt.Errorf("解析 Profile %s 失败：%w", name, err)
		}
		if strings.TrimSpace(p.Code) == "" {
			return nil, fmt.Errorf("Profile %s 缺少 code", name)
		}
		if _, dup := raw[p.Code]; dup {
			return nil, fmt.Errorf("Profile code 重复：%s", p.Code)
		}
		raw[p.Code] = &p
	}
	if len(raw) == 0 {
		return nil, errors.New("Profile 目录中没有任何 Profile")
	}
	merged := map[string]*Profile{}
	for code := range raw {
		p, err := mergeProfile(code, raw, map[string]bool{})
		if err != nil {
			return nil, err
		}
		merged[code] = p
	}
	return merged, nil
}

func mergeProfile(code string, raw map[string]*Profile, visiting map[string]bool) (*Profile, error) {
	p, ok := raw[code]
	if !ok {
		return nil, fmt.Errorf("Profile 不存在：%s", code)
	}
	if visiting[code] {
		return nil, fmt.Errorf("Profile 继承出现循环：%s", code)
	}
	parentCode := strings.TrimSpace(p.Extends)
	if parentCode == "" || parentCode == "null" {
		cp := *p
		cp.Metrics = append([]ProfileMetric(nil), p.Metrics...)
		cp.InterfaceTable = copyTable(p.InterfaceTable)
		return &cp, nil
	}
	visiting[code] = true
	parent, err := mergeProfile(parentCode, raw, visiting)
	delete(visiting, code)
	if err != nil {
		return nil, err
	}
	out := *p
	// match：子 Profile 未声明的字段沿用父级（模拟 sysObjectID / sysDescr 需要厂商前缀）。
	if len(out.Match.OIDPrefixes) == 0 {
		out.Match.OIDPrefixes = parent.Match.OIDPrefixes
	}
	if len(out.Match.DescrContains) == 0 {
		out.Match.DescrContains = parent.Match.DescrContains
	}
	if len(out.Match.ModelContains) == 0 {
		out.Match.ModelContains = parent.Match.ModelContains
	}
	if len(out.Match.VersionPrefixes) == 0 {
		out.Match.VersionPrefixes = parent.Match.VersionPrefixes
	}
	if strings.TrimSpace(out.Vendor) == "" {
		out.Vendor = parent.Vendor
	}
	// 指标：按名称覆盖，保持父级顺序后追加子级新增项。
	byName := map[string]int{}
	metrics := append([]ProfileMetric(nil), parent.Metrics...)
	for i, m := range metrics {
		byName[m.Name] = i
	}
	for _, m := range p.Metrics {
		if i, ok := byName[m.Name]; ok {
			metrics[i] = m
			continue
		}
		byName[m.Name] = len(metrics)
		metrics = append(metrics, m)
	}
	out.Metrics = metrics
	// 接口表：列按名称合并。
	table := copyTable(parent.InterfaceTable)
	if p.InterfaceTable != nil {
		if table == nil {
			table = &ProfileInterfaceTable{Columns: map[string]string{}}
		}
		if p.InterfaceTable.Name != "" {
			table.Name = p.InterfaceTable.Name
		}
		if p.InterfaceTable.MaxRows > 0 {
			table.MaxRows = p.InterfaceTable.MaxRows
		}
		for k, v := range p.InterfaceTable.Columns {
			table.Columns[k] = v
		}
	}
	out.InterfaceTable = table
	return &out, nil
}

func copyTable(t *ProfileInterfaceTable) *ProfileInterfaceTable {
	if t == nil {
		return nil
	}
	cp := *t
	cp.Columns = make(map[string]string, len(t.Columns))
	for k, v := range t.Columns {
		cp.Columns[k] = v
	}
	return &cp
}

// ProfileCodes 返回排序后的 Profile 编码列表（便于输出帮助信息）。
func ProfileCodes(profiles map[string]*Profile) []string {
	codes := make([]string, 0, len(profiles))
	for c := range profiles {
		codes = append(codes, c)
	}
	sort.Strings(codes)
	return codes
}
