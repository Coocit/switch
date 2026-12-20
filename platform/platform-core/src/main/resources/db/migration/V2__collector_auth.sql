-- V2__collector_auth.sql
-- 采集器注册成功后的长期认证令牌（仅存 SHA-256）与采集器最近来源 IP。
-- 背景：V1 中 collector 表只有注册阶段的一次性令牌表 collector_token；
--       采集器注册成功后需要一个长期令牌用于后续心跳 / 取作业 / 上报结果。
-- 回滚说明：SQLite 不支持 DROP COLUMN（旧版本），回滚需重建 collector 表；本迁移为增量加列，向后兼容。

ALTER TABLE collector ADD COLUMN token_hash TEXT;
ALTER TABLE collector ADD COLUMN last_ip TEXT;
CREATE UNIQUE INDEX uk_collector_token_hash ON collector (token_hash);
