// 系统设置 · 密钥管理（需 setting:manage）：列出已保存的 secret://… 引用（仅引用、KEK 版本与更新时间），
// 写入/覆盖密钥内容（保存后明文不再回显），删除需二次确认。密钥用于隧道 SSH 私钥、站点令牌等。

import { useEffect, useState } from 'react';
import {
  Alert,
  App as AntdApp,
  Button,
  Form,
  Input,
  Modal,
  Space,
  Table,
  Tag,
  Typography,
} from 'antd';
import { PlusOutlined, ReloadOutlined } from '@ant-design/icons';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, describeError } from '../../shared/api/http';
import type { SecretInfo } from '../../shared/api/types';
import { formatDateTime } from '../../shared/utils/format';

export interface SecretFormValues {
  ref: string;
  value: string;
}

/** 与后端 SecretStore.REF_PATTERN 一致的引用格式：secret://<键>，键仅允许字母、数字与 . _ / -。 */
const REF_PATTERN = /^secret:\/\/[A-Za-z0-9._/-]{1,200}$/;

/** 纯函数：校验密钥引用并给出错误文案；合法时返回 null。 */
export function validateSecretRef(ref: string | null | undefined): string | null {
  const s = (ref ?? '').trim();
  if (!s) {
    return '请输入密钥引用';
  }
  if (!s.startsWith('secret://')) {
    return '引用必须以 secret:// 开头（不接受明文或其它前缀）';
  }
  if (!REF_PATTERN.test(s)) {
    return '引用只允许字母、数字以及 . _ / -，且长度不超过 208 个字符';
  }
  if (s.includes('..') || s.endsWith('/')) {
    return '引用不能包含 .. 或以 / 结尾';
  }
  return null;
}

/** 纯函数：校验密钥内容；合法时返回 null。上限 16384 个字符（与后端一致）。 */
export function validateSecretValue(value: string | null | undefined): string | null {
  if (!value) {
    return '请输入密钥内容';
  }
  if (value.length > 16 * 1024) {
    return '密钥内容过长（上限 16384 个字符）';
  }
  return null;
}

/** 纯函数：密钥表单 → PUT /api/v1/secrets 请求体（引用去除首尾空白，内容保持原样，避免破坏 PEM 换行）。 */
export function buildSecretRequest(values: SecretFormValues): { ref: string; value: string } {
  return { ref: values.ref.trim(), value: values.value };
}

