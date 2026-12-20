-- V1__init.sql
-- NetOps 平台初始数据库结构（SQLite 兼容；PostgreSQL 使用的后续迁移脚本在后续里程碑单独提供）
-- 约定：
--   1. 对外可见的业务实体主键使用带前缀的文本 ID（如 s- / d- / c- / j- / a-），日志类表使用自增整数；
--   2. 时间统一为 UTC 毫秒整数，字段名以 _at 结尾；交易日历的日期使用 ISO 文本（YYYY-MM-DD）；
--   3. JSON 字段以 TEXT 存储；
--   4. 核心业务表带 deleted_at 软删除字段（空表示未删除）。
-- 回滚说明：本脚本为初始迁移，回滚等同于删除数据库文件；发布后只增不改，由后续 V2、V3… 演进。

-- ---------------------------------------------------------------------------
-- 1. 组织与权限
-- ---------------------------------------------------------------------------

CREATE TABLE sys_role (
  code        TEXT PRIMARY KEY,
  name        TEXT NOT NULL,
  permissions TEXT NOT NULL DEFAULT '[]'
);

CREATE TABLE sys_user (
  id            TEXT PRIMARY KEY,
  username      TEXT NOT NULL,
  password_hash TEXT NOT NULL,
  display_name  TEXT,
  role_code     TEXT NOT NULL REFERENCES sys_role (code),
  status        TEXT NOT NULL DEFAULT 'active',
  last_login_at INTEGER,
  last_login_ip TEXT,
  created_at    INTEGER NOT NULL,
  created_by    TEXT,
  updated_at    INTEGER,
  updated_by    TEXT
);
CREATE UNIQUE INDEX uk_user_username ON sys_user (username);

CREATE TABLE sys_user_site (
  user_id TEXT NOT NULL,
  site_id TEXT NOT NULL,
  PRIMARY KEY (user_id, site_id)
);

CREATE TABLE sys_login_ip_rule (
  id         TEXT PRIMARY KEY,
  cidr       TEXT NOT NULL,
  user_id    TEXT,
  enabled    INTEGER NOT NULL DEFAULT 1,
  note       TEXT,
  created_at INTEGER
);
CREATE INDEX idx_iprule_user ON sys_login_ip_rule (user_id);

CREATE TABLE api_token (
  id           TEXT PRIMARY KEY,
  name         TEXT NOT NULL,
  token_hash   TEXT NOT NULL,
  scopes       TEXT NOT NULL DEFAULT '[]',
  qps_limit    INTEGER NOT NULL DEFAULT 10,
  expires_at   INTEGER,
  revoked_at   INTEGER,
  last_used_at INTEGER,
  created_at   INTEGER NOT NULL,
  created_by   TEXT
);
CREATE UNIQUE INDEX uk_token_hash ON api_token (token_hash);

CREATE TABLE sys_setting (
  "key"      TEXT PRIMARY KEY,
  value      TEXT,
  updated_at INTEGER,
  updated_by TEXT
);

CREATE TABLE secret_ref (
  id          TEXT PRIMARY KEY,
  ref         TEXT NOT NULL,
  cipher_text TEXT NOT NULL,
  kek_version INTEGER NOT NULL DEFAULT 1,
  updated_at  INTEGER
);
CREATE UNIQUE INDEX uk_secret_ref ON secret_ref (ref);

CREATE TABLE audit_log (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  site_id     TEXT,
  user_id     TEXT,
  action      TEXT NOT NULL,
  object_type TEXT,
  object_id   TEXT,
  "before"    TEXT,
  "after"     TEXT,
  ip          TEXT,
  trace_id    TEXT,
  at          INTEGER NOT NULL
);
CREATE INDEX idx_audit_at ON audit_log (at);
CREATE INDEX idx_audit_obj ON audit_log (object_type, object_id);

-- ---------------------------------------------------------------------------
-- 2. 站点、采集器与隧道
-- ---------------------------------------------------------------------------

