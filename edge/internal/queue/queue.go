// Package queue 实现采集结果的本地磁盘队列（见 05 LLD §1.2、§9.2）。
//
// 存储结构：数据目录下按序排列的分片文件 shard-<8 位序号>.ndjson，每行一条记录
// {"id","at","result"}；内存中维护按入队顺序排列的索引（ID → 记录位置），
// 进程重启后通过扫描分片文件重建索引，未确认（Ack）的记录继续保留。
//
// 淘汰策略：超过 MaxBytes 或超过 MaxAge 的记录从最旧开始丢弃（先入先出），
// 并立即压实受影响的分片文件，保证断电重启后不会读回已淘汰的数据。
// 同一 ID 重复入队被忽略（幂等）。
package queue

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	defaultShardMaxBytes  = 1 << 20 // 默认每分片 1 MiB 滚动新分片
	defaultMaxRecordBytes = 8 << 20
	shardPrefix           = "shard-"
	shardSuffix           = ".ndjson"
)

var (
	// ErrClosed 表示队列已关闭。
	ErrClosed = errors.New("本地队列已关闭")
	// ErrInvalidID 表示记录 ID 为空。
	ErrInvalidID = errors.New("队列记录 ID 不能为空")
	// ErrInvalidPayload 表示结果不是 JSON 对象。
	ErrInvalidPayload = errors.New("队列记录内容必须为 JSON 对象")
	// ErrRecordTooLarge 表示单条结果超过上限。
	ErrRecordTooLarge = errors.New("队列记录超过单条大小上限")
)

// Options 为队列参数。
type Options struct {
	// Dir 为队列数据目录（必填）。
	Dir string
	// MaxBytes 为队列容量上限（字节）；0 表示不限制。
	MaxBytes int64
	// MaxAge 为记录最长保留时间；0 表示不限制。
	MaxAge time.Duration
	// ShardMaxBytes 为单个分片文件滚动阈值；0 使用默认 1 MiB。
	ShardMaxBytes int64
	// MaxRecordBytes 为单条结果大小上限；0 使用默认 8 MiB。
	MaxRecordBytes int
	// Now 为时钟注入（测试用），默认 time.Now。
	Now func() time.Time
}

// Stats 为队列统计信息。
type Stats struct {
	Count   int   `json:"count"`
	Bytes   int64 `json:"bytes"`
	Evicted int64 `json:"evicted"`
	Corrupt int   `json:"corrupt"`
}

// Item 为待上报的一条结果。
type Item struct {
	ID     string
	At     int64
	Result json.RawMessage
}

type frame struct {
	ID     string          `json:"id"`
	At     int64           `json:"at"`
	Result json.RawMessage `json:"result"`
}

type entry struct {
	id     string
	at     int64
	line   []byte // 不含换行符的整行 JSON，用于压实重写
	result []byte // result 字段原始 JSON，用于上报
	shard  *shard
}

type shard struct {
	seq     int
	name    string
	file    *os.File
	size    int64
	entries int
	dirty   bool
}

// Queue 为并发安全的本地磁盘队列。
type Queue struct {
	mu      sync.Mutex
	opt     Options
	shards  []*shard
	entries []*entry
	index   map[string]*entry
	bytes   int64
	nextSeq int
	closed  bool
	evicted int64
	corrupt int
}

// DedupID 生成队列记录 ID：各段以 0x1f 连接后取 SHA-256 前 32 位十六进制。
func DedupID(parts ...string) string {
	h := sha256.New()
	for i, p := range parts {
		if i > 0 {
			h.Write([]byte{0x1f})
		}
		h.Write([]byte(p))
	}
	return hex.EncodeToString(h.Sum(nil))[:32]
}

