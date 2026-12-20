// 设备新增 / 编辑弹窗：校验凭据引用格式（不接受明文），编辑时凭据引用留空表示不修改。

import { useEffect, useState } from 'react';
import { Alert, App as AntdApp, Form, Input, Modal, Select, Space, Switch } from 'antd';
import { api, describeError } from '../../shared/api/http';
import type { DeviceRequest, DeviceView } from '../../shared/api/types';
import { useSite } from '../../app/SiteContext';

export interface DeviceFormValues {
  siteId?: string;
  name: string;
  mgmtIp: string;
  category: string;
  vendor?: string;
  model?: string;
  profileCode?: string;
  snmpVersion?: string;
  credentialRef?: string;
  haRole?: string;
  critical?: boolean;
  enabled?: boolean;
}

/** 纯函数：把表单值转换为接口请求体。编辑模式下凭据引用留空则不提交（保持原值）。 */
export function buildDeviceRequest(values: DeviceFormValues, mode: 'create' | 'edit'): DeviceRequest {
  const payload: DeviceRequest = {
    name: values.name.trim(),
    mgmtIp: values.mgmtIp.trim(),
    category: values.category,
    vendor: values.vendor?.trim() || null,
    model: values.model?.trim() || null,
    profileCode: values.profileCode?.trim() || null,
    snmpVersion: values.snmpVersion || null,
    haRole: values.haRole || null,
    critical: !!values.critical,
    enabled: values.enabled !== false,
  };
  const ref = values.credentialRef?.trim();
  if (mode === 'create') {
    payload.siteId = values.siteId;
    payload.credentialRef = ref || null;
  } else if (ref) {
    payload.credentialRef = ref;
  }
  return payload;
}

const CATEGORY_OPTIONS = [
  { value: 'network', label: '网络设备' },
  { value: 'host', label: '主机' },
  { value: 'ap', label: '无线 AP' },
  { value: 'aux', label: '辅助设备' },
];

const SNMP_OPTIONS = [
  { value: 'v2c', label: 'v2c' },
  { value: 'v1', label: 'v1' },
  { value: 'v3', label: 'v3' },
];

const HA_ROLE_OPTIONS = [
  { value: 'primary', label: 'HA 主（primary）' },
  { value: 'secondary', label: 'HA 备（secondary）' },
  { value: 'unknown', label: '未知（unknown）' },
];

export interface DeviceFormModalProps {
  open: boolean;
  mode: 'create' | 'edit';
  device?: DeviceView | null;
  defaultSiteId?: string | null;
  onCancel: () => void;
  onSaved: () => void;
}

export function DeviceFormModal({ open, mode, device, defaultSiteId, onCancel, onSaved }: DeviceFormModalProps) {
  const [form] = Form.useForm<DeviceFormValues>();
  const { sites, selectedSiteId } = useSite();
  const { message } = AntdApp.useApp();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<{ message: string; traceId: string | null } | null>(null);

  useEffect(() => {
    if (!open) {
      return;
    }
    setError(null);
    if (mode === 'edit' && device) {
      form.setFieldsValue({
        siteId: device.siteId,
        name: device.name,
        mgmtIp: device.mgmtIp,
        category: device.category,
        vendor: device.vendor ?? undefined,
        model: device.model ?? undefined,
        profileCode: device.profileCode ?? undefined,
        snmpVersion: device.snmpVersion ?? undefined,
        credentialRef: '',
        haRole: device.haRole ?? undefined,
        critical: device.critical,
        enabled: device.enabled,
      });
    } else {
      form.resetFields();
      form.setFieldsValue({
        siteId: defaultSiteId ?? selectedSiteId ?? sites[0]?.id,
        category: 'network',
        snmpVersion: 'v2c',
        critical: false,
        enabled: true,
      });
    }
  }, [open, mode, device, defaultSiteId, selectedSiteId, sites, form]);

  const submit = async (values: DeviceFormValues) => {
    setSaving(true);
    setError(null);
    try {
      const payload = buildDeviceRequest(values, mode);
      if (mode === 'edit' && device) {
        await api.put<DeviceView>(`/api/v1/devices/${device.id}`, payload);
        message.success('设备已更新');
      } else {
        await api.post<DeviceView>('/api/v1/devices', payload);
        message.success('设备已创建');
      }
      onSaved();
    } catch (e) {
      const info = describeError(e);
      setError({ message: info.message, traceId: info.traceId });
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      open={open}
      title={mode === 'edit' ? `编辑设备：${device?.name ?? ''}` : '新增设备'}
      onCancel={onCancel}
      onOk={() => form.submit()}
      confirmLoading={saving}
      okText={mode === 'edit' ? '保存' : '创建'}
      cancelText="取消"
      width={560}
      destroyOnHidden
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
      <Form<DeviceFormValues> form={form} layout="vertical" onFinish={submit} requiredMark={false}>
        <Form.Item name="siteId" label="所属站点" rules={[{ required: true, message: '请选择站点' }]}>
          <Select
            disabled={mode === 'edit'}
            options={sites.map((s) => ({ value: s.id, label: s.name }))}
            placeholder="选择站点"
          />
        </Form.Item>
        <Form.Item name="name" label="名称" rules={[{ required: true, message: '请输入设备名称' }, { max: 128, message: '最多 128 个字符' }]}>
          <Input placeholder="例如：Core-SW1" />
        </Form.Item>
        <Form.Item
          name="mgmtIp"
          label="管理地址"
          rules={[
            { required: true, message: '请输入管理地址' },
            { pattern: /^[0-9a-fA-F:.]+$/, message: '请输入合法的 IPv4 / IPv6 地址' },
          ]}
        >
          <Input placeholder="例如：10.0.0.1" />
        </Form.Item>
        <Form.Item name="category" label="类别" rules={[{ required: true, message: '请选择类别' }]}>
          <Select options={CATEGORY_OPTIONS} />
        </Form.Item>
        <Form.Item name="vendor" label="厂商">
          <Input placeholder="例如：huawei / h3c / ruijie / cisco / fortinet" />
        </Form.Item>
        <Form.Item name="model" label="型号">
          <Input placeholder="例如：S5735-L48T4X" />
        </Form.Item>
        <Form.Item name="profileCode" label="Profile 编码">
          <Input placeholder="留空则按厂商 / 型号自动匹配" />
        </Form.Item>
        <Form.Item name="snmpVersion" label="SNMP 版本">
          <Select options={SNMP_OPTIONS} />
        </Form.Item>
        <Form.Item
          name="credentialRef"
          label="凭据引用"
          extra={
            mode === 'edit'
              ? '留空表示不修改；只接受 secret://名称 或 cred://名称 形式的引用，不接受明文凭据。'
              : '只接受 secret://名称 或 cred://名称 形式的引用，不接受明文凭据。'
          }
          rules={[{ pattern: /^(secret|cred):\/\/\S+$/, message: '格式应为 secret://名称 或 cred://名称（不接受明文）' }]}
        >
          <Input placeholder="secret://snmp-readonly" />
        </Form.Item>
        <Form.Item name="haRole" label="HA 角色" extra="HA 角色需配合 HA 组使用，未加入 HA 组时请留空。">
          <Select allowClear options={HA_ROLE_OPTIONS} placeholder="无" />
        </Form.Item>
        <Space size={24}>
          <Form.Item name="critical" label="核心设备" valuePropName="checked">
            <Switch />
          </Form.Item>
          <Form.Item name="enabled" label="启用" valuePropName="checked">
            <Switch />
          </Form.Item>
        </Space>
      </Form>
    </Modal>
  );
}
