// 区域树：列出区域层级与设备数量；点击区域筛选画布，可折叠 / 展开（折叠后画布上收拢为计数徽标）。

import { Button, Empty, Typography } from 'antd';
import { DownOutlined, RightOutlined } from '@ant-design/icons';
import type { AreaView, DeviceView } from '../../shared/api/types';
import { buildAreaTree, deviceIdsInArea, unassignedDeviceIds, type AreaTreeNode } from './layout';

export interface AreaTreeProps {
  areas: AreaView[];
  devices: DeviceView[];
  selectedAreaId: string | null;
  collapsedIds: Set<string>;
  onSelect: (areaId: string | null) => void;
  onToggleCollapse: (areaId: string) => void;
}

export function AreaTree({ areas, devices, selectedAreaId, collapsedIds, onSelect, onToggleCollapse }: AreaTreeProps) {
  const tree = buildAreaTree(areas);
  const total = devices.length;
  const unassigned = unassignedDeviceIds(devices).size;

  const renderNode = (node: AreaTreeNode, depth: number) => {
    const collapsed = collapsedIds.has(node.area.id);
    const count = deviceIdsInArea(node.area.id, areas, devices).size;
    return (
      <div key={node.area.id}>
        <div
          className={`area-tree-item${selectedAreaId === node.area.id ? ' selected' : ''}`}
          style={{ paddingLeft: 4 + depth * 14 }}
          onClick={() => onSelect(node.area.id)}
          data-testid={`area-${node.area.id}`}
        >
          {node.children.length > 0 ? (
            <Button
              type="text"
              size="small"
              style={{ width: 18, height: 18, minWidth: 18, padding: 0 }}
              icon={collapsed ? <RightOutlined /> : <DownOutlined />}
              aria-label={`${collapsed ? '展开' : '收起'}区域 ${node.area.name}`}
              onClick={(e) => {
                e.stopPropagation();
                onToggleCollapse(node.area.id);
              }}
            />
          ) : (
            <span style={{ display: 'inline-block', width: 18 }} />
          )}
          <span>{node.area.name}</span>
          <span className="area-tree-count">{count}</span>
        </div>
        {!collapsed && node.children.map((child) => renderNode(child, depth + 1))}
      </div>
    );
  };

  return (
    <div className="topology-area-tree" aria-label="区域树">
      <Typography.Text strong style={{ display: 'block', padding: '4px 4px 8px' }}>
        区域
      </Typography.Text>
      {areas.length === 0 ? (
        <Empty description="暂无区域" image={Empty.PRESENTED_IMAGE_SIMPLE} />
      ) : (
        <>
          <div
            className={`area-tree-item${selectedAreaId === null ? ' selected' : ''}`}
            onClick={() => onSelect(null)}
            data-testid="area-all"
          >
            <span style={{ display: 'inline-block', width: 18 }} />
            <span>全部设备</span>
            <span className="area-tree-count">{total}</span>
          </div>
          {tree.map((node) => renderNode(node, 0))}
          {unassigned > 0 && (
            <div className="area-tree-item" style={{ color: '#757575', cursor: 'default' }}>
              <span style={{ display: 'inline-block', width: 18 }} />
              <span>未分区</span>
              <span className="area-tree-count">{unassigned}</span>
            </div>
          )}
        </>
      )}
    </div>
  );
}
