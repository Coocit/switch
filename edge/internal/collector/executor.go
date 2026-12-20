package collector

import (
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"strings"
	"syscall"
	"time"

	"github.com/gosnmp/gosnmp"

	"github.com/coocit/switch/edge/internal/protocol"
)

const (
	defaultTimeout     = 3 * time.Second
	retryBackoffUnit   = 200 * time.Millisecond
	maxErrorMessageLen = 256
)

// jobError 携带已归类的 result/v0 错误码（PARSE 等）。
type jobError struct {
	code string
	msg  string
}

func (e *jobError) Error() string { return e.msg }

// Executor 执行单个 job/v0 作业并产出 result/v0。
// 失败时按 retries 重试（总尝试次数 = 1 + retries），重试耗尽后返回失败结果（values 为空）。
type Executor struct {
	Factory SNMPFactory
	Creds   CredentialProvider
	Now     func() time.Time
	// Sleep 为可注入的退避等待（测试用）；返回非 nil 表示等待被取消。
	Sleep func(ctx context.Context, d time.Duration) error
}

// Execute 执行作业。ctx 取消时立即返回失败结果（TIMEOUT）。
func (e *Executor) Execute(ctx context.Context, job protocol.Job) protocol.Result {
	timeout := time.Duration(job.TimeoutMs) * time.Millisecond
	if timeout <= 0 {
		timeout = defaultTimeout
	}
	retries := job.Retries
	if retries < 0 {
		retries = 0
	}
	var lastErr error
	for attempt := 0; attempt <= retries; attempt++ {
		if attempt > 0 {
			delay := time.Duration(attempt) * retryBackoffUnit
			if err := e.sleep(ctx, delay); err != nil {
				lastErr = err
				break
			}
		}
		if err := ctx.Err(); err != nil {
			lastErr = err
			break
		}
		res, err := e.attempt(ctx, job, timeout)
		if err == nil {
			res.CollectedAt = e.now().UnixMilli()
			return res
		}
		lastErr = err
	}
	if lastErr == nil {
		lastErr = errors.New("采集失败")
	}
	code := ClassifyError(lastErr, false)
	return protocol.NewFailureResult(job, e.now().UnixMilli(), code, truncateMessage(lastErr.Error(), maxErrorMessageLen))
}

func (e *Executor) now() time.Time {
	if e.Now != nil {
		return e.Now()
	}
	return time.Now()
}

