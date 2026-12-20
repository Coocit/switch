// Package upgrade 实现人工离线升级：SHA-256 + Ed25519 签名校验、备份当前版本、原子替换、
// 重启服务、健康检查与失败自动回滚（见 13 号部署手册 §8、09 安全设计 T-11、11 号验收 TC-EDGE-006～008）。
//
// 安全约束：
//   - 不提供在线 / 中心推送升级，无任何自更新逻辑；升级只能由运维在目标主机上人工执行；
//   - 交易时段（TRADING，强保护档位）拒绝升级；
//   - 验签或哈希失败时拒绝安装，旧版本继续运行；
//   - 内置发布公钥为空时一律拒绝（fail closed）；篡改包无法通过校验。
package upgrade

import (
	"bufio"
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/coocit/switch/edge/internal/installer"
	"github.com/coocit/switch/edge/internal/policy"
)

// ReleasePublicKeyB64 为内置发布公钥（Ed25519 公钥的 Base64，32 字节）。
// 发布构建通过 -ldflags "-X github.com/coocit/switch/edge/internal/upgrade.ReleasePublicKeyB64=..." 注入；
// 为空时拒绝任何升级（fail closed）。
var ReleasePublicKeyB64 = ""

// 校验与健康检查错误。
var (
	ErrNoPublicKey     = errors.New("未内置发布公钥，拒绝升级")
	ErrHashMismatch    = errors.New("升级包 SHA-256 与 SHA256SUMS 不一致")
	ErrSignatureInvalid = errors.New("升级包签名校验失败")
	ErrTradingProtected = errors.New("当前处于交易时段（TRADING 强保护档位），禁止升级")
	ErrHealthCheck     = errors.New("升级后健康检查失败，已自动回滚到上一版本")
)

// DefaultHealthTimeout 为升级后健康检查的最长等待时间。
const DefaultHealthTimeout = 20 * time.Second

// ParsePublicKey 解析 Base64 编码的 Ed25519 公钥（32 字节）。
func ParsePublicKey(b64 string) (ed25519.PublicKey, error) {
	b64 = strings.TrimSpace(b64)
	if b64 == "" {
		return nil, ErrNoPublicKey
	}
	raw, err := base64.StdEncoding.DecodeString(b64)
	if err != nil {
		return nil, fmt.Errorf("发布公钥不是合法 Base64：%w", err)
	}
	if len(raw) != ed25519.PublicKeySize {
		return nil, fmt.Errorf("发布公钥长度无效：期望 %d 字节，实际 %d 字节", ed25519.PublicKeySize, len(raw))
	}
	return ed25519.PublicKey(raw), nil
}

// Package 为通过校验的升级包信息。
type Package struct {
	Path   string
	SHA256 string
	Size   int64
}

func sha256File(path string) (string, int64, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", 0, err
	}
	defer f.Close()
	h := sha256.New()
	n, err := io.Copy(h, f)
	if err != nil {
		return "", 0, err
	}
	return hex.EncodeToString(h.Sum(nil)), n, nil
}

// ParseSums 解析 SHA256SUMS（每行 "<hex>  <文件名>" 或 "<hex> *<文件名>"），返回 文件名 → 小写十六进制哈希。
func ParseSums(path string) (map[string]string, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, fmt.Errorf("读取 SHA256SUMS 失败：%w", err)
	}
	defer f.Close()
	out := make(map[string]string)
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		parts := strings.Fields(line)
		if len(parts) < 2 {
			continue
		}
		sum := strings.ToLower(parts[0])
		if len(sum) != 64 {
			continue
		}
		name := strings.TrimPrefix(strings.TrimPrefix(parts[1], "*"), "./")
		name = filepath.Base(name)
		out[name] = sum
	}
	if err := sc.Err(); err != nil {
		return nil, fmt.Errorf("读取 SHA256SUMS 失败：%w", err)
	}
	return out, nil
}

