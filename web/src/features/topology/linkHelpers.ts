// 拓扑手工连线辅助函数（纯函数，便于测试）：
// - 识别手工连线、按无向查找两台设备之间已有的手工连线（避免重复创建）；
// - 构造创建 / 更新请求体（端口去首尾空白；创建时空值转 null，更新时空串表示清空）；
// - 端口名长度校验（与后端 Validate.optional(..., 64) 保持一致）。

import type { TopologyLinkCreateRequest, TopologyLinkUpdateRequest, TopologyLinkView } from '../../shared/api/types';

/** 端口名最大长度（与后端连线的 srcPort / dstPort 校验一致）。 */
export const LINK_PORT_MAX_LEN = 64;

/** 是否手工连线（discoverMethod 为 manual，不区分大小写）。 */
export function isManualLink(link: TopologyLinkView): boolean {
  return (link.discoverMethod ?? '').toLowerCase() === 'manual';
}

/** 查找两台设备之间已有的手工连线（不区分源 / 目的方向）；没有则返回 null。 */
export function findExistingManualLink(links: TopologyLinkView[], aId: string, bId: string): TopologyLinkView | null {
  return (
    links.find(
      (link) =>
        isManualLink(link) &&
        ((link.srcDeviceId === aId && link.dstDeviceId === bId) || (link.srcDeviceId === bId && link.dstDeviceId === aId)),
    ) ?? null
  );
}

function normalizePort(port: string | null | undefined): string | null {
  const trimmed = (port ?? '').trim();
  return trimmed === '' ? null : trimmed;
}

/** 构造手工连线创建请求：两端端口去首尾空白，空值转为 null。 */
export function buildLinkCreateRequest(
  siteId: string,
  srcDeviceId: string,
  dstDeviceId: string,
  srcPort?: string | null,
  dstPort?: string | null,
): TopologyLinkCreateRequest {
  return {
    siteId,
    srcDeviceId,
    srcPort: normalizePort(srcPort),
    dstDeviceId,
    dstPort: normalizePort(dstPort),
  };
}

/**
 * 构造连线更新请求：端口去首尾空白，空串保留为 ''（后端将空串视为 null 从而清空端口；
 * 只有不传 / 传 null 才表示保持原值），因此编辑表单总是同时提交两端端口与状态。
 */
export function buildLinkUpdateRequest(
  srcPort: string | null | undefined,
  dstPort: string | null | undefined,
  status: string,
): Required<TopologyLinkUpdateRequest> {
  return {
    srcPort: (srcPort ?? '').trim(),
    dstPort: (dstPort ?? '').trim(),
    status,
  };
}

/** 端口名校验：超过最大长度返回错误文案，否则返回 null。 */
export function linkPortError(port: string | null | undefined): string | null {
  const trimmed = (port ?? '').trim();
  return trimmed.length > LINK_PORT_MAX_LEN ? `端口名长度不能超过 ${LINK_PORT_MAX_LEN} 个字符` : null;
}
