// 系统设置 · 令牌（08 §3.4）：列表（名称、权限范围、QPS、到期、最近使用）、创建（明文只显示一次）、吊销（二次确认）。

import { useEffect, useState } from 'react';
import {
  Alert,
  App as AntdApp,
  Button,
  DatePicker,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import { PlusOutlined } from '@ant-design/icons';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, describeError } from '../../shared/api/http';
import type { CreatedTokenView, PageResult, TokenView } from '../../shared/api/types';
import { SecretOnceModal } from '../../shared/components/SecretOnceModal';
import { formatDateTime } from '../../shared/utils/format';
import { PERMISSION_LABELS } from '../../shared/utils/status';

const DEFAULT_SCOPES = ['device:read', 'topology:read', 'alarm:read'];

interface TokenFormValues {
  name: string;
  scopes: string[];
  qpsLimit: number;
  expiresAt?: { valueOf(): number } | null;
}

/** 纯函数：令牌表单 → POST /api/v1/tokens 请求体。 */
export function buildTokenRequest(values: TokenFormValues): Record<string, unknown> {
  return {
    name: values.name.trim(),
    scopes: values.scopes && values.scopes.length > 0 ? values.scopes : DEFAULT_SCOPES,
    qpsLimit: values.qpsLimit,
    expiresAt: values.expiresAt ? values.expiresAt.valueOf() : null,
  };
}

export function tokenStatusMeta(token: TokenView, now: number = Date.now()): { label: string; color: string } {
  if (token.revokedAt) {
    return { label: '已吊销', color: 'default' };
  }
  if (token.expiresAt !== null && token.expiresAt <= now) {
    return { label: '已过期', color: 'orange' };
  }
  return { label: '有效', color: 'green' };
}