// VerifyFile 校验升级包：
//  1. 读取二进制并计算 SHA-256，必须与 sumsPath 中同名条目一致；
//  2. sigPath 内容为 Base64 编码的 Ed25519 签名，签名对象为二进制原始字节，必须能用 pub 验证通过。
//
// sumsPath 为空时取二进制同目录的 SHA256SUMS；sigPath 为空时取 "<二进制路径>.sig"。
func VerifyFile(binPath, sumsPath, sigPath string, pub ed25519.PublicKey) (Package, error) {
	if pub == nil {
		return Package{}, ErrNoPublicKey
	}
	binPath = strings.TrimSpace(binPath)
	if binPath == "" {
		return Package{}, errors.New("升级包路径不能为空")
	}
	if sumsPath == "" {
		sumsPath = filepath.Join(filepath.Dir(binPath), "SHA256SUMS")
	}
	if sigPath == "" {
		sigPath = binPath + ".sig"
	}
	sums, err := ParseSums(sumsPath)
	if err != nil {
		return Package{}, err
	}
	want, ok := sums[filepath.Base(binPath)]
	if !ok {
		return Package{}, fmt.Errorf("%w：SHA256SUMS 中没有 %s 的条目", ErrHashMismatch, filepath.Base(binPath))
	}
	got, size, err := sha256File(binPath)
	if err != nil {
		return Package{}, fmt.Errorf("读取升级包失败：%w", err)
	}
	if !strings.EqualFold(got, want) {
		return Package{}, fmt.Errorf("%w：期望 %s，实际 %s", ErrHashMismatch, want, got)
	}
	rawSig, err := os.ReadFile(sigPath)
	if err != nil {
		return Package{}, fmt.Errorf("读取签名文件失败：%w", err)
	}
	sigText := strings.Join(strings.Fields(string(rawSig)), "")
	sig, err := base64.StdEncoding.DecodeString(sigText)
	if err != nil || len(sig) != ed25519.SignatureSize {
		return Package{}, fmt.Errorf("%w：签名文件格式无效", ErrSignatureInvalid)
	}
	// 对已读取的内容重新计算摘要会带来二次读取；二进制体积约 20 MB，直接读取校验即可。
	bin, err := os.ReadFile(binPath)
	if err != nil {
		return Package{}, fmt.Errorf("读取升级包失败：%w", err)
	}
	if !ed25519.Verify(pub, bin, sig) {
		return Package{}, ErrSignatureInvalid
	}
	return Package{Path: binPath, SHA256: got, Size: size}, nil
}

// CommandRunner 抽象 systemctl 等系统命令（便于测试）。
type CommandRunner interface {
	Run(ctx context.Context, name string, args ...string) (string, error)
	LookPath(name string) bool
}

// Options 为升级参数。
type Options struct {
	// PackagePath 为新版本二进制路径。
	PackagePath string
	// CurrentPath 为当前二进制路径（通常 /opt/netops/bin/netops-edge）。
	CurrentPath string
	// PrevDir 为上一版本备份目录（通常 /opt/netops/prev）。
	PrevDir string
	// RecordPath 为升级成功记录文件（默认 PrevDir/upgrade-record.json）。
	RecordPath string
	// Service 为 systemd 服务名（netops-collector / netops-agent）。
	Service string
	// UserMode 为 true 时通过 systemctl --user 操作。
	UserMode bool
	// SumsPath / SigPath 为可选的校验文件路径（默认取升级包同目录）。
	SumsPath string
	SigPath  string
	// PublicKey 为发布公钥；为空时尝试解析 PublicKeyB64，再为空则使用内置 ReleasePublicKeyB64。
	PublicKey    ed25519.PublicKey
	PublicKeyB64 string
	// HealthURL 为本机健康端点（可选，如 https://127.0.0.1:8443/internal/v1/ping）；为空时仅检查服务进程存活。
	HealthURL string
	// HealthToken 为探测 HealthURL 时附带的 X-Site-Token（可选）。
	HealthToken   string
	HealthTimeout time.Duration // 默认 20 秒
	HealthInterval time.Duration // 默认 500 毫秒
	StablePeriod  time.Duration // 连续健康时长，默认 2 秒（用于识别“启动即退出”）
	Runner        CommandRunner
	// Slot 返回当前生效档位；为 nil 时视为交易时段（拒绝升级，fail closed）。
	Slot  func(now time.Time) policy.Effective
	Now   func() time.Time
	Sleep func(ctx context.Context, d time.Duration)
	Logf  func(format string, args ...any)
	// HealthCheck / ProcessAlive 可注入（测试用）。
	HealthCheck  func(ctx context.Context) error
	ProcessAlive func(ctx context.Context) error
	// HTTPClient 用于健康探测（测试可注入）。
	HTTPClient *http.Client
}

