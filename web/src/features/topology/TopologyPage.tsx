// 拓扑页（默认首页，M0 最小实现，见 08 §3.1）：左侧区域树 + 中间 SVG 画布 + 右侧设备抽屉（Drawer）。
// 设计人员（topology:design）可在画布上手工连线：点击“新增连线”进入连线模式，依次点选源设备与目的设备，
// 在弹窗中填写可选端口后保存；点击已有手工连线可编辑端口 / 状态或删除。按 Esc 取消连线模式。

import { useEffect, useMemo, useState } from 'react';
import { Alert, App as AntdApp, Button, Empty, Space, Spin, Typography } from 'antd';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, describeError } from '../../shared/api/http';
import type { DeviceView, PageResult, TopologyLinkView, TopologyView } from '../../shared/api/types';
import { StatusBadge } from '../../shared/components/StatusBadge';
import { deviceStatusMeta } from '../../shared/utils/status';
import { useAuth } from '../../shared/auth/AuthContext';
import { useSite } from '../../app/SiteContext';
import { DeviceDrawer } from '../device/DeviceDrawer';
import { AreaTree } from './AreaTree';
import { LinkFormModal } from './LinkFormModal';
import { findExistingManualLink, isManualLink } from './linkHelpers';
import { TopologyCanvas, type CollapsedAreaBadge } from './TopologyCanvas';
import { deviceIdsInArea, layoutNodes, NODE_WIDTH } from './layout';

type LinkDialog =
  | { mode: 'create'; srcId: string; dstId: string }
  | { mode: 'edit'; linkId: string };

