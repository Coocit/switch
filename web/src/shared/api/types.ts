// 与 platform-api 对应的类型定义（见 docs/产品交付文档/06-接口设计说明书.md 与各 Controller 的 record 定义）。
// 约定：时间字段一律为 UTC 毫秒整数；统一响应 { code, message, data, traceId }。

export interface ApiResponse<T> {
  code: string;
  message: string;
  data: T;
  traceId: string;
}

export interface PageResult<T> {
  items: T[];
  total: number;
  page: number;
  size: number;
}

export interface UserView {
  id: string;
  username: string;
  displayName: string;
  roleCode: string;
  roleName: string;
  permissions: string[];
  siteIds: string[];
  allSites: boolean;
  authType: string;
}

export interface LoginResponse {
  token: string;
  tokenType: string;
  expiresAt: number;
  user: UserView;
}

export interface TunnelView {
  id: string;
  direction: string;
  sshHost: string;
  sshPort: number;
  sshUser: string;
  keyRef: string;
  hostKeyFingerprint: string;
  localBind: string;
  remoteForward: string;
  keepaliveIntervalSec: number;
  keepaliveCountMax: number;
  enabled: boolean;
  /** 站点令牌的密钥引用（secret://…），中心经隧道调用边缘同步接口时携带。 */
  siteTokenRef: string | null;
}

export type TunnelState = 'DISABLED' | 'CONFIG_ERROR' | 'CONNECTING' | 'HEALTHY' | 'DEGRADED' | 'DOWN';

/** 中心隧道管理器维护的运行状态（GET /api/v1/sites/{id}/status 的 tunnelStatus）。 */
export interface TunnelStatusView {
  siteId: string;
  state: TunnelState | string;
  stateLabel: string;
  message: string;
  connectedAt: number | null;
  lastSyncAt: number | null;
  lastSuccessAt: number | null;
  consecutiveFailures: number;
  reconnects: number;
  nextRetryAt: number | null;
  clockSkewMs: number | null;
  clockSkewWarning: boolean;
  queueCount: number;
  queueBytes: number;
  collectorId: string | null;
  collectorVersion: string | null;
  localAddress: string | null;
  lastAccepted: number;
  lastDuplicate: number;
  lastRejected: number;
  updatedAt: number | null;
}

/** 密钥管理条目（只含引用与元数据，不含明文）。 */
export interface SecretInfo {
  ref: string;
  kekVersion: number;
  updatedAt: number;
}

export type AccessMode = 'direct' | 'ssh_tunnel';

export interface SiteView {
  id: string;
  code: string;
  name: string;
  timezone: string;
  accessMode: AccessMode | string;
  calendarCode: string | null;
  policyId: string | null;
  status: string;
  tunnel: TunnelView | null;
  createdAt: number;
  updatedAt: number | null;
}

export interface CollectorStats {
  total: number;
  online: number;
  lastHeartbeatAt: number | null;
  status: string | null;
}

export interface DeviceStats {
  total: number;
  online: number;
  offline: number;
}

export type SlotName = 'TRADING' | 'POST_CLOSE' | 'STANDARD' | 'NIGHT';

export interface SiteStatusView {
  siteId: string;
  siteCode: string;
  siteName: string;
  accessMode: string;
  slot: SlotName | string;
  slotLabel: string;
  protectedSlot: boolean;
  nextSwitchAt: number;
  tradingDay: boolean;
  policyId: string | null;
  policyVersion: string | null;
  collectors: CollectorStats;
  devices: DeviceStats;
  tunnel: TunnelView | null;
  tunnelStatus: TunnelStatusView | null;
  serverTime: number;
}

export interface CollectorInfo {
  id: string;
  siteId: string;
  name: string;
  role: string;
  status: string;
  version: string | null;
  arch: string | null;
  lastHeartbeatAt: number | null;
  capabilities: string | null;
  queueCount: number;
  queueBytes: number;
  clockSkewMs: number | null;
  enrolledAt: number | null;
  revokedAt: number | null;
}

export interface DeviceView {
  id: string;
  siteId: string;
  name: string;
  mgmtIp: string;
  category: string;
  vendor: string | null;
  model: string | null;
  profileCode: string | null;
  profileVersion: string | null;
  effectiveProfile: string | null;
  snmpVersion: string | null;
  credentialRef: string | null;
  credentialConfigured: boolean;
  areaId: string | null;
  groupId: string | null;
  haGroupId: string | null;
  haRole: string | null;
  critical: boolean;
  enabled: boolean;
  lastSeenAt: number | null;
  lastStatus: string | null;
  createdAt: number;
  updatedAt: number | null;
}

export interface DeviceRequest {
  siteId?: string;
  name: string;
  mgmtIp: string;
  category: string;
  vendor?: string | null;
  model?: string | null;
  profileCode?: string | null;
  profileVersion?: string | null;
  snmpVersion?: string | null;
  credentialRef?: string | null;
  areaId?: string | null;
  groupId?: string | null;
  haGroupId?: string | null;
  haRole?: string | null;
  critical?: boolean;
  enabled?: boolean;
}

