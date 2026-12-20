package queue

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func fakeClock(start time.Time) (now func() time.Time, advance func(d time.Duration)) {
	cur := start
	return func() time.Time { return cur }, func(d time.Duration) { cur = cur.Add(d) }
}

func payload(job string) []byte {
	return []byte(fmt.Sprintf(`{"protocol":"result/v0","jobId":"%s","deviceId":"d-1","collectedAt":1,"values":[],"truncated":false,"error":null}`, job))
}

func mustPush(t *testing.T, q *Queue, id, job string) {
	t.Helper()
	added, err := q.Push(id, payload(job))
	if err != nil || !added {
		t.Fatalf("Push(%s) = %v, %v；期望新增成功", id, added, err)
	}
}

func TestPushPendingAckAndPersist(t *testing.T) {
	now, _ := fakeClock(time.UnixMilli(1_700_000_000_000))
	dir := t.TempDir()
	q, err := Open(Options{Dir: dir, MaxBytes: 10 << 20, MaxAge: time.Hour, Now: now})
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	if st := q.Stats(); st.Count != 0 || st.Bytes != 0 {
		t.Fatalf("空队列统计不符：%+v", st)
	}
	ids := []string{"id-1", "id-2", "id-3"}
	for i, id := range ids {
		mustPush(t, q, id, fmt.Sprintf("j-%d", i))
	}
	// 重复 ID 被忽略（幂等）。
	added, err := q.Push("id-2", payload("j-dup"))
	if err != nil || added {
		t.Fatalf("重复 ID 应被忽略：added=%v err=%v", added, err)
	}
	st := q.Stats()
	if st.Count != 3 || st.Bytes <= 0 {
		t.Fatalf("统计不符：%+v", st)
	}

	// 旧 → 新顺序返回。
	items := q.Pending(2, 0)
	if len(items) != 2 || items[0].ID != "id-1" || items[1].ID != "id-2" {
		t.Fatalf("Pending(2) 结果不符：%+v", items)
	}
	var res map[string]any
	if err := json.Unmarshal(items[0].Result, &res); err != nil || res["jobId"] != "j-0" {
		t.Fatalf("Result 字段应为原始 result JSON：%s err=%v", items[0].Result, err)
	}
	if items[0].At != 1_700_000_000_000 {
		t.Fatalf("入队时间不符：%d", items[0].At)
	}

	// 只确认前两条：第三条保留。
	if err := q.Ack([]string{"id-1", "id-2", "不存在"}); err != nil {
		t.Fatalf("Ack: %v", err)
	}
	if st := q.Stats(); st.Count != 1 {
		t.Fatalf("Ack 后应剩 1 条：%+v", st)
	}
	if err := q.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	// 重新打开：未确认的 id-3 仍在。
	q2, err := Open(Options{Dir: dir, MaxBytes: 10 << 20, MaxAge: time.Hour, Now: now})
	if err != nil {
		t.Fatalf("重新 Open: %v", err)
	}
	defer q2.Close()
	items = q2.Pending(10, 0)
	if len(items) != 1 || items[0].ID != "id-3" || !strings.Contains(string(items[0].Result), "j-2") {
		t.Fatalf("重启后应只保留未确认记录：%+v", items)
	}
	if st := q2.Stats(); st.Count != 1 || st.Bytes != int64(len(items[0].Result)+len(`{"id":"id-3","at":1700000000000,"result":}`)+2) {
		// 仅校验字节数 > 0 且与实际文件大小一致
		entries, _ := os.ReadDir(dir)
		var size int64
		for _, de := range entries {
			if !de.IsDir() && strings.HasPrefix(de.Name(), "shard-") {
				info, _ := de.Info()
				size += info.Size()
			}
		}
		if st.Bytes != size {
			t.Fatalf("统计字节数 %d 与分片文件总大小 %d 不一致", st.Bytes, size)
		}
	}
	// 推入新记录后文件追加，旧记录不受影响。
	mustPush(t, q2, "id-4", "j-3")
	if got := q2.Pending(10, 0); len(got) != 2 || got[0].ID != "id-3" || got[1].ID != "id-4" {
		t.Fatalf("重启后追加顺序不符：%+v", got)
	}
}

