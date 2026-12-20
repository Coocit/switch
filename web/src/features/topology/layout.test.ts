import { describe, expect, it } from 'vitest';
import type { AreaView, DeviceView, TopologyNodeView } from '../../shared/api/types';
import {
  buildAreaTree,
  computeFit,
  descendantAreaIds,
  deviceIdsInArea,
  GRID_COLS,
  GRID_GAP_X,
  GRID_ORIGIN_X,
  layoutBounds,
  layoutNodes,
  NODE_WIDTH,
  unassignedDeviceIds,
} from './layout';

function node(partial: Partial<TopologyNodeView> & { deviceId: string; name: string }): TopologyNodeView {
  return {
    mgmtIp: '10.0.0.1',
    category: 'network',
    vendor: null,
    model: null,
    haGroupId: null,
    haRole: null,
    lastStatus: 'online',
    x: 0,
    y: 0,
    layer: 0,
    style: null,
    positioned: false,
    ...partial,
  };
}

function device(id: string, areaId: string | null): DeviceView {
  return {
    id,
    siteId: 's1',
    name: id,
    mgmtIp: '10.0.0.1',
    category: 'network',
    vendor: null,
    model: null,
    profileCode: null,
    profileVersion: null,
    effectiveProfile: null,
    snmpVersion: null,
    credentialRef: null,
    credentialConfigured: false,
    areaId,
    groupId: null,
    haGroupId: null,
    haRole: null,
    critical: false,
    enabled: true,
    lastSeenAt: null,
    lastStatus: null,
    createdAt: 0,
    updatedAt: null,
  };
}

function area(id: string, parentId: string | null, sort = 0): AreaView {
  return { id, siteId: 's1', parentId, name: id, sort, meta: null };
}

describe('拓扑布局', () => {
  it('已定位节点使用保存坐标，未定位节点按名称排序后网格排布', () => {
    const nodes = [
      node({ deviceId: 'd1', name: 'B-SW', positioned: true, x: 300, y: 200 }),
      node({ deviceId: 'd2', name: 'A-SW' }),
      node({ deviceId: 'd3', name: 'C-SW' }),
    ];
    const laid = layoutNodes(nodes);
    expect(laid).toHaveLength(3);
    const byId = new Map(laid.map((n) => [n.deviceId, n]));
    expect(byId.get('d1')).toMatchObject({ px: 300, py: 200 });
    expect(byId.get('d2')).toMatchObject({ px: GRID_ORIGIN_X, py: 80 });
    expect(byId.get('d3')).toMatchObject({ px: GRID_ORIGIN_X + NODE_WIDTH + GRID_GAP_X, py: 80 });
  });

  it('未定位节点超过一行时换行', () => {
    const nodes = Array.from({ length: GRID_COLS + 1 }, (_, i) => node({ deviceId: `d${i}`, name: `N${String(i).padStart(2, '0')}` }));
    const laid = layoutNodes(nodes);
    const first = laid.find((n) => n.deviceId === 'd0');
    const last = laid.find((n) => n.deviceId === `d${GRID_COLS}`);
    expect(first?.py).toBe(80);
    expect(last?.py).toBe(80 + 56 + 36);
    expect(last?.px).toBe(GRID_ORIGIN_X);
  });

  it('外接矩形与适应窗口计算', () => {
    const bounds = layoutBounds(layoutNodes([node({ deviceId: 'd1', name: 'A', positioned: true, x: 100, y: 50 })]));
    expect(bounds).toEqual({ minX: 100, minY: 50, maxX: 100 + NODE_WIDTH, maxY: 50 + 56 });
    expect(layoutBounds([])).toBeNull();

    const view = computeFit({ minX: 0, minY: 0, maxX: 200, maxY: 100 }, 1000, 600, 40);
    expect(view.k).toBe(1.2); // 受上限 1.2 约束
    // 内容居中：200 * 1.2 = 240 → x = (1000 - 240) / 2
    expect(view.x).toBeCloseTo(380, 5);
    expect(view.y).toBeCloseTo((600 - 120) / 2, 5);

    const tiny = computeFit({ minX: 0, minY: 0, maxX: 5000, maxY: 3000 }, 500, 400, 40);
    expect(tiny.k).toBeCloseTo(0.2, 5); // 受下限 0.2 约束
    expect(computeFit(null, 800, 600)).toEqual({ x: 0, y: 0, k: 1 });
  });

  it('区域树按 parentId 组装并按 sort / 名称排序', () => {
    const tree = buildAreaTree([area('core', null, 2), area('agg', 'core', 1), area('access', 'core', 0), area('trade', null, 1), area('orphan', 'missing', 0)]);
    expect(tree.map((n) => n.area.id)).toEqual(['orphan', 'trade', 'core']);
    const core = tree.find((n) => n.area.id === 'core');
    expect(core?.children.map((c) => c.area.id)).toEqual(['access', 'agg']);
  });

  it('区域子树包含后代区域，设备统计按子树汇总', () => {
    const areas = [area('core', null), area('agg', 'core'), area('access', 'agg')];
    expect([...descendantAreaIds('core', areas)].sort()).toEqual(['access', 'agg', 'core']);
    const devices = [device('d1', 'core'), device('d2', 'agg'), device('d3', 'access'), device('d4', null)];
    expect([...deviceIdsInArea('core', areas, devices)].sort()).toEqual(['d1', 'd2', 'd3']);
    expect([...deviceIdsInArea('agg', areas, devices)].sort()).toEqual(['d2', 'd3']);
    expect([...unassignedDeviceIds(devices)]).toEqual(['d4']);
  });
});