export interface ImportItem {
  name?: string;
  mgmtIp: string;
  category?: string;
  vendor?: string | null;
  model?: string | null;
  profileCode?: string | null;
  profileVersion?: string | null;
  snmpVersion?: string | null;
  credentialRef?: string | null;
  areaId?: string | null;
  groupId?: string | null;
  haGroupId?: string | null;
  haRole?: string | null;
  critical?: boolean;
  enabled?: boolean;
}

export interface ImportError {
  index: number;
  mgmtIp: string | null;
  code: string;
  message: string;
}

export interface ImportResult {
  siteId: string;
  dryRun: boolean;
  total: number;
  valid: number;
  created: number;
  skipped: number;
  errors: ImportError[];
}

export interface PortView {
  id: number;
  ifIndex: number;
  ifName: string | null;
  ifDescr: string | null;
  adminStatus: string | null;
  operStatus: string | null;
  speedMbps: number | null;
  monitorLog: boolean;
  monitorAlarm: boolean;
  monitorTraffic: boolean;
  updatedAt: number | null;
}

export interface DevicePortsView {
  deviceId: string;
  haRole: string | null;
  directlyCollected: boolean;
  items: PortView[];
}

export interface MetricPoint {
  at: number;
  value: number | null;
}

export interface MetricSeriesView {
  deviceId: string;
  metric: string;
  portId: number;
  from: number;
  to: number;
  step: number | null;
  points: MetricPoint[];
}

export interface TopologyNodeView {
  deviceId: string;
  name: string;
  mgmtIp: string;
  category: string;
  vendor: string | null;
  model: string | null;
  haGroupId: string | null;
  haRole: string | null;
  lastStatus: string | null;
  x: number;
  y: number;
  layer: number;
  style: string | null;
  positioned: boolean;
}

export interface TopologyLinkView {
  id: string;
  siteId: string;
  srcDeviceId: string;
  srcPort: string | null;
  dstDeviceId: string;
  dstPort: string | null;
  discoverMethod: string | null;
  status: string | null;
  createdAt: number | null;
  updatedAt: number | null;
}

/** 创建手工连线请求体（POST /api/v1/topology/links）。 */
export interface TopologyLinkCreateRequest {
  siteId: string;
  srcDeviceId: string;
  srcPort: string | null;
  dstDeviceId: string;
  dstPort: string | null;
}

/** 更新连线请求体（PUT /api/v1/topology/links/{id}）：端口传 null 表示保持原值、传空串表示清空。 */
export interface TopologyLinkUpdateRequest {
  srcPort?: string | null;
  dstPort?: string | null;
  status?: string;
}

export interface AreaView {
  id: string;
  siteId: string;
  parentId: string | null;
  name: string;
  sort: number;
  meta: string | null;
}

export interface TopologyView {
  siteId: string;
  generatedAt: number;
  nodes: TopologyNodeView[];
  links: TopologyLinkView[];
  areas: AreaView[];
}

export interface AlarmEvent {
  id: string;
  siteId: string;
  deviceId: string | null;
  haGroupId: string | null;
  ruleId: string | null;
  type: string;
  level: string;
  state: string;
  title: string;
  firstAt: number;
  lastAt: number;
  recoveredAt: number | null;
  ackedBy: string | null;
  ackedAt: number | null;
  ackedNote: string | null;
  clearedAt: number | null;
  suppressed: boolean;
  count: number;
  dedupKey: string | null;
}

export interface AuditEntry {
  id: number;
  siteId: string | null;
  userId: string | null;
  action: string;
  objectType: string | null;
  objectId: string | null;
  before: string | null;
  after: string | null;
  ip: string | null;
  traceId: string | null;
  at: number;
}

export interface AuditRecordView {
  items: AuditEntry[];
  count: number;
  limit: number;
  offset: number;
}

export interface TokenView {
  id: string;
  name: string;
  scopes: string[];
  qpsLimit: number;
  expiresAt: number | null;
  revokedAt: number | null;
  lastUsedAt: number | null;
  createdAt: number;
  createdBy: string | null;
}

export interface CreatedTokenView {
  id: string;
  name: string;
  token: string;
  scopes: string[];
  qpsLimit: number;
  expiresAt: number | null;
  createdAt: number;
}

export interface EnrollTokenView {
  id: string;
  siteId: string;
  token: string;
  expiresAt: number;
}

export interface PingResult {
  target: string;
  resolvedIp: string | null;
  sent: number;
  received: number;
  lossPercent: number;
  rttMinMs: number | null;
  rttAvgMs: number | null;
  rttMaxMs: number | null;
  reachable: boolean;
  executor: string;
  durationMs: number;
}

export interface PortCheckResult {
  target: string;
  port: number;
  open: boolean;
  latencyMs: number | null;
  error: string | null;
  executor: string;
}

export interface HealthView {
  version: string;
  db: string;
  collectorsOnline: number;
  collectorsTotal: number;
  activeSlots: Record<string, string>;
  serverTime: number;
}

export interface WsEvent {
  topic: string;
  siteId: string | null;
  at: number;
  payload: Record<string, unknown>;
}
