// 拓扑画布（SVG，M0 最小实现，见 08 §3.1）：
// - 设备节点：图标色条 + 名称 + 管理地址 + 状态点；悬停显示关键信息，单击打开设备抽屉，双击进入设备详情。
// - 连线：实线（已确认 / 手工）、虚线（候选）；可选显示端口标签；单击连线可选中（用于编辑 / 删除手工连线）。
// - 连线模式：开启后单击节点依次选择源设备与目的设备（不打开设备抽屉），已选源设备高亮。
// - 区域：半透明底框；折叠后收拢为计数徽标。
// - 缩放：滚轮缩放、拖拽平移、工具栏“适应窗口 / 100% / 端口标签 / 图例”。

import { useCallback, useEffect, useMemo, useRef, useState, type PointerEvent as ReactPointerEvent } from 'react';
import { Button, Typography } from 'antd';
import type { AreaView, DeviceView, TopologyLinkView, TopologyView } from '../../shared/api/types';
import { CHART_COLORS, deviceStatusMeta, haRoleMeta, SEMANTIC_COLORS } from '../../shared/utils/status';
import {
  computeFit,
  layoutBounds,
  layoutNodes,
  NODE_HEIGHT,
  NODE_WIDTH,
  type PositionedNode,
  type ViewTransform,
} from './layout';

export interface CollapsedAreaBadge {
  areaId: string;
  name: string;
  count: number;
  x: number;
  y: number;
}

export interface TopologyCanvasProps {
  topology: TopologyView;
  devicesById: Map<string, DeviceView>;
  /** 可见设备集合；null 表示全部可见。 */
  visibleDeviceIds: Set<string> | null;
  collapsedBadges?: CollapsedAreaBadge[];
  selectedDeviceId: string | null;
  showPorts: boolean;
  onSelect: (deviceId: string) => void;
  onOpenDetail: (deviceId: string) => void;
  onTogglePorts: () => void;
  onExpandArea?: (areaId: string) => void;
  /** 连线模式：开启后单击节点用于选择连线两端，而不是选中设备。 */
  linkMode?: boolean;
  /** 连线模式下已选中的源设备。 */
  linkSourceId?: string | null;
  /** 连线模式下单击节点时回调（选择端点）。 */
  onPickLinkNode?: (deviceId: string) => void;
  /** 当前选中的连线（高亮显示）。 */
  selectedLinkId?: string | null;
  /** 单击连线时回调；未提供时连线不可点击。 */
  onSelectLink?: (link: TopologyLinkView) => void;
}

export function isCandidateLink(link: TopologyLinkView): boolean {
  const status = (link.status ?? '').toLowerCase();
  const method = (link.discoverMethod ?? '').toLowerCase();
  return status === 'candidate' || status === 'pending' || status === 'suggested' || method === 'candidate';
}

export function linkPortLabel(link: TopologyLinkView): string {
  const src = link.srcPort ?? '';
  const dst = link.dstPort ?? '';
  if (!src && !dst) {
    return '';
  }
  return `${src || '?'} ↔ ${dst || '?'}`;
}

function truncate(text: string, max: number): string {
  return text.length > max ? `${text.slice(0, max - 1)}…` : text;
}

interface AreaBox {
  id: string;
  name: string;
  color: string;
  x: number;
  y: number;
  width: number;
  height: number;
}

function buildAreaBoxes(nodes: PositionedNode[], devicesById: Map<string, DeviceView>, areas: AreaView[]): AreaBox[] {
  const areaIndex = new Map(areas.map((a, i) => [a.id, i]));
  const groups = new Map<string, PositionedNode[]>();
  for (const node of nodes) {
    const areaId = devicesById.get(node.deviceId)?.areaId;
    if (!areaId) {
      continue;
    }
    const list = groups.get(areaId) ?? [];
    list.push(node);
    groups.set(areaId, list);
  }
  const boxes: AreaBox[] = [];
  for (const [areaId, list] of groups.entries()) {
    const bounds = layoutBounds(list);
    if (!bounds) {
      continue;
    }
    const area = areas.find((a) => a.id === areaId);
    const index = areaIndex.get(areaId) ?? boxes.length;
    boxes.push({
      id: areaId,
      name: area?.name ?? areaId,
      color: CHART_COLORS[index % CHART_COLORS.length],
      x: bounds.minX - 16,
      y: bounds.minY - 28,
      width: bounds.maxX - bounds.minX + 32,
      height: bounds.maxY - bounds.minY + 44,
    });
  }
  return boxes;
}