CREATE TABLE site (
  id            TEXT PRIMARY KEY,
  code          TEXT NOT NULL,
  name          TEXT NOT NULL,
  timezone      TEXT NOT NULL DEFAULT 'Asia/Shanghai',
  access_mode   TEXT NOT NULL DEFAULT 'direct' CHECK (access_mode IN ('direct', 'ssh_tunnel', 'ssh_exec')),
  calendar_code TEXT NOT NULL DEFAULT 'CN-A',
  policy_id     TEXT NOT NULL DEFAULT 'default',
  status        TEXT NOT NULL DEFAULT 'enabled',
  created_at    INTEGER NOT NULL,
  created_by    TEXT,
  updated_at    INTEGER,
  updated_by    TEXT,
  deleted_at    INTEGER
);
CREATE UNIQUE INDEX uk_site_code ON site (code);

CREATE TABLE site_tunnel (
  id                      TEXT PRIMARY KEY,
  site_id                 TEXT NOT NULL REFERENCES site (id),
  direction               TEXT NOT NULL CHECK (direction IN ('center_dials', 'edge_reverse')),
  ssh_host                TEXT NOT NULL,
  ssh_port                INTEGER NOT NULL,
  ssh_user                TEXT NOT NULL,
  key_ref                 TEXT,
  host_key_fingerprint    TEXT,
  local_bind              TEXT,
  remote_forward          TEXT,
  keepalive_interval_sec  INTEGER NOT NULL DEFAULT 30,
  keepalive_count_max     INTEGER NOT NULL DEFAULT 3,
  enabled                 INTEGER NOT NULL DEFAULT 1,
  created_at              INTEGER,
  updated_at              INTEGER
);
CREATE UNIQUE INDEX uk_tunnel_site ON site_tunnel (site_id);

CREATE TABLE collector (
  id                TEXT PRIMARY KEY,
  site_id           TEXT NOT NULL REFERENCES site (id),
  name              TEXT NOT NULL,
  role              TEXT NOT NULL DEFAULT 'collector' CHECK (role IN ('collector', 'agent')),
  status            TEXT NOT NULL DEFAULT 'offline',
  version           TEXT,
  arch              TEXT,
  last_heartbeat_at INTEGER,
  capabilities      TEXT,
  queue_count       INTEGER NOT NULL DEFAULT 0,
  queue_bytes       INTEGER NOT NULL DEFAULT 0,
  clock_skew_ms     INTEGER,
  enrolled_at       INTEGER,
  revoked_at        INTEGER,
  created_at        INTEGER NOT NULL
);
CREATE INDEX idx_collector_site ON collector (site_id);

CREATE TABLE collector_token (
  id         TEXT PRIMARY KEY,
  site_id    TEXT NOT NULL REFERENCES site (id),
  token_hash TEXT NOT NULL,
  expires_at INTEGER,
  used_at    INTEGER,
  created_at INTEGER NOT NULL,
  created_by TEXT
);
CREATE UNIQUE INDEX uk_ctoken_hash ON collector_token (token_hash);

-- ---------------------------------------------------------------------------
-- 3. 设备与拓扑
-- ---------------------------------------------------------------------------

CREATE TABLE ha_group (
  id                TEXT PRIMARY KEY,
  site_id           TEXT NOT NULL REFERENCES site (id),
  name              TEXT NOT NULL,
  vendor            TEXT,
  primary_device_id TEXT,
  member_count      INTEGER NOT NULL DEFAULT 0,
  created_at        INTEGER,
  updated_at        INTEGER
);
CREATE INDEX idx_hagroup_site ON ha_group (site_id);

CREATE TABLE area (
  id         TEXT PRIMARY KEY,
  site_id    TEXT NOT NULL REFERENCES site (id),
  parent_id  TEXT,
  name       TEXT NOT NULL,
  sort       INTEGER NOT NULL DEFAULT 0,
  meta       TEXT,
  created_at INTEGER
);
CREATE INDEX idx_area_site ON area (site_id);

CREATE TABLE device_group (
  id         TEXT PRIMARY KEY,
  site_id    TEXT NOT NULL REFERENCES site (id),
  name       TEXT NOT NULL,
  created_at INTEGER
);