export function TokensPage() {
  const queryClient = useQueryClient();
  const { message, modal } = AntdApp.useApp();
  const [form] = Form.useForm<TokenFormValues>();
  const [createOpen, setCreateOpen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [createError, setCreateError] = useState<{ message: string; traceId: string | null } | null>(null);
  const [created, setCreated] = useState<CreatedTokenView | null>(null);

  const tokensQuery = useQuery({
    queryKey: ['tokens'],
    queryFn: () => api.get<PageResult<TokenView>>('/api/v1/tokens', { page: 1, size: 200 }),
  });

  useEffect(() => {
    if (createOpen) {
      setCreateError(null);
      form.resetFields();
      form.setFieldsValue({ scopes: DEFAULT_SCOPES, qpsLimit: 10, expiresAt: null });
    }
  }, [createOpen, form]);

  const createToken = async (values: TokenFormValues) => {
    setSaving(true);
    setCreateError(null);
    try {
      const result = await api.post<CreatedTokenView>('/api/v1/tokens', buildTokenRequest(values));
      setCreateOpen(false);
      setCreated(result);
      void queryClient.invalidateQueries({ queryKey: ['tokens'] });
    } catch (e) {
      const info = describeError(e);
      setCreateError({ message: info.message, traceId: info.traceId });
    } finally {
      setSaving(false);
    }
  };

  const revoke = (token: TokenView) => {
    modal.confirm({
      title: `吊销令牌：${token.name}`,
      content: '吊销后使用该令牌的调用方将立即收到 401，且无法恢复。此操作不可撤销，是否继续？',
      okText: '确认吊销',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          await api.del<TokenView>(`/api/v1/tokens/${token.id}`);
          message.success('令牌已吊销');
          void queryClient.invalidateQueries({ queryKey: ['tokens'] });
        } catch (e) {
          const info = describeError(e);
          message.error(`${info.message}${info.traceId ? `（追踪号：${info.traceId}）` : ''}`);
        }
      },
    });
  };

  const columns = [
    { title: '名称', dataIndex: 'name' },
    { title: 'ID', dataIndex: 'id', width: 160 },
    {
      title: '权限范围',
      dataIndex: 'scopes',
      render: (scopes: string[]) => (
        <Space size={4} wrap>
          {scopes.map((s) => (
            <Tag key={s}>{PERMISSION_LABELS[s] ?? s}</Tag>
          ))}
        </Space>
      ),
    },
    { title: 'QPS 上限', dataIndex: 'qpsLimit', width: 90 },
    {
      title: '到期时间',
      dataIndex: 'expiresAt',
      width: 160,
      render: (v: number | null) => (v ? formatDateTime(v) : '永不过期'),
    },
    {
      title: '最近使用',
      dataIndex: 'lastUsedAt',
      width: 160,
      render: (v: number | null) => (v ? formatDateTime(v) : '从未使用'),
    },
    {
      title: '状态',
      key: 'status',
      width: 90,
      render: (_: unknown, r: TokenView) => {
        const meta = tokenStatusMeta(r);
        return <Tag color={meta.color}>{meta.label}</Tag>;
      },
    },
    {
      title: '操作',
      key: 'actions',
      width: 90,
      render: (_: unknown, r: TokenView) =>
        r.revokedAt ? (
          <Typography.Text type="secondary">—</Typography.Text>
        ) : (
          <Button type="link" size="small" danger onClick={() => revoke(r)}>
            吊销
          </Button>
        ),
    },
  ];

  const errorInfo = tokensQuery.error ? describeError(tokensQuery.error) : null;

  return (
    <div className="page-card">
      <div className="page-toolbar">
        <Typography.Text strong>对外 API 令牌</Typography.Text>
        <span style={{ flex: 1 }} />
        <Button
          type="primary"
          icon={<PlusOutlined />}
          onClick={() => setCreateOpen(true)}
        >
          创建令牌
        </Button>
      </div>
      <Alert
        type="info"
        showIcon
        style={{ marginBottom: 12 }}
        message="令牌明文只在创建时显示一次，平台仅保存 SHA-256 摘要；请勿将令牌写入日志或明文配置文件。"
      />
      {errorInfo && (
        <Alert
          type="error"
          showIcon
          style={{ marginBottom: 12 }}
          message={`加载令牌失败：${errorInfo.message}`}
          description={errorInfo.traceId ? `追踪号：${errorInfo.traceId}` : undefined}
        />
      )}
      <Table<TokenView>
        size="small"
        rowKey="id"
        loading={tokensQuery.isLoading}
        dataSource={tokensQuery.data?.items ?? []}
        columns={columns}
        pagination={{ pageSize: 20, showSizeChanger: false }}
        locale={{ emptyText: '暂无令牌' }}
        scroll={{ x: 1000 }}
      />

      <Modal
        open={createOpen}
        title="创建令牌"
        onCancel={() => setCreateOpen(false)}
        onOk={() => form.submit()}
        confirmLoading={saving}
        okText="创建"
        cancelText="取消"
        width={520}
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
        <Form<TokenFormValues> form={form} layout="vertical" requiredMark={false} onFinish={(values) => void createToken(values)}>
          <Form.Item name="name" label="名称" rules={[{ required: true, message: '请输入令牌名称' }, { max: 100, message: '最多 100 个字符' }]}>
            <Input placeholder="例如：监控对接-Prometheus" />
          </Form.Item>
          <Form.Item name="scopes" label="权限范围" extra="不选择时默认只读权限（设备查看、拓扑查看、告警查看）。">
            <Select
              mode="multiple"
              allowClear
              options={Object.entries(PERMISSION_LABELS).map(([value, label]) => ({ value, label: `${label}（${value}）` }))}
            />
          </Form.Item>
          <Space size={12} wrap>
            <Form.Item name="qpsLimit" label="QPS 上限" rules={[{ required: true, message: '请输入 QPS 上限' }]}>
              <InputNumber min={1} max={10000} />
            </Form.Item>
            <Form.Item name="expiresAt" label="到期时间（可选）">
              <DatePicker showTime />
            </Form.Item>
          </Space>
        </Form>
      </Modal>

      <SecretOnceModal
        open={!!created}
        title="令牌已创建（明文仅显示一次）"
        secret={created?.token ?? null}
        warning="请立即复制并妥善保存该令牌；关闭后平台无法再次显示明文，只能重新创建。"
        extra={
          created ? (
            <Tooltip title="使用 Authorization: Bearer <令牌> 调用 /api/v1 接口">
              <Typography.Text type="secondary">
                {created.name} · QPS {created.qpsLimit} · 权限 {created.scopes.length} 项
              </Typography.Text>
            </Tooltip>
          ) : undefined
        }
        onClose={() => setCreated(null)}
      />
    </div>
  );
}