// Open 打开或创建队列目录，并重建内存索引。
func Open(opt Options) (*Queue, error) {
	if strings.TrimSpace(opt.Dir) == "" {
		return nil, errors.New("队列目录不能为空")
	}
	if opt.Now == nil {
		opt.Now = time.Now
	}
	if opt.ShardMaxBytes <= 0 {
		opt.ShardMaxBytes = defaultShardMaxBytes
	}
	if opt.MaxRecordBytes <= 0 {
		opt.MaxRecordBytes = defaultMaxRecordBytes
	}
	if opt.MaxBytes < 0 || opt.MaxAge < 0 {
		return nil, errors.New("队列容量与保留时间不能为负")
	}
	if err := os.MkdirAll(opt.Dir, 0o750); err != nil {
		return nil, fmt.Errorf("创建队列目录失败：%w", err)
	}
	q := &Queue{opt: opt, index: make(map[string]*entry)}
	dirEntries, err := os.ReadDir(opt.Dir)
	if err != nil {
		return nil, fmt.Errorf("读取队列目录失败：%w", err)
	}
	type shardFile struct {
		seq  int
		name string
	}
	var files []shardFile
	for _, de := range dirEntries {
		if de.IsDir() {
			continue
		}
		name := de.Name()
		if !strings.HasPrefix(name, shardPrefix) || !strings.HasSuffix(name, shardSuffix) {
			continue
		}
		seq, perr := strconv.Atoi(strings.TrimSuffix(strings.TrimPrefix(name, shardPrefix), shardSuffix))
		if perr != nil || seq <= 0 {
			continue
		}
		files = append(files, shardFile{seq: seq, name: name})
	}
	sort.Slice(files, func(i, j int) bool { return files[i].seq < files[j].seq })

	for _, f := range files {
		path := filepath.Join(opt.Dir, f.name)
		raw, rerr := os.ReadFile(path)
		if rerr != nil {
			return nil, fmt.Errorf("读取队列分片失败：%w", rerr)
		}
		sh := &shard{seq: f.seq, name: f.name}
		lines := bytes.Split(raw, []byte("\n"))
		needCompact := false
		var expected int64
		for _, line := range lines {
			if len(bytes.TrimSpace(line)) == 0 {
				if len(line) > 0 {
					needCompact = true // 空行：压实去掉
				}
				continue
			}
			var fr frame
			if jerr := json.Unmarshal(line, &fr); jerr != nil || fr.ID == "" || !isJSONObject(fr.Result) {
				q.corrupt++
				needCompact = true
				continue
			}
			if _, dup := q.index[fr.ID]; dup {
				needCompact = true
				continue
			}
			cp := append([]byte(nil), line...)
			e := &entry{id: fr.ID, at: fr.At, line: cp, result: append([]byte(nil), fr.Result...), shard: sh}
			q.entries = append(q.entries, e)
			q.index[e.id] = e
			q.bytes += int64(len(cp) + 1)
			expected += int64(len(cp) + 1)
			sh.entries++
		}
		if needCompact {
			if err := q.rewriteShard(sh); err != nil {
				return nil, err
			}
		} else {
			file, oerr := os.OpenFile(path, os.O_WRONLY|os.O_APPEND, 0o640)
			if oerr != nil {
				return nil, fmt.Errorf("打开队列分片失败：%w", oerr)
			}
			sh.file = file
			sh.size = expected
		}
		if f.seq >= q.nextSeq {
			q.nextSeq = f.seq
		}
		if sh.entries > 0 {
			q.shards = append(q.shards, sh)
		} else {
			q.closeAndRemoveShard(sh)
		}
	}
	q.nextSeq++
	q.mu.Lock()
	q.enforceLocked(opt.Now())
	if err := q.compactDirtyLocked(); err != nil {
		q.mu.Unlock()
		return nil, err
	}
	q.mu.Unlock()
	return q, nil
}

func isJSONObject(raw []byte) bool {
	t := bytes.TrimSpace(raw)
	return len(t) > 0 && t[0] == '{' && json.Valid(t)
}

