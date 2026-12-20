// 设备列表页（08 §3.2）：站点 / 类别 / 状态 / 关键字筛选，详情抽屉、新增 / 编辑 / 删除、批量导入。

import { useMemo, useState } from 'react';
import { App as AntdApp, Button, Input, Select, Space, Table, Tooltip, Typography } from 'antd';
import { PlusOutlined, ReloadOutlined, UploadOutlined } from '@ant-design/icons';
import { useSearchParams } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, describeError } from '../../shared/api/http';
import type { DeviceView, PageResult } from '../../shared/api/types';
import { useAuth } from '../../shared/auth/AuthContext';
import { StatusBadge } from '../../shared/components/StatusBadge';
import { formatDateTime, formatRelative } from '../../shared/utils/format';
import { categoryMeta, deviceStatusMeta, haRoleMeta } from '../../shared/utils/status';
import { useSite } from '../../app/SiteContext';
import { DeviceDrawer } from './DeviceDrawer';
import { DeviceFormModal } from './DeviceFormModal';
import { ImportModal } from './ImportModal';

const PAGE_SIZE = 20;

const CATEGORY_FILTERS = [
  { value: 'network', label: '网络设备' },
  { value: 'host', label: '主机' },
  { value: 'ap', label: '无线 AP' },
  { value: 'aux', label: '辅助设备' },
];

const STATUS_FILTERS = [
  { value: 'online', label: '在线' },
  { value: 'offline', label: '离线' },
  { value: 'unknown', label: '未知' },
];