export function SecretsPage() {
  const queryClient = useQueryClient();
  const { message, modal } = AntdApp.useApp();
  const [form] = Form.useForm<SecretFormValues>();
  const [open, setOpen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<{ message: string; traceId: string | null } | null>(null);

  const secretsQuery = useQuery({
    queryKey: ['secrets'],
    queryFn: () => api.get<SecretInfo[]>('/api/v1/secrets'),
  });

  useEffect(() => {
    if (open) {
      setSaveError(null);
      form.resetFields();
    }
  }, [open, form]);

  const save = async (values: SecretFormValues) => {
    setSaving(true);
    setSaveError(null);
    try {
      const info = await api.put<SecretInfo>('/api/v1/secrets', buildSecretRequest(values));
      message.success(`密钥已保存：${info.ref}（明文不再回显）`);
      setOpen(false);
      void queryClient.invalidateQueries({ queryKey: ['secrets'] });
    } catch (e) {
      const info = describeError(e);
      setSaveError({ message: info.message, traceId: info.traceId });
    } finally {
      setSaving(false);
    }
  };

  const remove = (secret: SecretInfo) => {
    modal.confirm({
      title: `删除密钥：${secret.ref}`,
      content: '删除后引用该密钥的隧道或站点令牌将无法解析，隧道会进入配置错误状态。此操作不可撤销，是否继续？',
      okText: '确认删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          await api.del<null>('/api/v1/secrets', { ref: secret.ref });
          message.success('密钥已删除');
          void queryClient.invalidateQueries({ queryKey: ['secrets'] });
        } catch (e) {
          const info = describeError(e);
          message.error(`${info.message}${info.traceId ? `（追踪号：${info.traceId}）` : ''}`);
        }
      },
    });
  };

  const columns = [
    {
      title: '密钥引用',
      dataIndex: 'ref',
      render: (v: string) => <Typography.Text code>{v}</Typography.Text>,
    },
    {
      title: 'KEK 版本',
      dataIndex: 'kekVersion',
      width: 100,
      render: (v: number) => <Tag>v{v}</Tag>,
    },
    {
      title: '最近更新',
      dataIndex: 'updatedAt',
      width: 180,
      render: (v: number | null) => (v ? formatDateTime(v) : '—'),
    },
    {
      title: '操作',
      key: 'actions',
      width: 90,
      render: (_: unknown, r: SecretInfo) => (
        <Button type="link" size="small" danger onClick={() => remove(r)}>
          删除
        </Button>
      ),
    },
  ];

  const errorInfo = secretsQuery.error ? describeError(secretsQuery.error) : null;

  return (
    <div className="page-card">
      <div className="page-toolbar">
        <Typography.Text strong>密钥管理</Typography.Text>
        <span style={{ flex: 1 }} />
        <Space>
          <Button icon={<ReloadOutlined />} onClick={() => void secretsQuery.refetch()}>
            刷新
          </Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={() => setOpen(true)}>
            写入密钥
          </Button>
        </Space>
      </div>
      <Alert
        type="info"
        showIcon
        style={{ marginBottom: 12 }}
        message="密钥以 AES-256-GCM 加密存储，页面只展示引用与元数据；写入后明文不再回显。站点隧道配置中的“私钥引用”“站点令牌引用”需填写此处保存的 secret://… 引用。"
      />
      {errorInfo && (
        <Alert
          type="error"
          showIcon
          style={{ marginBottom: 12 }}
          message={`加载密钥失败：${errorInfo.message}`}
          description={errorInfo.traceId ? `追踪号：${errorInfo.traceId}` : undefined}
        />
      )}
      <Table<SecretInfo>
        size="small"
        rowKey="ref"
        loading={secretsQuery.isLoading}
        dataSource={secretsQuery.data ?? []}
        columns={columns}
        pagination={{ pageSize: 20, showSizeChanger: false }}
        locale={{ emptyText: '暂无密钥。可先写入隧道 SSH 私钥（secret://tunnels/<站点编码>/key）与站点令牌（secret://tunnels/<站点编码>/site-token）' }}
        scroll={{ x: 700 }}
      />

      <Modal
        open={open}
        title="写入密钥"
        onCancel={() => setOpen(false)}
        onOk={() => form.submit()}
        confirmLoading={saving}
        okText="保存"
        cancelText="取消"
        width={560}
        destroyOnHidden
      >
        {saveError && (
          <Alert
            style={{ marginBottom: 12 }}
            type="error"
            showIcon
            message={saveError.message}
            description={saveError.traceId ? `追踪号：${saveError.traceId}` : undefined}
          />
        )}
        <Form<SecretFormValues> form={form} layout="vertical" requiredMark={false} onFinish={(values) => void save(values)}>
          <Form.Item
            name="ref"
            label="密钥引用"
            extra="同一引用再次写入即覆盖旧值；引用需与站点隧道配置中的 keyRef / siteTokenRef 保持一致。"
            rules={[{ validator: (_, v) => (validateSecretRef(v) ? Promise.reject(new Error(validateSecretRef(v) as string)) : Promise.resolve()) }]}
          >
            <Input placeholder="secret://tunnels/SH-IDC-01/key" autoComplete="off" />
          </Form.Item>
          <Form.Item
            name="value"
            label="密钥内容"
            extra="例如 OpenSSH 或 PEM 格式的 RSA / ECDSA 私钥（不支持带口令的私钥），或站点令牌明文。保存后不再回显。"
            rules={[{ validator: (_, v) => (validateSecretValue(v) ? Promise.reject(new Error(validateSecretValue(v) as string)) : Promise.resolve()) }]}
          >
            <Input.TextArea rows={8} placeholder="-----BEGIN OPENSSH PRIVATE KEY-----" autoComplete="off" spellCheck={false} />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
}