// Result 为升级结果。
type Result struct {
	Verified      bool   `json:"verified"`
	SHA256        string `json:"sha256,omitempty"`
	BackedUp      bool   `json:"backedUp"`
	BackupPath    string `json:"backupPath,omitempty"`
	Replaced      bool   `json:"replaced"`
	Restarted     bool   `json:"restarted"`
	HealthOK      bool   `json:"healthOk"`
	RolledBack    bool   `json:"rolledBack"`
	CurrentPath   string `json:"currentPath"`
	Service       string `json:"service"`
	Package       string `json:"package,omitempty"`
	Message       string `json:"message,omitempty"`
}

// Applier 执行一次离线升级。
type Applier struct {
	opt Options
}

// NewApplier 创建升级执行器并补齐默认值。
func NewApplier(opt Options) *Applier {
	if opt.Now == nil {
		opt.Now = time.Now
	}
	if opt.Sleep == nil {
		opt.Sleep = defaultSleep
	}
	if opt.HealthTimeout <= 0 {
		opt.HealthTimeout = DefaultHealthTimeout
	}
	if opt.HealthInterval <= 0 {
		opt.HealthInterval = 500 * time.Millisecond
	}
	if opt.StablePeriod <= 0 {
		opt.StablePeriod = 2 * time.Second
	}
	if opt.PrevDir == "" && opt.CurrentPath != "" {
		opt.PrevDir = filepath.Join(filepath.Dir(filepath.Dir(opt.CurrentPath)), "prev")
	}
	if opt.RecordPath == "" && opt.PrevDir != "" {
		opt.RecordPath = filepath.Join(opt.PrevDir, "upgrade-record.json")
	}
	return &Applier{opt: opt}
}

func (a *Applier) logf(format string, args ...any) {
	if a.opt.Logf != nil {
		a.opt.Logf(format, args...)
	}
}

func (a *Applier) runner() CommandRunner {
	if a.opt.Runner != nil {
		return a.opt.Runner
	}
	return installer.OSCommandRunner{}
}

func (a *Applier) resolvePublicKey() (ed25519.PublicKey, error) {
	if len(a.opt.PublicKey) == ed25519.PublicKeySize {
		return a.opt.PublicKey, nil
	}
	if strings.TrimSpace(a.opt.PublicKeyB64) != "" {
		return ParsePublicKey(a.opt.PublicKeyB64)
	}
	return ParsePublicKey(ReleasePublicKeyB64)
}