const MIN_SCALE = 0.2;
const MAX_SCALE = 4;

export function TopologyCanvas({
  topology,
  devicesById,
  visibleDeviceIds,
  collapsedBadges = [],
  selectedDeviceId,
  showPorts,
  onSelect,
  onOpenDetail,
  onTogglePorts,
  onExpandArea,
  linkMode = false,
  linkSourceId = null,
  onPickLinkNode,
  selectedLinkId = null,
  onSelectLink,
}: TopologyCanvasProps) {
  const wrapRef = useRef<HTMLDivElement | null>(null);
  const [view, setView] = useState<ViewTransform>({ x: 0, y: 0, k: 1 });
  const dragRef = useRef<{ pointerId: number; startX: number; startY: number; originX: number; originY: number; moved: boolean } | null>(null);

  const allNodes = useMemo(() => layoutNodes(topology.nodes), [topology.nodes]);
  const nodes = useMemo(
    () => (visibleDeviceIds ? allNodes.filter((n) => visibleDeviceIds.has(n.deviceId)) : allNodes),
    [allNodes, visibleDeviceIds],
  );
  const nodeMap = useMemo(() => new Map(nodes.map((n) => [n.deviceId, n])), [nodes]);
  const links = useMemo(
    () => topology.links.filter((l) => nodeMap.has(l.srcDeviceId) && nodeMap.has(l.dstDeviceId)),
    [topology.links, nodeMap],
  );
  const areaBoxes = useMemo(() => buildAreaBoxes(nodes, devicesById, topology.areas), [nodes, devicesById, topology.areas]);

  const containerSize = useCallback(() => {
    const el = wrapRef.current;
    return { width: el && el.clientWidth > 0 ? el.clientWidth : 1000, height: el && el.clientHeight > 0 ? el.clientHeight : 600 };
  }, []);

  const fit = useCallback(() => {
    const { width, height } = containerSize();
    const extra = collapsedBadges.map((b) => ({
      deviceId: `badge-${b.areaId}`,
      name: b.name,
      mgmtIp: '',
      category: '',
      vendor: null,
      model: null,
      haGroupId: null,
      haRole: null,
      lastStatus: null,
      x: b.x,
      y: b.y,
      layer: 0,
      style: null,
      positioned: true,
      px: b.x,
      py: b.y,
    }));
    setView(computeFit(layoutBounds([...nodes, ...extra]), width, height));
  }, [collapsedBadges, containerSize, nodes]);

  // 首次进入或站点切换时适应窗口
  const fittedSiteRef = useRef<string | null>(null);
  useEffect(() => {
    if (fittedSiteRef.current !== topology.siteId) {
      fittedSiteRef.current = topology.siteId;
      fit();
    }
  }, [topology.siteId, fit]);

  const zoomTo100 = useCallback(() => {
    const { width, height } = containerSize();
    const bounds = layoutBounds(nodes);
    if (!bounds) {
      setView({ x: 0, y: 0, k: 1 });
      return;
    }
    setView({
      x: (width - (bounds.maxX - bounds.minX)) / 2 - bounds.minX,
      y: (height - (bounds.maxY - bounds.minY)) / 2 - bounds.minY,
      k: 1,
    });
  }, [containerSize, nodes]);

  // 滚轮缩放（需要 passive: false 才能阻止页面滚动）
  useEffect(() => {
    const el = wrapRef.current;
    if (!el) {
      return;
    }
    const onWheel = (event: WheelEvent) => {
      event.preventDefault();
      const rect = el.getBoundingClientRect();
      const mx = event.clientX - rect.left;
      const my = event.clientY - rect.top;
      const factor = event.deltaY < 0 ? 1.1 : 1 / 1.1;
      setView((v) => {
        const k = Math.min(MAX_SCALE, Math.max(MIN_SCALE, v.k * factor));
        const ratio = k / v.k;
        return { x: mx - (mx - v.x) * ratio, y: my - (my - v.y) * ratio, k };
      });
    };
    el.addEventListener('wheel', onWheel, { passive: false });
    return () => el.removeEventListener('wheel', onWheel);
  }, []);

  const onPointerDown = (event: ReactPointerEvent<SVGSVGElement>) => {
    if (event.button !== 0) {
      return;
    }
    dragRef.current = {
      pointerId: event.pointerId,
      startX: event.clientX,
      startY: event.clientY,
      originX: view.x,
      originY: view.y,
      moved: false,
    };
    event.currentTarget.setPointerCapture?.(event.pointerId);
  };

  const onPointerMove = (event: ReactPointerEvent<SVGSVGElement>) => {
    const drag = dragRef.current;
    if (!drag || drag.pointerId !== event.pointerId) {
      return;
    }
    const dx = event.clientX - drag.startX;
    const dy = event.clientY - drag.startY;
    if (Math.abs(dx) > 3 || Math.abs(dy) > 3) {
      drag.moved = true;
    }
    if (drag.moved) {
      setView((v) => ({ ...v, x: drag.originX + dx, y: drag.originY + dy }));
    }
  };

  const onPointerUp = (event: ReactPointerEvent<SVGSVGElement>) => {
    if (dragRef.current?.pointerId === event.pointerId) {
      dragRef.current = null;
    }
  };

  return (
    <div className="topology-canvas-wrap" ref={wrapRef}>
      <div className="topology-toolbar">
        <Button size="small" onClick={fit}>
          适应窗口
        </Button>
        <Button size="small" onClick={zoomTo100}>
          100%
        </Button>
        <Button size="small" type={showPorts ? 'primary' : 'default'} onClick={onTogglePorts}>
          端口标签
        </Button>
        <Typography.Text type="secondary" style={{ alignSelf: 'center' }}>
          {Math.round(view.k * 100)}%
        </Typography.Text>
      </div>

      <svg
        className="topology-svg"
        data-testid="topology-svg"
        role="img"
        aria-label="拓扑画布"
        onPointerDown={onPointerDown}
        onPointerMove={onPointerMove}
        onPointerUp={onPointerUp}
        onPointerCancel={onPointerUp}
      >
        <g transform={`translate(${view.x},${view.y}) scale(${view.k})`}>
          {areaBoxes.map((box) => (
            <g key={box.id} data-testid="topology-area">
              <rect
                x={box.x}
                y={box.y}
                width={box.width}
                height={box.height}
                rx={8}
                fill={`${box.color}0d`}
                stroke={box.color}
                strokeOpacity={0.5}
                strokeDasharray="4 4"
              />
              <text x={box.x + 10} y={box.y + 18} fontSize={12} fill={box.color} fontWeight={600}>
                {box.name}
              </text>
            </g>
          ))}

          {collapsedBadges.map((badge) => (
            <g
              key={`badge-${badge.areaId}`}
              data-testid="collapsed-area-badge"
              transform={`translate(${badge.x},${badge.y})`}
              style={{ cursor: onExpandArea ? 'pointer' : 'default' }}
              onClick={() => onExpandArea?.(badge.areaId)}
            >
              <rect width={NODE_WIDTH} height={NODE_HEIGHT} rx={8} fill="#fff" stroke="#1565C0" strokeDasharray="4 4" />
              <text x={12} y={23} className="topology-node-name">
                {truncate(badge.name, 10)}（{badge.count} 台）
              </text>
              <text x={12} y={42} className="topology-node-ip">
                已收起，点击展开
              </text>
            </g>
          ))}

          {links.map((link) => {
            const src = nodeMap.get(link.srcDeviceId);
            const dst = nodeMap.get(link.dstDeviceId);
            if (!src || !dst) {
              return null;
            }
            const x1 = src.px + NODE_WIDTH / 2;
            const y1 = src.py + NODE_HEIGHT / 2;
            const x2 = dst.px + NODE_WIDTH / 2;
            const y2 = dst.py + NODE_HEIGHT / 2;
            const candidate = isCandidateLink(link);
            const label = linkPortLabel(link);
            const selectedLink = link.id === selectedLinkId;
            return (
              <g
                key={link.id}
                data-testid="topology-link"
                data-candidate={candidate ? 'true' : 'false'}
                data-selected={selectedLink ? 'true' : 'false'}
                style={{ cursor: onSelectLink ? 'pointer' : 'default' }}
                onClick={
                  onSelectLink
                    ? (e) => {
                        e.stopPropagation();
                        onSelectLink(link);
                      }
                    : undefined
                }
                onPointerDown={(e) => e.stopPropagation()}
              >
                <line
                  x1={x1}
                  y1={y1}
                  x2={x2}
                  y2={y2}
                  stroke={selectedLink ? '#1565C0' : '#90a4ae'}
                  strokeWidth={selectedLink ? 2.5 : 1.5}
                  strokeDasharray={candidate ? '6 4' : undefined}
                />
                {onSelectLink && (
                  // 透明加宽命中线：细连线也能稳定点中
                  <line x1={x1} y1={y1} x2={x2} y2={y2} stroke="transparent" strokeWidth={12} data-testid="topology-link-hit" />
                )}
                {showPorts && label && (
                  <text x={(x1 + x2) / 2} y={(y1 + y2) / 2 - 6} fontSize={11} fill="#546e7a" textAnchor="middle">
                    {label}
                  </text>
                )}
              </g>
            );
          })}

          {nodes.map((node) => {
            const status = deviceStatusMeta(node.lastStatus);
            const ha = haRoleMeta(node.haRole);
            const selected = node.deviceId === selectedDeviceId;
            const picking = linkMode && !!onPickLinkNode;
            const isLinkSource = picking && node.deviceId === linkSourceId;
            const vendorModel = [node.vendor, node.model].filter(Boolean).join(' ');
            const activate = () => {
              if (picking) {
                onPickLinkNode?.(node.deviceId);
              } else {
                onSelect(node.deviceId);
              }
            };
            return (
              <g
                key={node.deviceId}
                data-testid="topology-node"
                data-device-id={node.deviceId}
                data-link-source={isLinkSource ? 'true' : 'false'}
                className="topology-node"
                transform={`translate(${node.px},${node.py})`}
                role="button"
                tabIndex={0}
                style={picking ? { cursor: 'crosshair' } : undefined}
                aria-label={`${node.name} ${status.label}`}
                onClick={activate}
                onDoubleClick={() => {
                  if (!picking) {
                    onOpenDetail(node.deviceId);
                  }
                }}
                onPointerDown={(e) => e.stopPropagation()}
                onKeyDown={(e) => {
                  if (e.key === 'Enter' || e.key === ' ') {
                    e.preventDefault();
                    activate();
                  }
                }}
              >
                <title>
                  {`${node.name}（${node.mgmtIp}）${vendorModel ? ` · ${vendorModel}` : ''} · ${status.label}${ha ? ` · ${ha.label}` : ''}`}
                </title>
                <rect
                  width={NODE_WIDTH}
                  height={NODE_HEIGHT}
                  rx={6}
                  fill="#fff"
                  stroke={isLinkSource ? '#fa8c16' : selected ? '#1565C0' : '#d9d9d9'}
                  strokeWidth={isLinkSource || selected ? 2 : 1}
                />
                <rect width={4} height={NODE_HEIGHT} rx={2} fill={status.color} />
                <circle cx={NODE_WIDTH - 14} cy={14} r={5} fill={status.color} />
                <text x={12} y={22} className="topology-node-name">
                  {truncate(node.name, 15)}
                </text>
                <text x={12} y={41} className="topology-node-ip">
                  {truncate(`${node.mgmtIp}${ha ? ` · ${ha.label}` : ''}`, 21)}
                </text>
              </g>
            );
          })}
        </g>
      </svg>

      <div className="topology-legend" aria-label="图例">
        <span className="status-badge">
          <span className="status-dot" style={{ background: SEMANTIC_COLORS.ok }} />
          在线
        </span>
        <span className="status-badge">
          <span className="status-dot" style={{ background: SEMANTIC_COLORS.offline }} />
          离线 / 未知
        </span>
        <span className="status-badge">── 实线：已确认</span>
        <span className="status-badge">- - 虚线：候选</span>
      </div>
    </div>
  );
}