CREATE TABLE device (
  id             TEXT PRIMARY KEY,
  site_id        TEXT NOT NULL REFERENCES site (id),
  name           TEXT NOT NULL,
  mgmt_ip        TEXT NOT NULL,
  category       TEXT NOT NULL DEFAULT 'network' CHECK (category IN ('network', 'host', 'ap', 'aux')),
  vendor         TEXT,
  model          TEXT,
  profile_code   TEXT,
  profile_version TEXT,
  snmp_version   TEXT,
  credential_ref TEXT,
  area_id        TEXT,
  group_id       TEXT,
  ha_group_id    TEXT,
  ha_role        TEXT,
  is_critical    INTEGER NOT NULL DEFAULT 0,
  enabled        INTEGER NOT NULL DEFAULT 1,
  last_seen_at   INTEGER,
  last_status    TEXT,
  created_at     INTEGER NOT NULL,
  created_by     TEXT,
  updated_at     INTEGER,
  updated_by     TEXT,
  deleted_at     INTEGER
);
CREATE UNIQUE INDEX uk_device_site_ip ON device (site_id, mgmt_ip) WHERE deleted_at IS NULL;
CREATE INDEX idx_device_site ON device (site_id);
CREATE INDEX idx_device_ha ON device (ha_group_id);

CREATE TABLE device_port (
  id             INTEGER PRIMARY KEY AUTOINCREMENT,
  device_id      TEXT NOT NULL REFERENCES device (id),
  if_index       INTEGER NOT NULL,
  if_name        TEXT,
  if_descr       TEXT,
  admin_status   TEXT,
  oper_status    TEXT,
  speed_mbps     INTEGER,
  monitor_log    INTEGER NOT NULL DEFAULT 1,
  monitor_alarm  INTEGER NOT NULL DEFAULT 1,
  monitor_traffic INTEGER NOT NULL DEFAULT 1,
  updated_at     INTEGER
);
CREATE UNIQUE INDEX uk_port ON device_port (device_id, if_index);

CREATE TABLE topology_node (
  id        TEXT PRIMARY KEY,
  site_id   TEXT NOT NULL REFERENCES site (id),
  device_id TEXT NOT NULL REFERENCES device (id),
  x         REAL NOT NULL DEFAULT 0,
  y         REAL NOT NULL DEFAULT 0,
  layer     INTEGER NOT NULL DEFAULT 0,
  style     TEXT
);
CREATE UNIQUE INDEX uk_node_device ON topology_node (device_id);

CREATE TABLE topology_link (
  id              TEXT PRIMARY KEY,
  site_id         TEXT NOT NULL REFERENCES site (id),
  src_device_id   TEXT NOT NULL,
  src_port        TEXT,
  dst_device_id   TEXT NOT NULL,
  dst_port        TEXT,
  discover_method TEXT NOT NULL DEFAULT 'manual' CHECK (discover_method IN ('manual', 'lldp', 'arp', 'mac')),
  status          TEXT NOT NULL DEFAULT 'active',
  created_at      INTEGER,
  created_by      TEXT,
  updated_at      INTEGER
);
CREATE INDEX idx_link_site ON topology_link (site_id);

CREATE TABLE topology_checkpoint (
  id         TEXT PRIMARY KEY,
  site_id    TEXT NOT NULL REFERENCES site (id),
  name       TEXT,
  snapshot   TEXT,
  created_by TEXT,
  created_at INTEGER NOT NULL
);
CREATE INDEX idx_ckpt_site ON topology_checkpoint (site_id);

-- ---------------------------------------------------------------------------
-- 4. 采集、指标、日志与告警
-- ---------------------------------------------------------------------------

CREATE TABLE collect_job (
  id             TEXT PRIMARY KEY,
  site_id        TEXT NOT NULL,
  device_id      TEXT NOT NULL,
  slot           TEXT,
  interval_sec   INTEGER,
  payload        TEXT,
  enabled        INTEGER NOT NULL DEFAULT 1,
  policy_version TEXT,
  updated_at     INTEGER
);
CREATE INDEX idx_job_device ON collect_job (device_id);