func TestPushValidation(t *testing.T) {
	q, err := Open(Options{Dir: t.TempDir(), MaxRecordBytes: 64})
	if err != nil {
		t.Fatal(err)
	}
	defer q.Close()
	if _, err := q.Push("", []byte(`{}`)); !errors.Is(err, ErrInvalidID) {
		t.Fatalf("空 ID 应返回 ErrInvalidID，实际 %v", err)
	}
	if _, err := q.Push("x", []byte(`not-json`)); !errors.Is(err, ErrInvalidPayload) {
		t.Fatalf("非 JSON 应返回 ErrInvalidPayload，实际 %v", err)
	}
	if _, err := q.Push("x", []byte(`[1,2]`)); !errors.Is(err, ErrInvalidPayload) {
		t.Fatalf("非对象 JSON 应返回 ErrInvalidPayload，实际 %v", err)
	}
	if _, err := q.Push("x", []byte(`null`)); !errors.Is(err, ErrInvalidPayload) {
		t.Fatalf("null 应返回 ErrInvalidPayload，实际 %v", err)
	}
	if _, err := q.Push("x", []byte(`{"k":"`+strings.Repeat("a", 80)+`"}`)); !errors.Is(err, ErrRecordTooLarge) {
		t.Fatalf("超大记录应返回 ErrRecordTooLarge，实际 %v", err)
	}
	if st := q.Stats(); st.Count != 0 {
		t.Fatalf("失败入队不应改变统计：%+v", st)
	}
	if _, err := Open(Options{Dir: ""}); err == nil {
		t.Fatal("空目录应报错")
	}
	if _, err := Open(Options{Dir: t.TempDir(), MaxBytes: -1}); err == nil {
		t.Fatal("负容量应报错")
	}
}

func TestEvictionByMaxBytes(t *testing.T) {
	now, _ := fakeClock(time.UnixMilli(1_700_000_000_000))
	q, err := Open(Options{Dir: t.TempDir(), MaxBytes: 600, Now: now})
	if err != nil {
		t.Fatal(err)
	}
	defer q.Close()
	// 每条记录约 160 字节；推 8 条后应只保留最新的若干条。
	for i := 0; i < 8; i++ {
		mustPush(t, q, fmt.Sprintf("id-%d", i), fmt.Sprintf("j-%d", i))
	}
	st := q.Stats()
	if st.Bytes > 600 {
		t.Fatalf("超出容量上限：%d > 600", st.Bytes)
	}
	if st.Evicted == 0 {
		t.Fatal("应发生淘汰")
	}
	items := q.Pending(100, 0)
	if len(items) == 0 || st.Count != len(items) {
		t.Fatalf("统计条数 %d 与 Pending %d 不一致", st.Count, len(items))
	}
	// 保留的应是最新一批：最后一条必须是 id-7，最早的必须大于 id-0。
	if items[len(items)-1].ID != "id-7" {
		t.Fatalf("最新记录应保留：%+v", items)
	}
	if items[0].ID == "id-0" {
		t.Fatalf("最旧记录应被淘汰：%+v", items)
	}
	// 淘汰立即落盘：重新打开后不会读回已淘汰数据。
	_ = q.Close()
	q2, err := Open(Options{Dir: q.opt.Dir, MaxBytes: 600, Now: now})
	if err != nil {
		t.Fatal(err)
	}
	defer q2.Close()
	if got := q2.Pending(100, 0); len(got) != len(items) || got[0].ID != items[0].ID {
		t.Fatalf("重新打开后记录集合不符：%+v vs %+v", got, items)
	}
}

func TestEvictionByMaxAge(t *testing.T) {
	now, advance := fakeClock(time.UnixMilli(1_700_000_000_000))
	q, err := Open(Options{Dir: t.TempDir(), MaxAge: time.Hour, Now: now})
	if err != nil {
		t.Fatal(err)
	}
	defer q.Close()
	mustPush(t, q, "old", "j-old")
	advance(30 * time.Minute)
	mustPush(t, q, "mid", "j-mid")
	advance(45 * time.Minute) // old 已 75 分钟，mid 45 分钟
	mustPush(t, q, "new", "j-new")
	if err := q.Enforce(); err != nil {
		t.Fatal(err)
	}
	items := q.Pending(10, 0)
	if len(items) != 2 || items[0].ID != "mid" || items[1].ID != "new" {
		t.Fatalf("过期淘汰结果不符：%+v", items)
	}
	if st := q.Stats(); st.Evicted != 1 {
		t.Fatalf("淘汰计数应为 1：%+v", st)
	}
	// 推入新记录时也会触发过期淘汰。
	advance(61 * time.Minute) // mid、new 均已过期
	mustPush(t, q, "newest", "j-newest")
	if items := q.Pending(10, 0); len(items) != 1 || items[0].ID != "newest" {
		t.Fatalf("Push 时应触发过期淘汰：%+v", items)
	}
}

