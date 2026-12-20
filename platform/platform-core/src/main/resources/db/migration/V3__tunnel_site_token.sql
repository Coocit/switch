-- V3__tunnel_site_token.sql
-- 隧道站点（ssh_tunnel，center_dials）经 SSH -L 访问采集器回环服务时需携带站点令牌（X-Site-Token）。
-- 本列只保存密钥引用（secret://...），令牌明文加密存放在 secret_ref 表，由 SecretStore 解密使用。
-- 回滚说明：增量加列，向后兼容；回滚时旧版本忽略该列即可（SQLite 旧版本不支持 DROP COLUMN）。

ALTER TABLE site_tunnel ADD COLUMN site_token_ref TEXT;
