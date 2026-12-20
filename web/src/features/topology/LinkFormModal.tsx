// 拓扑手工连线弹窗：
// - 新建：在连线模式下依次点选源设备与目的设备后打开，填写可选的两端端口后创建（POST /api/v1/topology/links）；
// - 编辑：点击已有手工连线打开，可修改端口与状态（active / inactive），或删除该连线；
// - 端口名留空表示不填写；编辑时清空端口会提交空串，由后端将其置为 null。

import { useEffect, useState } from 'react';
import { Alert, App as AntdApp, Button, Form, Input, Modal, Popconfirm, Select, Space, Typography } from 'antd';
import { api, describeError } from '../../shared/api/http';
import type { TopologyLinkView } from '../../shared/api/types';
import { buildLinkCreateRequest, buildLinkUpdateRequest, LINK_PORT_MAX_LEN, linkPortError } from './linkHelpers';

export interface LinkFormValues {
  srcPort?: string;
  dstPort?: string;
  status?: string;
}

export interface LinkFormModalProps {
  open: boolean;
  mode: 'create' | 'edit';
  siteId: string;
  srcDeviceId: string;
  srcDeviceName: string;
  dstDeviceId: string;
  dstDeviceName: string;
  /** 编辑模式下的目标连线；新建时为 null。 */
  link?: TopologyLinkView | null;
  onCancel: () => void;
  onSaved: () => void;
}

const STATUS_OPTIONS = [
  { value: 'active', label: '启用（active）' },
  { value: 'inactive', label: '停用（inactive）' },
];

const portRule = {
  validator: (_: unknown, value?: string) => {
    const err = linkPortError(value);
    return err ? Promise.reject(new Error(err)) : Promise.resolve();
  },
};

export function LinkFormModal({
  open,
  mode,
  siteId,
  srcDeviceId,
  srcDeviceName,
  dstDeviceId,
  dstDeviceName,
  link,
  onCancel,
  onSaved,
}: LinkFormModalProps) {
  const [form] = Form.useForm<LinkFormValues>();
  const { message } = AntdApp.useApp();
  const [saving, setSaving] = useState(false);
  const [deleting, setDeleting] = useState(false);
  const [error, setError] = useState<{ message: string; traceId: string | null } | null>(null);
  const editing = mode === 'edit' && !!link;

  useEffect(() => {
    if (!open) {
      return;
    }
    setError(null);
    form.resetFields();
    if (editing && link) {
      form.setFieldsValue({
        srcPort: link.srcPort ?? '',
        dstPort: link.dstPort ?? '',
        status: link.status ?? 'active',
      });
    } else {
      form.setFieldsValue({ srcPort: '', dstPort: '', status: 'active' });
    }
  }, [open, editing, link, form]);

  const submit = async (values: LinkFormValues) => {
    setSaving(true);
    setError(null);
    try {
      if (editing && link) {
        await api.put<TopologyLinkView>(
          `/api/v1/topology/links/${link.id}`,
          buildLinkUpdateRequest(values.srcPort, values.dstPort, values.status ?? 'active'),
        );
        message.success('连线已更新');
      } else {
        await api.post<TopologyLinkView>(
          '/api/v1/topology/links',
          buildLinkCreateRequest(siteId, srcDeviceId, dstDeviceId, values.srcPort, values.dstPort),
        );
        message.success('连线已创建');
      }
      onSaved();
    } catch (e) {
      const info = describeError(e);
      setError({ message: info.message, traceId: info.traceId });
    } finally {
      setSaving(false);
    }
  };

  const remove = async () => {
    if (!link) {
      return;
    }
    setDeleting(true);
    setError(null);
    try {
      await api.del<void>(`/api/v1/topology/links/${link.id}`);
      message.success('连线已删除');
      onSaved();
    } catch (e) {
      const info = describeError(e);
      setError({ message: info.message, traceId: info.traceId });
    } finally {
      setDeleting(false);
    }
  };

  return (
    <Modal
      open={open}
      title={editing ? '编辑连线' : '新增连线'}
      onCancel={onCancel}
      width={520}
      destroyOnHidden
      footer={
        <Space style={{ display: 'flex', justifyContent: 'space-between', width: '100%' }}>
          <span>
            {editing && link && (
              <Popconfirm
                title="确定删除这条连线？"
                description="删除后拓扑画布上的这条连线会消失，不可恢复。"
                okText="删除"
                cancelText="取消"
                okButtonProps={{ danger: true }}
                onConfirm={() => void remove()}
              >
                <Button danger loading={deleting}>
                  删除连线
                </Button>
              </Popconfirm>
            )}
          </span>
          <Space>
            <Button onClick={onCancel}>取消</Button>
            <Button type="primary" loading={saving} onClick={() => form.submit()}>
              {editing ? '保存' : '创建'}
            </Button>
          </Space>
        </Space>
      }
    >
      {error && (
        <Alert
          style={{ marginBottom: 12 }}
          type="error"
          showIcon
          message={error.message}
          description={error.traceId ? `追踪号：${error.traceId}` : undefined}
        />
      )}
      <Typography.Paragraph style={{ marginBottom: 12 }}>
        <Typography.Text strong>{srcDeviceName}</Typography.Text>
        <Typography.Text type="secondary"> → </Typography.Text>
        <Typography.Text strong>{dstDeviceName}</Typography.Text>
      </Typography.Paragraph>
      <Form<LinkFormValues> form={form} layout="vertical" onFinish={submit} requiredMark={false}>
        <Form.Item name="srcPort" label="源设备端口（可选）" rules={[portRule]} extra="例如：GE0/0/1；留空表示不填写。">
          <Input maxLength={LINK_PORT_MAX_LEN} placeholder="源设备端口名" />
        </Form.Item>
        <Form.Item name="dstPort" label="目的设备端口（可选）" rules={[portRule]} extra="例如：GE0/0/24；留空表示不填写。">
          <Input maxLength={LINK_PORT_MAX_LEN} placeholder="目的设备端口名" />
        </Form.Item>
        {editing && (
          <Form.Item name="status" label="连线状态" rules={[{ required: true, message: '请选择连线状态' }]}>
            <Select options={STATUS_OPTIONS} />
          </Form.Item>
        )}
      </Form>
    </Modal>
  );
}