func TestShardRolloverAndCompaction(t *testing.T) {
	now, _ := fakeClock(time.UnixMilli(1_700_000_000_000))
	dir := t.TempDir()
	q, err := Open(Options{Dir: dir, ShardMaxBytes: 200, Now: now})
	if err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 10; i++ {
		mustPush(t, q, fmt.Sprintf("id-%02d", i), fmt.Sprintf("j-%d", i))
	}
	shards := shardNames(t, dir)
	if len(shards) < 3 {
		t.Fatalf("应滚动出多个分片：%v", shards)
	}
	// 确认前 7 条（跨越多个分片）后，空分片文件应被删除，部分分片被压实。
	if err := q.Ack([]string{"id-00", "id-01", "id-02", "id-03", "id-04", "id-05", "id-06"}); err != nil {
		t.Fatal(err)
	}
	if got := q.Pending(100, 0); len(got) != 3 || got[0].ID != "id-07" || got[2].ID != "id-09" {
		t.Fatalf("确认后剩余记录不符：%+v", got)
	}
	if after := shardNames(t, dir); len(after) > len(shards) || len(after) == 0 {
		t.Fatalf("压实后分片数量异常：前 %v，后 %v", shards, after)
	}
	_ = q.Close()
	// 重新打开校验持久化与统计一致。
	q2, err := Open(Options{Dir: dir, ShardMaxBytes: 200, Now: now})
	if err != nil {
		t.Fatal(err)
	}
	defer q2.Close()
	if got := q2.Pending(100, 0); len(got) != 3 || got[0].ID != "id-07" {
		t.Fatalf("重新打开后记录不符：%+v", got)
	}
	if st := q2.Stats(); st.Corrupt != 0 {
		t.Fatalf("不应有损坏记录：%+v", st)
	}
	// 全部确认后分片文件应清空。
	if err := q2.Ack([]string{"id-07", "id-08", "id-09"}); err != nil {
		t.Fatal(err)
	}
	if names := shardNames(t, dir); len(names) != 0 {
		t.Fatalf("全部确认后应删除所有分片：%v", names)
	}
	if st := q2.Stats(); st.Count != 0 || st.Bytes != 0 {
		t.Fatalf("全部确认后统计应清零：%+v", st)
	}
}