// Push 追加一条结果。同一 ID 已存在时返回 (false, nil)；空间超限时按策略淘汰最旧记录。
func (q *Queue) Push(id string, result []byte) (bool, error) {
	if strings.TrimSpace(id) == "" {
		return false, ErrInvalidID
	}
	if len(result) > q.opt.MaxRecordBytes {
		return false, ErrRecordTooLarge
	}
	if !isJSONObject(result) {
		return false, ErrInvalidPayload
	}
	q.mu.Lock()
	defer q.mu.Unlock()
	if q.closed {
		return false, ErrClosed
	}
	if _, ok := q.index[id]; ok {
		return false, nil
	}
	now := q.opt.Now()
	line, err := json.Marshal(frame{ID: id, At: now.UnixMilli(), Result: json.RawMessage(result)})
	if err != nil {
		return false, fmt.Errorf("序列化队列记录失败：%w", err)
	}
	if len(line)+1 > q.opt.MaxRecordBytes {
		return false, ErrRecordTooLarge
	}
	cur := q.currentShard()
	if cur == nil || (cur.entries > 0 && cur.size+int64(len(line)+1) > q.opt.ShardMaxBytes) {
		cur, err = q.newShardLocked()
		if err != nil {
			return false, err
		}
	}
	buf := make([]byte, 0, len(line)+1)
	buf = append(buf, line...)
	buf = append(buf, '\n')
	if _, err := cur.file.Write(buf); err != nil {
		return false, fmt.Errorf("写入队列分片失败：%w", err)
	}
	_ = cur.file.Sync()
	e := &entry{id: id, at: now.UnixMilli(), line: line, result: append([]byte(nil), result...), shard: cur}
	q.entries = append(q.entries, e)
	q.index[id] = e
	q.bytes += int64(len(line) + 1)
	cur.size += int64(len(line) + 1)
	cur.entries++
	q.enforceLocked(now)
	if err := q.compactDirtyLocked(); err != nil {
		return true, err
	}
	return true, nil
}

// Pending 返回最旧的至多 maxItems 条（maxItems <= 0 表示不限条数）待上报记录，
// 累计大小不超过 maxBytes（至少返回 1 条，避免单条超大记录阻塞队列）。
func (q *Queue) Pending(maxItems int, maxBytes int64) []Item {
	q.mu.Lock()
	defer q.mu.Unlock()
	if q.closed || len(q.entries) == 0 {
		return nil
	}
	out := make([]Item, 0, min(len(q.entries), maxInt(maxItems, 16)))
	var total int64
	for _, e := range q.entries {
		if maxItems > 0 && len(out) >= maxItems {
			break
		}
		sz := int64(len(e.line) + 1)
		if maxBytes > 0 && len(out) > 0 && total+sz > maxBytes {
			break
		}
		out = append(out, Item{ID: e.id, At: e.at, Result: append([]byte(nil), e.result...)})
		total += sz
	}
	return out
}

// Ack 确认已上报的记录（按 ID）。未知 ID 忽略。
func (q *Queue) Ack(ids []string) error {
	if len(ids) == 0 {
		return nil
	}
	q.mu.Lock()
	defer q.mu.Unlock()
	if q.closed {
		return ErrClosed
	}
	drop := make(map[string]struct{}, len(ids))
	for _, id := range ids {
		if _, ok := q.index[id]; ok {
			drop[id] = struct{}{}
		}
	}
	if len(drop) == 0 {
		return nil
	}
	kept := q.entries[:0]
	for _, e := range q.entries {
		if _, ok := drop[e.id]; ok {
			q.removeLocked(e)
			continue
		}
		kept = append(kept, e)
	}
	q.entries = kept
	return q.compactDirtyLocked()
}

// Enforce 按容量与保留时间执行一次淘汰。
func (q *Queue) Enforce() error {
	q.mu.Lock()
	defer q.mu.Unlock()
	if q.closed {
		return ErrClosed
	}
	q.enforceLocked(q.opt.Now())
	return q.compactDirtyLocked()
}

// Stats 返回队列统计。
func (q *Queue) Stats() Stats {
	q.mu.Lock()
	defer q.mu.Unlock()
	return Stats{Count: len(q.entries), Bytes: q.bytes, Evicted: q.evicted, Corrupt: q.corrupt}
}

// Close 关闭队列（已确认/未确认数据均保留在磁盘，下次 Open 可恢复）。
func (q *Queue) Close() error {
	q.mu.Lock()
	defer q.mu.Unlock()
	if q.closed {
		return nil
	}
	q.closed = true
	var first error
	for _, sh := range q.shards {
		if sh.file != nil {
			if err := sh.file.Close(); err != nil && first == nil {
				first = err
			}
			sh.file = nil
		}
	}
	return first
}

// ---- 内部方法 ----

func (q *Queue) currentShard() *shard {
	if len(q.shards) == 0 {
		return nil
	}
	return q.shards[len(q.shards)-1]
}