export function TopologyPage() {
  const { selectedSiteId, selectedSite } = useSite();
  const { hasPermission } = useAuth();
  const canDesign = hasPermission('topology:design');
  const { message } = AntdApp.useApp();
  const queryClient = useQueryClient();
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const [selectedAreaId, setSelectedAreaId] = useState<string | null>(null);
  const [collapsedIds, setCollapsedIds] = useState<Set<string>>(new Set());
  const [showPorts, setShowPorts] = useState(false);
  const [linkMode, setLinkMode] = useState(false);
  const [linkSourceId, setLinkSourceId] = useState<string | null>(null);
  const [linkDialog, setLinkDialog] = useState<LinkDialog | null>(null);
  const [selectedLinkId, setSelectedLinkId] = useState<string | null>(null);

  const selectedDeviceId = searchParams.get('deviceId');

  const topologyQuery = useQuery({
    queryKey: ['topology', selectedSiteId],
    queryFn: () => api.get<TopologyView>('/api/v1/topology', { siteId: selectedSiteId }),
    enabled: !!selectedSiteId,
  });
  const devicesQuery = useQuery({
    queryKey: ['devices', 'all', selectedSiteId],
    queryFn: () => api.get<PageResult<DeviceView>>('/api/v1/devices', { siteId: selectedSiteId, size: 200 }),
    enabled: !!selectedSiteId,
  });

  const topology = topologyQuery.data ?? null;
  const devices = useMemo(() => devicesQuery.data?.items ?? [], [devicesQuery.data]);
  const devicesById = useMemo(() => new Map(devices.map((d) => [d.id, d])), [devices]);
  const areas = topology?.areas ?? [];
  const nodeNameById = useMemo(() => new Map((topology?.nodes ?? []).map((n) => [n.deviceId, n.name])), [topology]);

  // 连线模式下按 Esc 取消（弹窗打开时由弹窗自身处理 Esc）
  useEffect(() => {
    if (!linkMode || linkDialog) {
      return;
    }
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        setLinkMode(false);
        setLinkSourceId(null);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [linkMode, linkDialog]);

  // 站点切换时退出连线模式并清空连线相关状态
  useEffect(() => {
    setLinkMode(false);
    setLinkSourceId(null);
    setLinkDialog(null);
    setSelectedLinkId(null);
  }, [selectedSiteId]);

  const startLinkMode = () => {
    setLinkSourceId(null);
    setSelectedLinkId(null);
    setLinkMode(true);
  };

  const cancelLinkMode = () => {
    setLinkMode(false);
    setLinkSourceId(null);
  };

  /** 连线模式下依次点选源设备与目的设备。 */
  const pickLinkNode = (deviceId: string) => {
    if (!topology) {
      return;
    }
    if (!linkSourceId) {
      setLinkSourceId(deviceId);
      return;
    }
    if (linkSourceId === deviceId) {
      setLinkSourceId(null);
      message.info('已取消源设备选择，请重新点击源设备');
      return;
    }
    const existing = findExistingManualLink(topology.links, linkSourceId, deviceId);
    if (existing) {
      setLinkSourceId(null);
      message.warning('这两台设备之间已存在手工连线，请点击该连线进行编辑或删除');
      return;
    }
    setLinkDialog({ mode: 'create', srcId: linkSourceId, dstId: deviceId });
  };

  /** 点击已有连线：手工连线可编辑 / 删除，其余连线暂只提示。 */
  const selectLink = (link: TopologyLinkView) => {
    if (!isManualLink(link)) {
      message.info('该连线不是手工连线，暂不支持在界面上编辑');
      return;
    }
    setSelectedLinkId(link.id);
    setLinkDialog({ mode: 'edit', linkId: link.id });
  };

  const closeLinkDialog = () => {
    setLinkDialog(null);
    setSelectedLinkId(null);
  };

  const onLinkSaved = () => {
    closeLinkDialog();
    cancelLinkMode();
    void queryClient.invalidateQueries({ queryKey: ['topology'] });
  };

  // 当前连线弹窗对应的两端设备与连线对象
  let dialogSrcId: string | null = null;
  let dialogDstId: string | null = null;
  let dialogLink: TopologyLinkView | null = null;
  if (linkDialog?.mode === 'create') {
    dialogSrcId = linkDialog.srcId;
    dialogDstId = linkDialog.dstId;
  } else if (linkDialog?.mode === 'edit') {
    dialogLink = topology?.links.find((l) => l.id === linkDialog.linkId) ?? null;
    if (dialogLink) {
      dialogSrcId = dialogLink.srcDeviceId;
      dialogDstId = dialogLink.dstDeviceId;
    }
  }

  // 区域筛选 + 折叠区域后的可见设备集合（null 表示全部可见）
  const visibleDeviceIds = useMemo<Set<string> | null>(() => {
    if (!topology) {
      return null;
    }
    const devicesLoaded = devicesQuery.data !== undefined;
    let ids: Set<string> | null = null;
    if (selectedAreaId) {
      ids = devicesLoaded ? deviceIdsInArea(selectedAreaId, areas, devices) : new Set(topology.nodes.map((n) => n.deviceId));
    }
    if (devicesLoaded && collapsedIds.size > 0) {
      const hidden = new Set<string>();
      for (const areaId of collapsedIds) {
        for (const id of deviceIdsInArea(areaId, areas, devices)) {
          hidden.add(id);
        }
      }
      const base = ids ?? new Set(topology.nodes.map((n) => n.deviceId));
      ids = new Set([...base].filter((id) => !hidden.has(id)));
    }
    return ids;
  }, [topology, devicesQuery.data, selectedAreaId, collapsedIds, areas, devices]);

  const collapsedBadges = useMemo<CollapsedAreaBadge[]>(() => {
    if (!topology || collapsedIds.size === 0) {
      return [];
    }
    const positioned = layoutNodes(topology.nodes);
    const positionByDevice = new Map(positioned.map((n) => [n.deviceId, n]));
    const badges: CollapsedAreaBadge[] = [];
    for (const areaId of collapsedIds) {
      const area = areas.find((a) => a.id === areaId);
      if (!area) {
        continue;
      }
      const memberIds = deviceIdsInArea(areaId, areas, devices);
      const memberNodes = topology.nodes.filter((n) => memberIds.has(n.deviceId));
      const first = memberNodes.length > 0 ? positionByDevice.get(memberNodes[0].deviceId) : undefined;
      if (!first) {
        continue;
      }
      badges.push({
        areaId,
        name: area.name,
        count: memberNodes.length,
        x: first.px + NODE_WIDTH + 12,
        y: first.py,
      });
    }
    return badges;
  }, [topology, collapsedIds, areas, devices]);

  const toggleCollapse = (areaId: string) => {
    setCollapsedIds((prev) => {
      const next = new Set(prev);
      if (next.has(areaId)) {
        next.delete(areaId);
      } else {
        next.add(areaId);
      }
      return next;
    });
  };

  const openDevice = (deviceId: string | null) => {
    const next = new URLSearchParams(searchParams);
    if (deviceId) {
      next.set('deviceId', deviceId);
    } else {
      next.delete('deviceId');
    }
    setSearchParams(next, { replace: true });
  };

  const counts = useMemo(() => {
    let online = 0;
    let offline = 0;
    let unknown = 0;
    for (const node of topology?.nodes ?? []) {
      const status = (node.lastStatus ?? '').toLowerCase();
      if (status === 'online') {
        online += 1;
      } else if (status === 'offline') {
        offline += 1;
      } else {
        unknown += 1;
      }
    }
    return { online, offline, unknown };
  }, [topology]);

  if (!selectedSiteId) {
    return (
      <div className="page-card">
        <Alert
          type="info"
          showIcon
          message="请先在顶栏选择具体站点查看拓扑"
          description="拓扑按站点展示；当前为“全部站点”视图。"
        />
      </div>
    );
  }

  if (topologyQuery.isLoading) {
    return (
      <div className="page-center">
        <Spin size="large" />
        <span>正在加载拓扑…</span>
      </div>
    );
  }

  const errorInfo = topologyQuery.error ? describeError(topologyQuery.error) : null;
  if (errorInfo) {
    return (
      <div className="page-card">
        <Alert
          type="error"
          showIcon
          message={`加载拓扑失败：${errorInfo.message}`}
          description={errorInfo.traceId ? `追踪号：${errorInfo.traceId}` : undefined}
          action={
            <Button size="small" onClick={() => void topologyQuery.refetch()}>
              重试
            </Button>
          }
        />
      </div>
    );
  }

  if (!topology || topology.nodes.length === 0) {
    return (
      <div className="page-card">
        <Empty description={`站点“${selectedSite?.name ?? ''}”还没有设备`}>
          <Button type="primary" onClick={() => navigate('/devices')}>
            去设备页新增或导入
          </Button>
        </Empty>
      </div>
    );
  }

  return (
    <div className="topology-page">
      <AreaTree
        areas={areas}
        devices={devices}
        selectedAreaId={selectedAreaId}
        collapsedIds={collapsedIds}
        onSelect={(id) => setSelectedAreaId(id)}
        onToggleCollapse={toggleCollapse}
      />
      <div style={{ flex: 1, minWidth: 0, display: 'flex', flexDirection: 'column', gap: 8 }}>
        <Space size={12} wrap>
          <Typography.Text strong>{selectedSite?.name ?? '拓扑'} · 设备拓扑</Typography.Text>
          <StatusBadge label={`在线 ${counts.online}`} color={deviceStatusMeta('online').color} />
          <StatusBadge label={`离线 ${counts.offline}`} color={deviceStatusMeta('offline').color} />
          <StatusBadge label={`未知 ${counts.unknown}`} color={deviceStatusMeta(null).color} />
          {selectedAreaId && (
            <Button size="small" type="link" onClick={() => setSelectedAreaId(null)}>
              清除区域筛选
            </Button>
          )}
          {canDesign && (
            <Button size="small" type={linkMode ? 'primary' : 'default'} onClick={() => (linkMode ? cancelLinkMode() : startLinkMode())}>
              {linkMode ? '退出连线模式' : '新增连线'}
            </Button>
          )}
          {canDesign && linkMode && (
            <Typography.Text type="secondary">
              {linkSourceId
                ? `源设备：${nodeNameById.get(linkSourceId) ?? linkSourceId}，请点击目的设备（Esc 取消）`
                : '连线模式：请依次点击源设备、目的设备（Esc 取消）'}
            </Typography.Text>
          )}
        </Space>
        <div style={{ flex: 1, minHeight: 0 }}>
          <TopologyCanvas
            topology={topology}
            devicesById={devicesById}
            visibleDeviceIds={visibleDeviceIds}
            collapsedBadges={collapsedBadges}
            selectedDeviceId={selectedDeviceId}
            showPorts={showPorts}
            onSelect={(id) => openDevice(id)}
            onOpenDetail={(id) => navigate(`/devices?siteId=${encodeURIComponent(selectedSiteId)}&deviceId=${encodeURIComponent(id)}`)}
            onTogglePorts={() => setShowPorts((v) => !v)}
            onExpandArea={toggleCollapse}
            linkMode={canDesign && linkMode}
            linkSourceId={linkSourceId}
            onPickLinkNode={canDesign ? pickLinkNode : undefined}
            selectedLinkId={selectedLinkId}
            onSelectLink={canDesign ? selectLink : undefined}
          />
        </div>
      </div>
      <DeviceDrawer
        deviceId={selectedDeviceId}
        open={!!selectedDeviceId}
        timeZone={selectedSite?.timezone}
        onClose={() => openDevice(null)}
      />
      {linkDialog && dialogSrcId && dialogDstId && selectedSiteId && (
        <LinkFormModal
          open
          mode={linkDialog.mode}
          siteId={selectedSiteId}
          srcDeviceId={dialogSrcId}
          srcDeviceName={nodeNameById.get(dialogSrcId) ?? dialogSrcId}
          dstDeviceId={dialogDstId}
          dstDeviceName={nodeNameById.get(dialogDstId) ?? dialogDstId}
          link={dialogLink}
          onCancel={closeLinkDialog}
          onSaved={onLinkSaved}
        />
      )}
    </div>
  );
}