CREATE TABLE metric_point (
  id        INTEGER PRIMARY KEY AUTOINCREMENT,
  device_id TEXT NOT NULL,
  metric    TEXT NOT NULL,
  port_id   INTEGER NOT NULL DEFAULT 0,
  at        INTEGER NOT NULL,
  value     REAL,
  quality   TEXT NOT NULL DEFAULT 'good'
);
CREATE UNIQUE INDEX uk_metric_point ON metric_point (device_id, metric, port_id, at);
CREATE INDEX idx_metric_series ON metric_point (device_id, metric, at);

CREATE TABLE host_metric (
  id        INTEGER PRIMARY KEY AUTOINCREMENT,
  device_id TEXT NOT NULL,
  metric    TEXT NOT NULL,
  port_id   INTEGER NOT NULL DEFAULT 0,
  at        INTEGER NOT NULL,
  value     REAL,
  quality   TEXT NOT NULL DEFAULT 'good'
);
CREATE UNIQUE INDEX uk_host_metric ON host_metric (device_id, metric, port_id, at);
CREATE INDEX idx_host_metric_series ON host_metric (device_id, metric, at);

CREATE TABLE syslog_record (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  site_id     TEXT,
  device_id   TEXT,
  severity    INTEGER,
  facility    INTEGER,
  logged_at   INTEGER,
  message     TEXT,
  ingested_at INTEGER NOT NULL,
  raw_ref     TEXT
);
CREATE INDEX idx_syslog_site_time ON syslog_record (site_id, logged_at);

CREATE TABLE trap_record (
  id         INTEGER PRIMARY KEY AUTOINCREMENT,
  site_id    TEXT,
  device_id  TEXT,
  trap_oid   TEXT,
  trap_name  TEXT,
  received_at INTEGER NOT NULL,
  payload    TEXT
);
CREATE INDEX idx_trap_site_time ON trap_record (site_id, received_at);

CREATE TABLE alarm_rule (
  id          TEXT PRIMARY KEY,
  site_id     TEXT,
  name        TEXT NOT NULL,
  target_type TEXT,
  metric      TEXT,
  condition   TEXT,
  level       TEXT,
  enabled     INTEGER NOT NULL DEFAULT 1,
  created_at  INTEGER,
  updated_at  INTEGER
);
CREATE INDEX idx_rule_site ON alarm_rule (site_id);

CREATE TABLE alarm_event (
  id           TEXT PRIMARY KEY,
  site_id      TEXT NOT NULL,
  device_id    TEXT,
  ha_group_id  TEXT,
  rule_id      TEXT,
  type         TEXT,
  level        TEXT,
  state        TEXT NOT NULL DEFAULT 'pending'
               CHECK (state IN ('pending', 'active', 'recovered', 'acked', 'cleared')),
  title        TEXT,
  first_at     INTEGER NOT NULL,
  last_at      INTEGER NOT NULL,
  recovered_at INTEGER,
  acked_by     TEXT,
  acked_at     INTEGER,
  acked_note   TEXT,
  cleared_at   INTEGER,
  suppressed   INTEGER NOT NULL DEFAULT 0,
  count        INTEGER NOT NULL DEFAULT 1,
  dedup_key    TEXT NOT NULL
);
CREATE INDEX idx_alarm_site_state ON alarm_event (site_id, state);
CREATE INDEX idx_alarm_device ON alarm_event (device_id);
CREATE INDEX idx_alarm_dedup ON alarm_event (dedup_key, state);

CREATE TABLE alarm_notify_log (
  id       INTEGER PRIMARY KEY AUTOINCREMENT,
  alarm_id TEXT NOT NULL,
  channel  TEXT NOT NULL,
  target   TEXT,
  status   TEXT,
  sent_at  INTEGER,
  error    TEXT
);
CREATE INDEX idx_notify_alarm ON alarm_notify_log (alarm_id);