func (q *Queue) newShardLocked() (*shard, error) {
	seq := q.nextSeq
	q.nextSeq++
	name := fmt.Sprintf("%s%08d%s", shardPrefix, seq, shardSuffix)
	path := filepath.Join(q.opt.Dir, name)
	file, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_APPEND|os.O_EXCL, 0o640)
	if err != nil {
		return nil, fmt.Errorf("创建队列分片失败：%w", err)
	}
	sh := &shard{seq: seq, name: name, file: file}
	q.shards = append(q.shards, sh)
	return sh, nil
}

func (q *Queue) removeLocked(e *entry) {
	delete(q.index, e.id)
	q.bytes -= int64(len(e.line) + 1)
	if e.shard.entries > 0 {
		e.shard.entries--
	}
	e.shard.dirty = true
}

func (q *Queue) enforceLocked(now time.Time) {
	var cutoff int64
	if q.opt.MaxAge > 0 {
		cutoff = now.Add(-q.opt.MaxAge).UnixMilli()
	}
	k := 0
	for k < len(q.entries) {
		e := q.entries[k]
		expired := q.opt.MaxAge > 0 && e.at < cutoff
		over := q.opt.MaxBytes > 0 && q.bytes > q.opt.MaxBytes
		if !expired && !over {
			break
		}
		q.removeLocked(e)
		q.evicted++
		k++
	}
	if k > 0 {
		q.entries = q.entries[k:]
	}
}

// compactDirtyLocked 压实所有被删除记录影响的分片；分片内已无记录时删除文件。
func (q *Queue) compactDirtyLocked() error {
	if len(q.shards) == 0 {
		return nil
	}
	keptShards := q.shards[:0]
	var first error
	for _, sh := range q.shards {
		if sh.dirty {
			if err := q.rewriteShard(sh); err != nil && first == nil {
				first = err
			}
		}
		if sh.entries > 0 {
			keptShards = append(keptShards, sh)
		} else {
			q.closeAndRemoveShard(sh)
		}
	}
	q.shards = keptShards
	return first
}

// rewriteShard 用该分片尚在队列中的记录原子重写分片文件，并重新以追加方式打开。
func (q *Queue) rewriteShard(sh *shard) error {
	path := filepath.Join(q.opt.Dir, sh.name)
	if sh.file != nil {
		_ = sh.file.Close()
		sh.file = nil
	}
	var remaining []*entry
	for _, e := range q.entries {
		if e.shard == sh {
			remaining = append(remaining, e)
		}
	}
	if len(remaining) == 0 {
		if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
			return fmt.Errorf("删除空队列分片失败：%w", err)
		}
		sh.entries = 0
		sh.size = 0
		sh.dirty = false
		return nil
	}
	tmp, err := os.CreateTemp(q.opt.Dir, ".shard-*.tmp")
	if err != nil {
		return fmt.Errorf("重写队列分片失败：%w", err)
	}
	tmpName := tmp.Name()
	w := bufio.NewWriter(tmp)
	var size int64
	for _, e := range remaining {
		if _, werr := w.Write(e.line); werr != nil {
			err = werr
			break
		}
		if werr := w.WriteByte('\n'); werr != nil {
			err = werr
			break
		}
		size += int64(len(e.line) + 1)
	}
	if err == nil {
		err = w.Flush()
	}
	if err == nil {
		err = tmp.Sync()
	}
	if cerr := tmp.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		_ = os.Remove(tmpName)
		return fmt.Errorf("重写队列分片失败：%w", err)
	}
	if err := os.Rename(tmpName, path); err != nil {
		_ = os.Remove(tmpName)
		return fmt.Errorf("替换队列分片失败：%w", err)
	}
	file, err := os.OpenFile(path, os.O_WRONLY|os.O_APPEND, 0o640)
	if err != nil {
		return fmt.Errorf("打开队列分片失败：%w", err)
	}
	sh.file = file
	sh.size = size
	sh.entries = len(remaining)
	sh.dirty = false
	return nil
}

func (q *Queue) closeAndRemoveShard(sh *shard) {
	if sh.file != nil {
		_ = sh.file.Close()
		sh.file = nil
	}
	_ = os.Remove(filepath.Join(q.opt.Dir, sh.name))
	sh.entries = 0
	sh.dirty = false
}

func min(a, b int) int {
	if a < b {
		return a
	}
	return b
}

func maxInt(a, b int) int {
	if a > b {
		return a
	}
	return b
}
