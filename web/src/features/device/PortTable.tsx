// 端口表：端口名、描述、运行状态、速率、监控开关；FortiGate 备机显示“经主设备汇总采集”提示（08 §3.2）。

import { Alert, Space, Table, Tag } from 'antd';
import type { DevicePortsView, PortView } from '../../shared/api/types';
import { StatusBadge } from '../../shared/components/StatusBadge';
import { SEMANTIC_COLORS, type StatusMeta } from '../../shared/utils/status';

/** 端口运行状态映射：后端把 ifOperStatus 的 1/2 转为 up/down。 */
export function portStatusMeta(status: string | null | undefined): StatusMeta {
  const value = (status ?? '').toLowerCase();
  if (value === 'up' || value === '1') {
    return { label: 'up', color: SEMANTIC_COLORS.ok };
  }
  if (value === 'down' || value === '2') {
    return { label: 'down', color: SEMANTIC_COLORS.offline };
  }
  return { label: status || '未知', color: SEMANTIC_COLORS.offline };
}

/** 备机未直采时返回提示文案（08 §3.2：经主设备汇总采集；备机自身接口与传感器未直采）。 */
export function portsHint(view: DevicePortsView | null | undefined): string | null {
  if (!view) {
    return null;
  }
  if (view.haRole === 'secondary' && !view.directlyCollected) {
    return '经主设备汇总采集；备机自身接口与传感器未直采';
  }
  return null;
}

export function PortTable({ view, loading }: { view?: DevicePortsView | null; loading?: boolean }) {
  const hint = portsHint(view);
  const columns = [
    {
      title: '端口',
      dataIndex: 'ifName',
      width: 120,
      render: (_: unknown, r: PortView) => r.ifName || r.ifDescr || `#${r.ifIndex}`,
    },
    { title: '描述', dataIndex: 'ifDescr', ellipsis: true },
    {
      title: '运行状态',
      dataIndex: 'operStatus',
      width: 90,
      render: (value: string | null) => {
        const meta = portStatusMeta(value);
        return <StatusBadge label={meta.label} color={meta.color} />;
      },
    },
    {
      title: '速率',
      dataIndex: 'speedMbps',
      width: 100,
      render: (value: number | null) => (value ? `${value} Mbps` : '—'),
    },
    {
      title: '监控',
      key: 'monitor',
      width: 130,
      render: (_: unknown, r: PortView) => (
        <Space size={4}>
          {r.monitorTraffic && <Tag color="blue">流量</Tag>}
          {r.monitorAlarm && <Tag color="red">告警</Tag>}
          {r.monitorLog && <Tag>日志</Tag>}
        </Space>
      ),
    },
  ];
  return (
    <>
      {hint && <Alert type="warning" showIcon message={hint} style={{ marginBottom: 8 }} />}
      <Table<PortView>
        size="small"
        rowKey="id"
        loading={loading}
        dataSource={view?.items ?? []}
        columns={columns}
        pagination={{ pageSize: 20, size: 'small', showSizeChanger: false }}
        scroll={{ x: 520 }}
        locale={{ emptyText: '暂无端口数据' }}
      />
    </>
  );
}