func TestOpenSkipsCorruptLinesAndDuplicates(t *testing.T) {
	dir := t.TempDir()
	good1 := `{"id":"a","at":1,"result":{"jobId":"j-a"}}`
	content := strings.Join([]string{good1, "not-a-json-line", `{"id":"b","at":2,"result":{"jobId":"j-b"}}`, `{"id":"c","at":3,"result":"not-object"}`, `{"id":"a","at":4,"result":{"jobId":"dup"}}`, "", `{"id":"d","at":5,"result":{"jobId":"j-d"}}`, `{"id":"e","at":6,"res`}, "\n")
	if err := os.WriteFile(filepath.Join(dir, "shard-00000001.ndjson"), []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
	// 忽略无关文件与非规范分片名。
	_ = os.WriteFile(filepath.Join(dir, "README.txt"), []byte("x"), 0o600)
	_ = os.WriteFile(filepath.Join(dir, "shard-abc.ndjson"), []byte("x"), 0o600)
	q, err := Open(Options{Dir: dir})
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer q.Close()
	items := q.Pending(10, 0)
	if len(items) != 3 || items[0].ID != "a" || items[1].ID != "b" || items[2].ID != "d" {
		t.Fatalf("损坏行/重复行应被跳过：%+v", items)
	}
	var res map[string]any
	if err := json.Unmarshal(items[0].Result, &res); err != nil || res["jobId"] != "j-a" {
		t.Fatalf("重复 ID 应保留首次出现的记录：%s", items[0].Result)
	}
	if st := q.Stats(); st.Corrupt == 0 {
		t.Fatalf("应统计损坏行数：%+v", st)
	}
	// 压实后文件不再包含损坏行，且重启后不再重复计数。
	if err := q.Enforce(); err != nil {
		t.Fatal(err)
	}
	_ = q.Close()
	q2, err := Open(Options{Dir: dir})
	if err != nil {
		t.Fatal(err)
	}
	defer q2.Close()
	if st := q2.Stats(); st.Corrupt != 0 || st.Count != 3 {
		t.Fatalf("压实后重新打开不应再有损坏行：%+v", st)
	}
}

func TestPendingLimitsAndClosed(t *testing.T) {
	q, err := Open(Options{Dir: t.TempDir()})
	if err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 5; i++ {
		mustPush(t, q, fmt.Sprintf("id-%d", i), "j")
	}
	// maxBytes 很小：至少返回 1 条，避免超大记录阻塞队列。
	items := q.Pending(10, 1)
	if len(items) != 1 {
		t.Fatalf("maxBytes 受限时应至少返回 1 条：%d", len(items))
	}
	// maxItems <= 0 表示不限条数。
	if items := q.Pending(0, 0); len(items) != 5 {
		t.Fatalf("maxItems=0 应返回全部：%d", len(items))
	}
	// 返回的结果是副本：修改不影响队列内容。
	items = q.Pending(1, 0)
	items[0].Result[0] = 'X'
	if again := q.Pending(1, 0); again[0].Result[0] != '{' {
		t.Fatal("Pending 应返回结果副本")
	}
	if err := q.Close(); err != nil {
		t.Fatal(err)
	}
	if _, err := q.Push("x", payload("j")); !errors.Is(err, ErrClosed) {
		t.Fatalf("关闭后 Push 应返回 ErrClosed，实际 %v", err)
	}
	if err := q.Ack([]string{"id-0"}); !errors.Is(err, ErrClosed) {
		t.Fatalf("关闭后 Ack 应返回 ErrClosed，实际 %v", err)
	}
	if err := q.Enforce(); !errors.Is(err, ErrClosed) {
		t.Fatalf("关闭后 Enforce 应返回 ErrClosed，实际 %v", err)
	}
	if items := q.Pending(10, 0); items != nil {
		t.Fatalf("关闭后 Pending 应返回 nil：%+v", items)
	}
	// 幂等关闭与空 Ack。
	if err := q.Close(); err != nil {
		t.Fatalf("重复 Close 应无错：%v", err)
	}
	q3, _ := Open(Options{Dir: t.TempDir()})
	defer q3.Close()
	if err := q3.Ack(nil); err != nil || q3.Ack([]string{}) != nil {
		t.Fatalf("空 Ack 应无错：%v", err)
	}
	if err := q3.Ack([]string{"missing"}); err != nil {
		t.Fatalf("未知 ID Ack 应无错：%v", err)
	}
}

func TestConcurrentPushAck(t *testing.T) {
	now, _ := fakeClock(time.UnixMilli(1_700_000_000_000))
	q, err := Open(Options{Dir: t.TempDir(), MaxBytes: 1 << 20, Now: now})
	if err != nil {
		t.Fatal(err)
	}
	defer q.Close()
	var wg sync.WaitGroup
	const workers = 8
	const perWorker = 25
	for w := 0; w < workers; w++ {
		wg.Add(1)
		go func(w int) {
			defer wg.Done()
			for i := 0; i < perWorker; i++ {
				id := fmt.Sprintf("w%d-%d", w, i)
				ok, err := q.Push(id, payload("j"))
				if err != nil || !ok {
					t.Errorf("Push(%s) 失败：%v %v", id, ok, err)
				}
				if i%5 == 0 {
					items := q.Pending(3, 0)
					ids := make([]string, 0, len(items))
					for _, it := range items {
						ids = append(ids, it.ID)
					}
					_ = q.Ack(ids)
				}
			}
		}(w)
	}
	wg.Wait()
	st := q.Stats()
	items := q.Pending(0, 0)
	if st.Count != len(items) {
		t.Fatalf("并发后统计条数 %d 与 Pending %d 不一致", st.Count, len(items))
	}
	// 全部确认后清空；统计归零。
	ids := make([]string, 0, len(items))
	for _, it := range items {
		ids = append(ids, it.ID)
	}
	if err := q.Ack(ids); err != nil {
		t.Fatal(err)
	}
	if st := q.Stats(); st.Count != 0 || st.Bytes != 0 {
		t.Fatalf("全部确认后应清零：%+v", st)
	}
}

func TestDedupIDStableAndDistinct(t *testing.T) {
	a := DedupID("result", "j-d-1", "1700000000000")
	b := DedupID("result", "j-d-1", "1700000000000")
	c := DedupID("result", "j-d-1", "1700000000001")
	if a != b {
		t.Fatal("相同输入应得到相同 ID")
	}
	if a == c {
		t.Fatal("不同 collectedAt 应得到不同 ID")
	}
	if len(a) != 32 {
		t.Fatalf("ID 长度应为 32：%d", len(a))
	}
	// 分隔符防拼接歧义："ab"+"c" 与 "a"+"bc" 必须不同。
	if DedupID("ab", "c") == DedupID("a", "bc") {
		t.Fatal("分段拼接存在歧义")
	}
}

func shardNames(t *testing.T, dir string) []string {
	t.Helper()
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	var out []string
	for _, de := range entries {
		if strings.HasPrefix(de.Name(), shardPrefix) && strings.HasSuffix(de.Name(), shardSuffix) {
			out = append(out, de.Name())
		}
	}
	return out
}