CREATE TABLE offline_event (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  site_id     TEXT,
  device_id   TEXT NOT NULL,
  status      TEXT NOT NULL CHECK (status IN ('up', 'down')),
  at          INTEGER NOT NULL,
  duration_ms INTEGER
);
CREATE INDEX idx_offline_device ON offline_event (device_id, at);

CREATE TABLE ha_role_event (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  ha_group_id TEXT NOT NULL,
  device_id   TEXT,
  old_role    TEXT,
  new_role    TEXT,
  at          INTEGER NOT NULL
);
CREATE INDEX idx_harole_group ON ha_role_event (ha_group_id, at);

CREATE TABLE task (
  id          TEXT PRIMARY KEY,
  site_id     TEXT,
  type        TEXT NOT NULL,
  state       TEXT NOT NULL DEFAULT 'pending',
  progress    INTEGER NOT NULL DEFAULT 0,
  params      TEXT,
  result      TEXT,
  created_by  TEXT,
  created_at  INTEGER NOT NULL,
  finished_at INTEGER
);
CREATE INDEX idx_task_site ON task (site_id);

CREATE TABLE report (
  id           TEXT PRIMARY KEY,
  site_id      TEXT,
  type         TEXT NOT NULL,
  period_start INTEGER,
  period_end   INTEGER,
  file_path    TEXT,
  created_at   INTEGER NOT NULL
);
CREATE INDEX idx_report_site ON report (site_id);

-- ---------------------------------------------------------------------------
-- 5. 日历与策略
-- ---------------------------------------------------------------------------

CREATE TABLE trade_calendar (
  market     TEXT NOT NULL DEFAULT 'CN-A',
  trade_date TEXT NOT NULL,
  is_open    INTEGER NOT NULL,
  note       TEXT,
  PRIMARY KEY (market, trade_date)
);

CREATE TABLE trade_policy (
  id             TEXT PRIMARY KEY,
  name           TEXT NOT NULL,
  trading_start  TEXT NOT NULL DEFAULT '09:00',
  trading_end    TEXT NOT NULL DEFAULT '15:00',
  post_close_end TEXT NOT NULL DEFAULT '15:30',
  night_start    TEXT NOT NULL DEFAULT '22:00',
  night_end      TEXT NOT NULL DEFAULT '06:00',
  slot_params    TEXT,
  enabled        INTEGER NOT NULL DEFAULT 1,
  created_at     INTEGER,
  updated_at     INTEGER
);

CREATE TABLE schema_version_note (
  version   TEXT PRIMARY KEY,
  note      TEXT,
  noted_at  INTEGER
);

-- ---------------------------------------------------------------------------
-- 6. 初始数据
-- ---------------------------------------------------------------------------

INSERT INTO sys_role (code, name, permissions) VALUES
  ('viewer',   '浏览者',     '["device:read","topology:read","alarm:read"]'),
  ('operator', '运维人员',   '["device:read","topology:read","alarm:read","alarm:handle","tools:use"]'),
  ('designer', '设计人员',   '["device:read","device:write","topology:read","topology:design","alarm:read","tools:use"]'),
  ('admin',    '系统管理员', '["device:read","device:write","topology:read","topology:design","alarm:read","alarm:handle","tools:use","site:manage","user:manage","token:manage","setting:manage","audit:read"]');

INSERT INTO trade_policy (id, name, trading_start, trading_end, post_close_end, night_start, night_end, slot_params, enabled) VALUES
  ('default', '默认交易时段策略', '09:00', '15:00', '15:30', '22:00', '06:00',
   '{"trading":{"criticalIntervalSec":120,"normalIntervalSec":300,"maxConcurrentDevices":4,"minRequestIntervalMs":200},"postClose":{"intervalSec":60,"allowFullWalk":true},"standard":{"intervalSec":60,"allowFullWalk":true},"night":{"intervalSec":60,"allowFullWalk":true}}',
   1);

INSERT INTO sys_setting ("key", value) VALUES ('offline.threshold.ms', '90000');

INSERT INTO schema_version_note (version, note) VALUES ('1', '初始结构：权限、站点/采集器/隧道、设备/拓扑、采集/指标/告警、交易日历与策略');