// Apply 执行升级流程。任何一步失败都不会留下半升级状态：
// 校验失败时尚未触碰当前版本；健康检查失败时自动回滚到备份。
func (a *Applier) Apply(ctx context.Context) (*Result, error) {
	res := &Result{CurrentPath: a.opt.CurrentPath, Service: a.opt.Service, Package: a.opt.PackagePath}
	if strings.TrimSpace(a.opt.PackagePath) == "" {
		return res, errors.New("缺少升级包路径")
	}
	if strings.TrimSpace(a.opt.CurrentPath) == "" {
		return res, errors.New("缺少当前二进制路径")
	}
	if strings.TrimSpace(a.opt.Service) == "" {
		return res, errors.New("缺少服务名")
	}
	// 1. 交易时段保护：fail closed（未提供档位提供器也拒绝）。
	if a.opt.Slot == nil {
		return res, ErrTradingProtected
	}
	now := a.opt.Now()
	eff := a.opt.Slot(now)
	if eff.Slot == policy.SlotTrading {
		return res, fmt.Errorf("%w；当前档位=%s，下次切换时间=%d", ErrTradingProtected, eff.Slot, eff.NextSwitchAt)
	}

	// 2. 验签与 SHA-256（失败时不触碰当前版本）。
	pub, err := a.resolvePublicKey()
	if err != nil {
		return res, err
	}
	pkg, err := VerifyFile(a.opt.PackagePath, a.opt.SumsPath, a.opt.SigPath, pub)
	if err != nil {
		return res, err
	}
	res.Verified = true
	res.SHA256 = pkg.SHA256
	rawNew, err := os.ReadFile(a.opt.PackagePath)
	if err != nil {
		return res, fmt.Errorf("读取升级包失败：%w", err)
	}
	// 防止校验后、替换前文件被替换：再次核对内存内容的摘要。
	sum := sha256.Sum256(rawNew)
	if hex.EncodeToString(sum[:]) != pkg.SHA256 {
		return res, ErrHashMismatch
	}

	// 3. 备份当前版本到 /opt/netops/prev/。
	var prevBytes []byte
	if cur, rerr := os.ReadFile(a.opt.CurrentPath); rerr == nil {
		if err := os.MkdirAll(a.opt.PrevDir, 0o755); err != nil {
			return res, fmt.Errorf("创建备份目录失败：%w", err)
		}
		backup := filepath.Join(a.opt.PrevDir, filepath.Base(a.opt.CurrentPath)+".prev")
		if err := writeAtomic(backup, cur, 0o755); err != nil {
			return res, fmt.Errorf("备份当前版本失败：%w", err)
		}
		prevBytes = cur
		res.BackedUp = true
		res.BackupPath = backup
	} else if !errors.Is(rerr, os.ErrNotExist) {
		return res, fmt.Errorf("读取当前版本失败：%w", rerr)
	}

	// 4. 原子替换。
	if err := writeAtomic(a.opt.CurrentPath, rawNew, 0o755); err != nil {
		return res, fmt.Errorf("替换二进制失败：%w", err)
	}
	res.Replaced = true
	a.logf("已验证升级包并替换二进制：sha256=%s", pkg.SHA256)

	// 5. 重启服务。
	if err := a.systemctl(ctx, "restart", a.opt.Service); err != nil {
		a.logf("重启服务失败：%v", err)
		return a.rollback(ctx, res, prevBytes, fmt.Errorf("重启服务失败：%w", err))
	}
	res.Restarted = true

	// 6. 健康检查（进程存活 + 本机健康端点，需连续稳定 StablePeriod）。
	if err := a.waitHealthy(ctx); err != nil {
		a.logf("健康检查失败：%v", err)
		return a.rollback(ctx, res, prevBytes, ErrHealthCheck)
	}
	res.HealthOK = true
	res.Message = "升级成功"

	// 7. 记录版本。
	if a.opt.RecordPath != "" {
		rec := map[string]any{
			"service":      a.opt.Service,
			"package":      a.opt.PackagePath,
			"sha256":       pkg.SHA256,
			"size":         pkg.Size,
			"appliedAt":    a.opt.Now().UnixMilli(),
			"backupPath":   res.BackupPath,
			"previousHash": hashOrEmpty(prevBytes),
		}
		if raw, merr := json.MarshalIndent(rec, "", "  "); merr == nil {
			if werr := writeAtomic(a.opt.RecordPath, append(raw, '\n'), 0o644); werr != nil {
				a.logf("写入升级记录失败：%v", werr)
			}
		}
	}
	return res, nil
}

// rollback 把备份恢复到当前路径并重启服务；无备份时仅报告失败。
func (a *Applier) rollback(ctx context.Context, res *Result, prevBytes []byte, cause error) (*Result, error) {
	if len(prevBytes) == 0 {
		return res, cause
	}
	if err := writeAtomic(a.opt.CurrentPath, prevBytes, 0o755); err != nil {
		return res, fmt.Errorf("%w；回滚写入失败：%v", cause, err)
	}
	res.RolledBack = true
	if rerr := a.systemctl(ctx, "restart", a.opt.Service); rerr != nil {
		return res, fmt.Errorf("%w；回滚后重启服务失败：%v", cause, rerr)
	}
	res.Replaced = false
	res.Message = "已回滚到上一版本"
	return res, cause
}