func (e *Executor) sleep(ctx context.Context, d time.Duration) error {
	if e.Sleep != nil {
		return e.Sleep(ctx, d)
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

func (e *Executor) attempt(ctx context.Context, job protocol.Job, timeout time.Duration) (protocol.Result, error) {
	res := protocol.NewSuccessResult(job, 0)
	if len(job.Ops) == 0 {
		return res, &jobError{code: protocol.ErrParse, msg: "作业不包含采集操作"}
	}
	if strings.TrimSpace(job.Target) == "" {
		return res, &jobError{code: protocol.ErrParse, msg: "作业缺少目标地址"}
	}
	if e.Factory == nil {
		return res, &jobError{code: protocol.ErrParse, msg: "采集器未配置 SNMP 执行器"}
	}
	var (
		cred Credential
		err  error
	)
	if e.Creds != nil {
		cred, err = e.Creds.Resolve(job.CredentialRef)
		if err != nil {
			return res, &jobError{code: protocol.ErrAuth, msg: "SNMP 凭据解析失败：" + err.Error()}
		}
	}
	client, err := e.Factory.Open(job.Target, cred, timeout)
	if err != nil {
		return res, &openError{err: err}
	}
	defer func() { _ = client.Close() }()

	for _, op := range job.Ops {
		if err := ctx.Err(); err != nil {
			return res, err
		}
		switch strings.ToLower(strings.TrimSpace(op.Op)) {
		case "get":
			if len(op.OIDs) == 0 {
				return res, &jobError{code: protocol.ErrParse, msg: "get 操作缺少 oids"}
			}
			vals, gerr := client.Get(op.OIDs)
			if gerr != nil {
				return res, gerr
			}
			res.Values = append(res.Values, toProtocolValues(vals)...)
		case "walk":
			if strings.TrimSpace(op.OID) == "" {
				return res, &jobError{code: protocol.ErrParse, msg: "walk 操作缺少 oid"}
			}
			if op.MaxRows <= 0 {
				return res, &jobError{code: protocol.ErrParse, msg: "walk 操作 maxRows 必须大于 0"}
			}
			vals, truncated, werr := client.Walk(op.OID, op.MaxRows)
			if werr != nil {
				return res, werr
			}
			res.Values = append(res.Values, toProtocolValues(vals)...)
			if truncated {
				// 截断后停止后续操作，避免继续给设备增加负担。
				res.Truncated = true
				return res, nil
			}
		case "table":
			if len(op.OIDs) == 0 {
				return res, &jobError{code: protocol.ErrParse, msg: "table 操作缺少列 oids"}
			}
			if op.MaxRows <= 0 {
				return res, &jobError{code: protocol.ErrParse, msg: "table 操作 maxRows 必须大于 0"}
			}
			// 按列 OID 列表逐列遍历，values 带索引后缀与 index 字段，由中心按索引归并成行。
			for _, col := range op.OIDs {
				vals, truncated, werr := client.Walk(col, op.MaxRows)
				if werr != nil {
					return res, werr
				}
				res.Values = append(res.Values, toProtocolValues(vals)...)
				if truncated {
					res.Truncated = true
				}
			}
			if res.Truncated {
				return res, nil
			}
		default:
			return res, &jobError{code: protocol.ErrParse, msg: fmt.Sprintf("未知的采集操作类型：%q", op.Op)}
		}
	}
	return res, nil
}

// openError 标记会话打开阶段的错误：默认归类为 UNREACHABLE（除非命中超时/认证特征）。
type openError struct{ err error }

func (e *openError) Error() string { return e.err.Error() }
func (e *openError) Unwrap() error { return e.err }

// ClassifyError 把执行错误归类为 result/v0 的错误码：
// TIMEOUT | AUTH | UNREACHABLE | PARSE（见 06 接口设计 §4.3）。
func ClassifyError(err error, open bool) string {
	if err == nil {
		return ""
	}
	var je *jobError
	if errors.As(err, &je) {
		return je.code
	}
	var oe *openError
	isOpen := open || errors.As(err, &oe)
	if isOpen {
		// 打开阶段的超时仍归为 TIMEOUT；其余打开失败归为 UNREACHABLE。
		if isTimeout(err) {
			return protocol.ErrTimeout
		}
		if isAuthError(err) {
			return protocol.ErrAuth
		}
		return protocol.ErrUnreachable
	}
	if isTimeout(err) {
		return protocol.ErrTimeout
	}
	if isAuthError(err) {
		return protocol.ErrAuth
	}
	if isUnreachable(err) {
		return protocol.ErrUnreachable
	}
	return protocol.ErrParse
}

func isTimeout(err error) bool {
	// 作业取消（如采集器停止）按 TIMEOUT 归类：本次采集未完成且不应视为设备故障。
	if errors.Is(err, context.DeadlineExceeded) || errors.Is(err, context.Canceled) || errors.Is(err, os.ErrDeadlineExceeded) {
		return true
	}
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		return true
	}
	msg := strings.ToLower(err.Error())
	return strings.Contains(msg, "timeout") || strings.Contains(msg, "timed out")
}

func isAuthError(err error) bool {
	if errors.Is(err, gosnmp.ErrUnknownUsername) || errors.Is(err, gosnmp.ErrWrongDigest) ||
		errors.Is(err, gosnmp.ErrUnknownSecurityLevel) || errors.Is(err, gosnmp.ErrNotInTimeWindow) ||
		errors.Is(err, gosnmp.ErrDecryption) || errors.Is(err, gosnmp.ErrUnknownSecurityModels) {
		return true
	}
	msg := strings.ToLower(err.Error())
	for _, kw := range []string{"authentication", "wrong digest", "unknown user", "decryption", "privacy", "usm", "not in time window", "authorization"} {
		if strings.Contains(msg, kw) {
			return true
		}
	}
	return false
}

func isUnreachable(err error) bool {
	if errors.Is(err, syscall.ECONNREFUSED) || errors.Is(err, syscall.EHOSTUNREACH) || errors.Is(err, syscall.ENETUNREACH) ||
		errors.Is(err, syscall.ECONNRESET) {
		return true
	}
	var dnsErr *net.DNSError
	if errors.As(err, &dnsErr) {
		return true
	}
	msg := strings.ToLower(err.Error())
	for _, kw := range []string{"connection refused", "no route to host", "network is unreachable", "host is unreachable", "connect:"} {
		if strings.Contains(msg, kw) {
			return true
		}
	}
	return false
}

func truncateMessage(s string, max int) string {
	s = strings.TrimSpace(s)
	if len([]rune(s)) <= max {
		return s
	}
	r := []rune(s)
	return string(r[:max])
}
