// 拓扑布局与区域树辅助函数（纯函数，便于测试）：
// - 已定位节点使用后端保存的坐标；未定位节点按名称排序后自动网格排布。
// - 区域树按 parentId 组装，设备数按区域子树（含后代区域）统计。

import type { AreaView, DeviceView, TopologyNodeView } from '../../shared/api/types';

export const NODE_WIDTH = 148;
export const NODE_HEIGHT = 56;
export const GRID_GAP_X = 36;
export const GRID_GAP_Y = 36;
export const GRID_ORIGIN_X = 60;
export const GRID_ORIGIN_Y = 80;
export const GRID_COLS = 5;

export interface PositionedNode extends TopologyNodeView {
  px: number;
  py: number;
}

export interface Bounds {
  minX: number;
  minY: number;
  maxX: number;
  maxY: number;
}

/** 计算节点布局位置：已定位的用 (x, y)，未定位的按名称排序后落入网格。 */
export function layoutNodes(nodes: TopologyNodeView[]): PositionedNode[] {
  const result: PositionedNode[] = [];
  const unpositioned: TopologyNodeView[] = [];
  for (const node of nodes) {
    if (node.positioned) {
      result.push({ ...node, px: node.x, py: node.y });
    } else {
      unpositioned.push(node);
    }
  }
  const sorted = [...unpositioned].sort((a, b) => a.name.localeCompare(b.name, 'zh-CN') || a.deviceId.localeCompare(b.deviceId));
  sorted.forEach((node, index) => {
    const col = index % GRID_COLS;
    const row = Math.floor(index / GRID_COLS);
    result.push({
      ...node,
      px: GRID_ORIGIN_X + col * (NODE_WIDTH + GRID_GAP_X),
      py: GRID_ORIGIN_Y + row * (NODE_HEIGHT + GRID_GAP_Y),
    });
  });
  return result;
}

/** 节点集合的外接矩形（含节点宽高）；空集合返回 null。 */
export function layoutBounds(nodes: PositionedNode[]): Bounds | null {
  if (nodes.length === 0) {
    return null;
  }
  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  for (const n of nodes) {
    minX = Math.min(minX, n.px);
    minY = Math.min(minY, n.py);
    maxX = Math.max(maxX, n.px + NODE_WIDTH);
    maxY = Math.max(maxY, n.py + NODE_HEIGHT);
  }
  return { minX, minY, maxX, maxY };
}

export interface ViewTransform {
  x: number;
  y: number;
  k: number;
}

/** 计算“适应窗口”的平移与缩放：内容居中，缩放范围 [0.2, 1.2]。 */
export function computeFit(bounds: Bounds | null, width: number, height: number, padding = 40): ViewTransform {
  if (!bounds) {
    return { x: 0, y: 0, k: 1 };
  }
  const bw = Math.max(1, bounds.maxX - bounds.minX);
  const bh = Math.max(1, bounds.maxY - bounds.minY);
  const usableW = Math.max(100, width - padding * 2);
  const usableH = Math.max(100, height - padding * 2);
  const k = Math.min(1.2, Math.max(0.2, Math.min(usableW / bw, usableH / bh)));
  const x = (width - bw * k) / 2 - bounds.minX * k;
  const y = (height - bh * k) / 2 - bounds.minY * k;
  return { x, y, k };
}

export interface AreaTreeNode {
  area: AreaView;
  children: AreaTreeNode[];
}

/** 把扁平区域列表组装为树（父节点缺失时按根节点处理）。 */
export function buildAreaTree(areas: AreaView[]): AreaTreeNode[] {
  const map = new Map<string, AreaTreeNode>();
  for (const area of areas) {
    map.set(area.id, { area, children: [] });
  }
  const roots: AreaTreeNode[] = [];
  for (const node of map.values()) {
    const parent = node.area.parentId ? map.get(node.area.parentId) : undefined;
    if (parent) {
      parent.children.push(node);
    } else {
      roots.push(node);
    }
  }
  const sortTree = (list: AreaTreeNode[]) => {
    list.sort((a, b) => a.area.sort - b.area.sort || a.area.name.localeCompare(b.area.name, 'zh-CN') || a.area.id.localeCompare(b.area.id));
    list.forEach((n) => sortTree(n.children));
  };
  sortTree(roots);
  return roots;
}

/** 某区域及其全部后代区域的 ID 集合。 */
export function descendantAreaIds(areaId: string, areas: AreaView[]): Set<string> {
  const result = new Set<string>([areaId]);
  let changed = true;
  while (changed) {
    changed = false;
    for (const area of areas) {
      if (area.parentId && result.has(area.parentId) && !result.has(area.id)) {
        result.add(area.id);
        changed = true;
      }
    }
  }
  return result;
}

/** 某区域子树（含后代区域）内的设备 ID 集合。 */
export function deviceIdsInArea(areaId: string, areas: AreaView[], devices: DeviceView[]): Set<string> {
  const areaIds = descendantAreaIds(areaId, areas);
  const result = new Set<string>();
  for (const device of devices) {
    if (device.areaId && areaIds.has(device.areaId)) {
      result.add(device.id);
    }
  }
  return result;
}

/** 未归属任何区域的设备 ID 集合。 */
export function unassignedDeviceIds(devices: DeviceView[]): Set<string> {
  return new Set(devices.filter((d) => !d.areaId).map((d) => d.id));
}
