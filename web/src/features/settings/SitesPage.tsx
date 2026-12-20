// 系统设置 · 站点与采集器（08 §3.4）：站点卡片（接入模式徽标、隧道配置）、采集器状态与队列积压、生成注册令牌、新建站点。

import { useEffect, useState } from 'react';
import {
  Alert,
  App as AntdApp,
  Button,
  Card,
  Col,
  Descriptions,
  Form,
  Input,
  InputNumber,
  Modal,
  Row,
  Select,
  Space,
  Switch,
  Table,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import { PlusOutlined, ReloadOutlined } from '@ant-design/icons';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, describeError } from '../../shared/api/http';
import type { CollectorInfo, EnrollTokenView, PageResult, SiteView } from '../../shared/api/types';
import { useAuth } from '../../shared/auth/AuthContext';
import { StatusBadge } from '../../shared/components/StatusBadge';
import { SecretOnceModal } from '../../shared/components/SecretOnceModal';
import { formatBytes, formatDateTime, formatRelative } from '../../shared/utils/format';
import { accessModeMeta, collectorStatusMeta, SEMANTIC_COLORS } from '../../shared/utils/status';
import { useSite } from '../../app/SiteContext';

/** 隧道配置展示文案（M0 仅保存配置，连接状态由 M0-5 的隧道管理器维护）。 */
export function tunnelSummary(site: SiteView): { label: string; color: string } {
  if (site.accessMode !== 'ssh_tunnel') {
    return { label: '无需隧道（direct 出站）', color: SEMANTIC_COLORS.offline };
  }
  if (!site.tunnel) {
    return { label: '未配置隧道参数', color: SEMANTIC_COLORS.warning };
  }
  if (!site.tunnel.enabled) {
    return { label: '隧道配置已停用', color: SEMANTIC_COLORS.offline };
  }
  return { label: `已配置（${site.tunnel.localBind} → ${site.tunnel.sshHost}:${site.tunnel.sshPort}）`, color: SEMANTIC_COLORS.ok };
}

interface SiteFormValues {
  code: string;
  name: string;
  timezone: string;
  accessMode: 'direct' | 'ssh_tunnel';
  sshHost?: string;
  sshPort?: number;
  sshUser?: string;
  keyRef?: string;
  hostKeyFingerprint?: string;
  localBind?: string;
  remoteForward?: string;
  enabled?: boolean;
}

/** 纯函数：把站点表单值转换为 POST /api/v1/sites 请求体。 */
export function buildSiteRequest(values: SiteFormValues): Record<string, unknown> {
  const payload: Record<string, unknown> = {
    code: values.code.trim(),
    name: values.name.trim(),
    timezone: values.timezone.trim() || 'Asia/Shanghai',
    accessMode: values.accessMode,
  };
  if (values.accessMode === 'ssh_tunnel' && values.sshHost?.trim()) {
    payload.tunnel = {
      direction: 'center_dials',
      sshHost: values.sshHost.trim(),
      sshPort: values.sshPort ?? 22,
      sshUser: values.sshUser?.trim() ?? '',
      keyRef: values.keyRef?.trim() || null,
      hostKeyFingerprint: values.hostKeyFingerprint?.trim() || null,
      localBind: values.localBind?.trim() || '127.0.0.1:18443',
      remoteForward: values.remoteForward?.trim() || '127.0.0.1:8443',
      keepaliveIntervalSec: 30,
      keepaliveCountMax: 3,
      enabled: values.enabled !== false,
    };
  }
  return payload;
}

