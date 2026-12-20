// 状态语义映射（见 08 UI/UX 设计说明 §4.1 色彩语义与“状态双编码”：颜色 + 文字同时表达）。

export interface StatusMeta {
  label: string;
  color: string;
}

/** 语义色（08 §4.1）。 */
export const SEMANTIC_COLORS = {
  ok: '#2E7D32',
  alarm: '#C62828',
  warning: '#ED6C02',
  offline: '#757575',
  maintenance: '#1565C0',
} as const;

/** 图表固定 8 色循环（08 §4.2）。 */
export const CHART_COLORS = ['#1565C0', '#2E7D32', '#ED6C02', '#C62828', '#6A1B9A', '#00838F', '#AD1457', '#4E342E'];

export function deviceStatusMeta(status: string | null | undefined): StatusMeta {
  switch ((status ?? '').toLowerCase()) {
    case 'online':
      return { label: '在线', color: SEMANTIC_COLORS.ok };
    case 'offline':
      return { label: '离线', color: SEMANTIC_COLORS.offline };
    case 'maintenance':
      return { label: '维护', color: SEMANTIC_COLORS.maintenance };
    default:
      return { label: '未知', color: SEMANTIC_COLORS.offline };
  }
}

export function alarmLevelMeta(level: string | null | undefined): StatusMeta {
  switch ((level ?? '').toUpperCase()) {
    case 'P1':
      return { label: 'P1 严重', color: SEMANTIC_COLORS.alarm };
    case 'P2':
      return { label: 'P2 重要', color: SEMANTIC_COLORS.warning };
    case 'P3':
      return { label: 'P3 次要', color: SEMANTIC_COLORS.maintenance };
    case 'P4':
      return { label: 'P4 提示', color: SEMANTIC_COLORS.offline };
    default:
      return { label: level ?? '未知', color: SEMANTIC_COLORS.offline };
  }
}

export function alarmStateMeta(state: string | null | undefined): StatusMeta {
  switch ((state ?? '').toLowerCase()) {
    case 'pending':
      return { label: '待触发', color: SEMANTIC_COLORS.warning };
    case 'active':
      return { label: '活跃', color: SEMANTIC_COLORS.alarm };
    case 'acked':
      return { label: '已确认', color: SEMANTIC_COLORS.maintenance };
    case 'recovered':
      return { label: '已恢复', color: SEMANTIC_COLORS.ok };
    case 'cleared':
      return { label: '已清除', color: SEMANTIC_COLORS.offline };
    default:
      return { label: state ?? '未知', color: SEMANTIC_COLORS.offline };
  }
}

export interface SlotMeta extends StatusMeta {
  protectedSlot: boolean;
}

export function slotMeta(slot: string | null | undefined): SlotMeta {
  switch ((slot ?? '').toUpperCase()) {
    case 'TRADING':
      return { label: '交易保护中', color: SEMANTIC_COLORS.maintenance, protectedSlot: true };
    case 'POST_CLOSE':
      return { label: '盘后恢复', color: SEMANTIC_COLORS.warning, protectedSlot: false };
    case 'STANDARD':
      return { label: '标准', color: SEMANTIC_COLORS.ok, protectedSlot: false };
    case 'NIGHT':
      return { label: '夜间', color: '#6A1B9A', protectedSlot: false };
    default:
      return { label: slot ?? '未知', color: SEMANTIC_COLORS.offline, protectedSlot: false };
  }
}

export function accessModeMeta(mode: string | null | undefined): StatusMeta {
  switch (mode) {
    case 'ssh_tunnel':
      return { label: 'SSH 隧道', color: '#6A1B9A' };
    case 'direct':
      return { label: 'direct', color: SEMANTIC_COLORS.maintenance };
    default:
      return { label: mode ?? '未知', color: SEMANTIC_COLORS.offline };
  }
}

export function categoryMeta(category: string | null | undefined): StatusMeta {
  switch (category) {
    case 'network':
      return { label: '网络设备', color: SEMANTIC_COLORS.maintenance };
    case 'host':
      return { label: '主机', color: SEMANTIC_COLORS.ok };
    case 'ap':
      return { label: '无线 AP', color: '#00838F' };
    case 'aux':
      return { label: '辅助设备', color: SEMANTIC_COLORS.offline };
    default:
      return { label: category ?? '未知', color: SEMANTIC_COLORS.offline };
  }
}

export function haRoleMeta(role: string | null | undefined): StatusMeta | null {
  switch (role) {
    case 'primary':
      return { label: 'HA 主', color: SEMANTIC_COLORS.ok };
    case 'secondary':
      return { label: 'HA 备', color: SEMANTIC_COLORS.warning };
    default:
      return null;
  }
}

export function collectorStatusMeta(status: string | null | undefined): StatusMeta {
  switch ((status ?? '').toLowerCase()) {
    case 'online':
      return { label: '在线', color: SEMANTIC_COLORS.ok };
    case 'offline':
      return { label: '离线', color: SEMANTIC_COLORS.offline };
    default:
      return { label: '未知', color: SEMANTIC_COLORS.offline };
  }
}

/** 隧道运行状态（与 platform-core 的 TunnelState 一致）：颜色 + 文字双编码。 */
export function tunnelStateMeta(state: string | null | undefined): StatusMeta {
  switch ((state ?? '').toUpperCase()) {
    case 'HEALTHY':
      return { label: '隧道正常', color: SEMANTIC_COLORS.ok };
    case 'CONNECTING':
      return { label: '隧道连接中', color: SEMANTIC_COLORS.maintenance };
    case 'DEGRADED':
      return { label: '隧道同步异常', color: SEMANTIC_COLORS.warning };
    case 'DOWN':
      return { label: '隧道已断开', color: SEMANTIC_COLORS.alarm };
    case 'CONFIG_ERROR':
      return { label: '隧道配置错误', color: SEMANTIC_COLORS.alarm };
    case 'DISABLED':
      return { label: '隧道已停用', color: SEMANTIC_COLORS.offline };
    default:
      return { label: state ? `隧道 ${state}` : '隧道状态未知', color: SEMANTIC_COLORS.offline };
  }
}

/** 权限点中文名（用于令牌 scopes 选择与 403 说明）。 */
export const PERMISSION_LABELS: Record<string, string> = {
  'device:read': '设备查看',
  'device:write': '设备管理',
  'topology:read': '拓扑查看',
  'topology:design': '拓扑设计',
  'alarm:read': '告警查看',
  'alarm:handle': '告警处置',
  'tools:use': '网络工具',
  'site:manage': '站点管理',
  'user:manage': '用户管理',
  'token:manage': '令牌管理',
  'setting:manage': '系统设置',
  'audit:read': '审计查看',
};

export function permissionLabel(permission: string): string {
  const label = PERMISSION_LABELS[permission];
  return label ? `${label}（${permission}）` : permission;
}