export function DeviceListPage() {
  const { user, hasPermission } = useAuth();
  const { sites, selectedSiteId, selectedSite } = useSite();
  const [searchParams, setSearchParams] = useSearchParams();
  const queryClient = useQueryClient();
  const { message, modal } = AntdApp.useApp();

  const [formOpen, setFormOpen] = useState(false);
  const [formMode, setFormMode] = useState<'create' | 'edit'>('create');
  const [editing, setEditing] = useState<DeviceView | null>(null);
  const [importOpen, setImportOpen] = useState(false);

  const siteFilter = searchParams.get('siteId') ?? selectedSiteId ?? '';
  const category = searchParams.get('category') ?? '';
  const status = searchParams.get('status') ?? '';
  const keyword = searchParams.get('keyword') ?? '';
  const page = Math.max(1, Number(searchParams.get('page') ?? '1') || 1);
  const deviceId = searchParams.get('deviceId');

  const canWrite = hasPermission('device:write');
  const timeZone = sites.find((s) => s.id === (siteFilter || selectedSiteId))?.timezone ?? selectedSite?.timezone ?? 'Asia/Shanghai';

  const updateParams = (patch: Record<string, string | null>) => {
    const next = new URLSearchParams(searchParams);
    Object.entries(patch).forEach(([key, value]) => {
      if (value === null || value === '') {
        next.delete(key);
      } else {
        next.set(key, value);
      }
    });
    setSearchParams(next, { replace: true });
  };

  const devicesQuery = useQuery({
    queryKey: ['devices', siteFilter, category, status, keyword, page],
    queryFn: () =>
      api.get<PageResult<DeviceView>>('/api/v1/devices', {
        siteId: siteFilter || undefined,
        category: category || undefined,
        status: status || undefined,
        keyword: keyword || undefined,
        page,
        size: PAGE_SIZE,
      }),
  });

  const siteName = useMemo(() => new Map(sites.map((s) => [s.id, s.name])), [sites]);
  const errorInfo = devicesQuery.error ? describeError(devicesQuery.error) : null;

  const removeDevice = (device: DeviceView) => {
    modal.confirm({
      title: `删除设备：${device.name}`,
      content: `删除后该设备（${device.mgmtIp}）将停止采集并触发离线判定，历史指标保留。此操作不可撤销，是否继续？`,
      okText: '确认删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          await api.del<void>(`/api/v1/devices/${device.id}`);
          message.success('设备已删除');
          void queryClient.invalidateQueries({ queryKey: ['devices'] });
          void queryClient.invalidateQueries({ queryKey: ['topology'] });
        } catch (e) {
          const info = describeError(e);
          message.error(`${info.message}${info.traceId ? `（追踪号：${info.traceId}）` : ''}`);
        }
      },
    });
  };

  const columns = [
    {
      title: '名称',
      dataIndex: 'name',
      render: (name: string, r: DeviceView) => (
        <Space size={6}>
          <Typography.Link onClick={() => updateParams({ deviceId: r.id })}>{name}</Typography.Link>
          {r.critical && <span title="核心设备">★</span>}
          {r.haRole && (() => {
            const ha = haRoleMeta(r.haRole);
            return ha ? <StatusBadge label={ha.label} color={ha.color} /> : null;
          })()}
        </Space>
      ),
    },
    { title: '管理地址', dataIndex: 'mgmtIp', width: 140 },
    {
      title: '类别',
      dataIndex: 'category',
      width: 100,
      render: (value: string) => categoryMeta(value).label,
    },
    {
      title: '厂商 / 型号',
      key: 'vendorModel',
      render: (_: unknown, r: DeviceView) => [r.vendor, r.model].filter(Boolean).join(' ') || '—',
      ellipsis: true,
    },
    { title: '站点', dataIndex: 'siteId', width: 130, render: (id: string) => siteName.get(id) ?? id },
    {
      title: '状态',
      dataIndex: 'lastStatus',
      width: 90,
      render: (value: string | null) => {
        const meta = deviceStatusMeta(value);
        return <StatusBadge label={meta.label} color={meta.color} />;
      },
    },
    {
      title: '最近采集',
      dataIndex: 'lastSeenAt',
      width: 130,
      render: (value: number | null) =>
        value ? (
          <Tooltip title={formatDateTime(value, timeZone)}>
            <span>{formatRelative(value)}</span>
          </Tooltip>
        ) : (
          '—'
        ),
    },
    {
      title: '操作',
      key: 'actions',
      width: 170,
      render: (_: unknown, r: DeviceView) => (
        <Space size={4}>
          <Button type="link" size="small" onClick={() => updateParams({ deviceId: r.id })}>
            详情
          </Button>
          {canWrite && (
            <Button
              type="link"
              size="small"
              onClick={() => {
                setEditing(r);
                setFormMode('edit');
                setFormOpen(true);
              }}
            >
              编辑
            </Button>
          )}
          {canWrite && (
            <Button type="link" size="small" danger onClick={() => removeDevice(r)}>
              删除
            </Button>
          )}
        </Space>
      ),
    },
  ];

  return (
    <div className="page-card">
      <div className="page-toolbar">
        {user?.allSites && (
          <Select
            aria-label="按站点筛选"
            style={{ width: 160 }}
            value={siteFilter || ''}
            options={[{ value: '', label: '全部站点' }, ...sites.map((s) => ({ value: s.id, label: s.name }))]}
            onChange={(value) => updateParams({ siteId: value || null, page: null })}
          />
        )}
        <Select
          aria-label="按类别筛选"
          style={{ width: 130 }}
          value={category}
          options={[{ value: '', label: '全部类别' }, ...CATEGORY_FILTERS]}
          onChange={(value) => updateParams({ category: value || null, page: null })}
        />
        <Select
          aria-label="按状态筛选"
          style={{ width: 120 }}
          value={status}
          options={[{ value: '', label: '全部状态' }, ...STATUS_FILTERS]}
          onChange={(value) => updateParams({ status: value || null, page: null })}
        />
        <Input.Search
          aria-label="搜索设备"
          placeholder="名称或管理地址"
          allowClear
          style={{ width: 220 }}
          defaultValue={keyword}
          key={keyword}
          onSearch={(value) => updateParams({ keyword: value.trim() || null, page: null })}
        />
        <Button icon={<ReloadOutlined />} onClick={() => void devicesQuery.refetch()}>
          刷新
        </Button>
        <span style={{ flex: 1 }} />
        {canWrite && (
          <Space>
            <Button icon={<UploadOutlined />} onClick={() => setImportOpen(true)}>
              导入设备
            </Button>
            <Button
              type="primary"
              icon={<PlusOutlined />}
              onClick={() => {
                setEditing(null);
                setFormMode('create');
                setFormOpen(true);
              }}
            >
              新增设备
            </Button>
          </Space>
        )}
      </div>

      {errorInfo && (
        <Typography.Paragraph type="danger">
          加载设备失败：{errorInfo.message}
          {errorInfo.traceId ? `（追踪号：${errorInfo.traceId}）` : ''}
        </Typography.Paragraph>
      )}

      <Table<DeviceView>
        size="small"
        rowKey="id"
        loading={devicesQuery.isLoading}
        dataSource={devicesQuery.data?.items ?? []}
        columns={columns}
        pagination={{
          current: page,
          pageSize: PAGE_SIZE,
          total: devicesQuery.data?.total ?? 0,
          showSizeChanger: false,
          showTotal: (total) => `共 ${total} 台`,
          onChange: (nextPage) => updateParams({ page: String(nextPage) }),
        }}
        locale={{ emptyText: canWrite ? '还没有设备，点击右上角“导入设备”或“新增设备”' : '暂无设备' }}
        scroll={{ x: 960 }}
      />

      <DeviceDrawer
        deviceId={deviceId}
        open={!!deviceId}
        timeZone={timeZone}
        onClose={() => updateParams({ deviceId: null })}
      />

      <DeviceFormModal
        open={formOpen}
        mode={formMode}
        device={editing}
        defaultSiteId={siteFilter || selectedSiteId}
        onCancel={() => setFormOpen(false)}
        onSaved={() => {
          setFormOpen(false);
          void queryClient.invalidateQueries({ queryKey: ['devices'] });
          void queryClient.invalidateQueries({ queryKey: ['topology'] });
        }}
      />

      <ImportModal
        open={importOpen}
        siteId={siteFilter || selectedSiteId}
        onCancel={() => setImportOpen(false)}
        onImported={() => {
          void queryClient.invalidateQueries({ queryKey: ['devices'] });
          void queryClient.invalidateQueries({ queryKey: ['topology'] });
        }}
      />
    </div>
  );
}