func (a *Applier) systemctl(ctx context.Context, args ...string) error {
	if a.opt.UserMode {
		args = append([]string{"--user"}, args...)
	}
	out, err := a.runner().Run(ctx, "systemctl", args...)
	if err != nil {
		return fmt.Errorf("systemctl %s：%v（%s）", strings.Join(args, " "), err, out)
	}
	return nil
}

func (a *Applier) waitHealthy(ctx context.Context) error {
	deadline := a.opt.Now().Add(a.opt.HealthTimeout)
	var healthySince time.Time
	for {
		err := a.checkOnce(ctx)
		now := a.opt.Now()
		if err == nil {
			if healthySince.IsZero() {
				healthySince = now
			}
			if now.Sub(healthySince) >= a.opt.StablePeriod {
				return nil
			}
		} else {
			healthySince = time.Time{}
		}
		if !now.Before(deadline) {
			if err != nil {
				return err
			}
			return errors.New("健康状态未能在规定时间内稳定")
		}
		if ctx.Err() != nil {
			return ctx.Err()
		}
		a.opt.Sleep(ctx, a.opt.HealthInterval)
	}
}

func (a *Applier) checkOnce(ctx context.Context) error {
	if a.opt.HealthCheck != nil {
		return a.opt.HealthCheck(ctx)
	}
	// 进程存活：systemd 报告 active（不是 activating / auto-restart / failed）。
	if err := a.processAlive(ctx); err != nil {
		return err
	}
	// 本机健康端点（可选）。
	if strings.TrimSpace(a.opt.HealthURL) == "" {
		return nil
	}
	hc := a.opt.HTTPClient
	if hc == nil {
		hc = &http.Client{Timeout: 2 * time.Second}
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, a.opt.HealthURL, nil)
	if err != nil {
		return err
	}
	if a.opt.HealthToken != "" {
		req.Header.Set("X-Site-Token", a.opt.HealthToken)
	}
	resp, err := hc.Do(req)
	if err != nil {
		return err
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1<<20))
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("健康端点返回 HTTP %d", resp.StatusCode)
	}
	return nil
}

func (a *Applier) processAlive(ctx context.Context) error {
	if a.opt.ProcessAlive != nil {
		return a.opt.ProcessAlive(ctx)
	}
	args := []string{"is-active", a.opt.Service}
	if a.opt.UserMode {
		args = append([]string{"--user"}, args...)
	}
	out, err := a.runner().Run(ctx, "systemctl", args...)
	if err != nil {
		return fmt.Errorf("服务未处于运行状态：%v（%s）", err, out)
	}
	if strings.TrimSpace(out) != "active" {
		return fmt.Errorf("服务未处于运行状态：%s", strings.TrimSpace(out))
	}
	return nil
}

func writeAtomic(path string, data []byte, mode os.FileMode) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".netops-edge-*.tmp")
	if err != nil {
		return err
	}
	name := tmp.Name()
	cleanup := func() { _ = tmp.Close(); _ = os.Remove(name) }
	if _, err := tmp.Write(data); err != nil {
		cleanup()
		return err
	}
	if err := tmp.Sync(); err != nil {
		cleanup()
		return err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(name)
		return err
	}
	_ = os.Chmod(name, mode)
	if err := os.Rename(name, path); err != nil {
		_ = os.Remove(name)
		return err
	}
	return nil
}

func hashOrEmpty(b []byte) string {
	if len(b) == 0 {
		return ""
	}
	s := sha256.Sum256(b)
	return hex.EncodeToString(s[:])
}

func defaultSleep(ctx context.Context, d time.Duration) {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
	case <-t.C:
	}
}

// ReadRecord 读取升级成功记录文件（不存在时返回 nil）。
func ReadRecord(path string) (map[string]any, error) {
	raw, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	var rec map[string]any
	if err := json.Unmarshal(raw, &rec); err != nil {
		return nil, err
	}
	return rec, nil
}