export function SitesPage() {
  const { hasPermission } = useAuth();
  const { sites, selectedSiteId, selectedSite, setSelectedSiteId, reload: reloadSites } = useSite();
  const queryClient = useQueryClient();
  const { message } = AntdApp.useApp();
  const [createOpen, setCreateOpen] = useState(false);
  const [createSaving, setCreateSaving] = useState(false);
  const [createError, setCreateError] = useState<{ message: string; traceId: string | null } | null>(null);
  const [enrollToken, setEnrollToken] = useState<EnrollTokenView | null>(null);
  const [enrollLoading, setEnrollLoading] = useState(false);
  const [form] = Form.useForm<SiteFormValues>();
  const accessMode = Form.useWatch('accessMode', form);

  const canManage = hasPermission('site:manage');
  const timeZone = selectedSite?.timezone ?? 'Asia/Shanghai';

  const collectorsQuery = useQuery({
    queryKey: ['collectors', selectedSiteId],
    queryFn: () =>
      api.get<PageResult<CollectorInfo>>('/api/v1/collectors', { siteId: selectedSiteId ?? undefined, page: 1, size: 200 }),
  });

  useEffect(() => {
    if (createOpen) {
      setCreateError(null);
      form.resetFields();
      form.setFieldsValue({ timezone: 'Asia/Shanghai', accessMode: 'direct', sshPort: 22, localBind: '127.0.0.1:18443', remoteForward: '127.0.0.1:8443', enabled: true });
    }
  }, [createOpen, form]);

  const createSite = async (values: SiteFormValues) => {
    setCreateSaving(true);
    setCreateError(null);
    try {
      const created = await api.post<SiteView>('/api/v1/sites', buildSiteRequest(values));
      message.success(`站点已创建：${created.name}`);
      setCreateOpen(false);
      reloadSites();
      setSelectedSiteId(created.id);
    } catch (e) {
      const info = describeError(e);
      setCreateError({ message: info.message, traceId: info.traceId });
    } finally {
      setCreateSaving(false);
    }
  };

  const generateEnrollToken = async () => {
    if (!selectedSiteId) {
      message.warning('请先选择站点');
      return;
    }
    setEnrollLoading(true);
    try {
      const token = await api.post<EnrollTokenView>(`/api/v1/sites/${selectedSiteId}/collector-token`, {});
      setEnrollToken(token);
    } catch (e) {
      const info = describeError(e);
      message.error(`${info.message}${info.traceId ? `（追踪号：${info.traceId}）` : ''}`);
    } finally {
      setEnrollLoading(false);
    }
  };

  const collectorColumns = [
    { title: '名称', dataIndex: 'name' },
    { title: '角色', dataIndex: 'role', width: 90, render: (v: string) => (v === 'agent' ? 'Agent' : '采集器') },
    {
      title: '状态',
      dataIndex: 'status',
      width: 90,
      render: (v: string) => {
        const meta = collectorStatusMeta(v);
        return <StatusBadge label={meta.label} color={meta.color} />;
      },
    },
    { title: '版本', dataIndex: 'version', width: 110, render: (v: string | null) => v || '—' },
    {
      title: '最近心跳',
      dataIndex: 'lastHeartbeatAt',
      width: 130,
      render: (v: number | null) =>
        v ? (
          <Tooltip title={formatDateTime(v, timeZone)}>
            <span>{formatRelative(v)}</span>
          </Tooltip>
        ) : (
          '—'
        ),
    },
    {
      title: '队列积压',
      key: 'queue',
      width: 140,
      render: (_: unknown, r: CollectorInfo) => `${r.queueCount} 条 / ${formatBytes(r.queueBytes)}`,
    },
    {
      title: '时钟偏差',
      dataIndex: 'clockSkewMs',
      width: 110,
      render: (v: number | null) => (v === null ? '—' : `${v} ms`),
    },
    { title: '站点', dataIndex: 'siteId', width: 120, render: (v: string) => sites.find((s) => s.id === v)?.name ?? v },
  ];

  return (
    <Space direction="vertical" size={12} style={{ width: '100%' }}>
      <Row gutter={[12, 12]}>
        {sites.map((site) => {
          const mode = accessModeMeta(site.accessMode);
          const tunnel = tunnelSummary(site);
          const selected = site.id === selectedSiteId;
          return (
            <Col key={site.id} xs={24} md={12} xl={8}>
              <Card
                size="small"
                hoverable
                onClick={() => setSelectedSiteId(site.id)}
                style={selected ? { borderColor: '#1565C0' } : undefined}
                title={
                  <Space size={8} wrap>
                    <span>{site.name}</span>
                    <StatusBadge label={mode.label} color={mode.color} />
                  </Space>
                }
                extra={selected ? <Tag color="blue">当前站点</Tag> : null}
              >
                <Descriptions size="small" column={1}>
                  <Descriptions.Item label="编码">{site.code}</Descriptions.Item>
                  <Descriptions.Item label="时区">{site.timezone}</Descriptions.Item>
                  <Descriptions.Item label="隧道">
                    <StatusBadge label={tunnel.label} color={tunnel.color} />
                  </Descriptions.Item>
                </Descriptions>
              </Card>
            </Col>
          );
        })}
      </Row>

      <Card
        size="small"
        title={`采集器${selectedSite ? `（${selectedSite.name}）` : '（全部站点）'}`}
        extra={
          <Space>
            <Button icon={<ReloadOutlined />} size="small" onClick={() => void collectorsQuery.refetch()}>
              刷新
            </Button>
            {canManage && (
              <Button type="primary" size="small" loading={enrollLoading} disabled={!selectedSiteId} onClick={() => void generateEnrollToken()}>
                生成采集器注册令牌
              </Button>
            )}
            {canManage && (
              <Button icon={<PlusOutlined />} size="small" onClick={() => setCreateOpen(true)}>
                新建站点
              </Button>
            )}
          </Space>
        }
      >
        <Typography.Paragraph type="secondary" style={{ marginTop: 0 }}>
          隧道连接状态（已连接 / 重连中 / 中断）由中心隧道管理器维护，将在 M0-5 提供；M0 仅展示隧道配置是否完整。
        </Typography.Paragraph>
        {collectorsQuery.error && (
          <Alert
            type="error"
            showIcon
            style={{ marginBottom: 8 }}
            message={`加载采集器失败：${describeError(collectorsQuery.error).message}`}
          />
        )}
        <Table<CollectorInfo>
          size="small"
          rowKey="id"
          loading={collectorsQuery.isLoading}
          dataSource={collectorsQuery.data?.items ?? []}
          columns={collectorColumns}
          pagination={false}
          locale={{ emptyText: '暂无采集器，请先生成注册令牌并在站点主机上安装采集器' }}
          scroll={{ x: 900 }}
        />
      </Card>

      <Modal
        open={createOpen}
        title="新建站点"
        onCancel={() => setCreateOpen(false)}
        onOk={() => form.submit()}
        confirmLoading={createSaving}
        okText="创建"
        cancelText="取消"
        width={560}
        destroyOnHidden
      >
        {createError && (
          <Alert
            style={{ marginBottom: 12 }}
            type="error"
            showIcon
            message={createError.message}
            description={createError.traceId ? `追踪号：${createError.traceId}` : undefined}
          />
        )}
        <Form<SiteFormValues> form={form} layout="vertical" requiredMark={false} onFinish={(values) => void createSite(values)}>
          <Form.Item name="code" label="站点编码" rules={[{ required: true, message: '请输入站点编码' }, { pattern: /^[A-Za-z0-9_-]+$/, message: '仅允许字母、数字、下划线和连字符' }]}>
            <Input placeholder="例如：SH-IDC-01" />
          </Form.Item>
          <Form.Item name="name" label="站点名称" rules={[{ required: true, message: '请输入站点名称' }]}>
            <Input placeholder="例如：上海自建机房" />
          </Form.Item>
          <Form.Item name="timezone" label="时区" rules={[{ required: true, message: '请输入时区' }]}>
            <Input placeholder="Asia/Shanghai" />
          </Form.Item>
          <Form.Item name="accessMode" label="接入模式" rules={[{ required: true, message: '请选择接入模式' }]}>
            <Select
              options={[
                { value: 'direct', label: 'direct（采集器主动出站到中心）' },
                { value: 'ssh_tunnel', label: 'ssh_tunnel（中心经 SSH 隧道拨入采集器）' },
              ]}
            />
          </Form.Item>
          {accessMode === 'ssh_tunnel' && (
            <>
              <Form.Item name="sshHost" label="隧道入口主机" rules={[{ required: true, message: '请输入隧道入口主机（如 jumpserver-nat01）' }]}>
                <Input placeholder="jumpserver-nat01" />
              </Form.Item>
              <Space size={12} wrap>
                <Form.Item name="sshPort" label="隧道入口端口">
                  <InputNumber min={1} max={65535} />
                </Form.Item>
                <Form.Item name="sshUser" label="SSH 用户" rules={[{ required: true, message: '请输入 SSH 用户' }]}>
                  <Input placeholder="tunnel" />
                </Form.Item>
                <Form.Item name="keyRef" label="私钥引用">
                  <Input placeholder="secret://tunnel-key" />
                </Form.Item>
              </Space>
              <Space size={12} wrap>
                <Form.Item name="localBind" label="本地绑定">
                  <Input placeholder="127.0.0.1:18443" />
                </Form.Item>
                <Form.Item name="remoteForward" label="远端转发目标">
                  <Input placeholder="127.0.0.1:8443" />
                </Form.Item>
              </Space>
              <Form.Item name="hostKeyFingerprint" label="主机指纹">
                <Input placeholder="SHA256:…（固定主机指纹）" />
              </Form.Item>
              <Form.Item name="enabled" label="启用隧道" valuePropName="checked">
                <Switch />
              </Form.Item>
            </>
          )}
        </Form>
      </Modal>

      <SecretOnceModal
        open={!!enrollToken}
        title="采集器注册令牌（仅显示一次）"
        secret={enrollToken?.token ?? null}
        warning="注册令牌用于采集器首次注册（一次性），请立即复制并通过安全渠道交给站点安装人员；关闭后无法再次查看。"
        extra={
          enrollToken ? (
            <Typography.Text type="secondary">有效期至 {formatDateTime(enrollToken.expiresAt, timeZone)}</Typography.Text>
          ) : undefined
        }
        onClose={() => {
          setEnrollToken(null);
          void queryClient.invalidateQueries({ queryKey: ['collectors'] });
        }}
      />
    </Space>
  );
}
