// 一次性凭据展示弹窗（令牌明文 / 采集器注册令牌）：明文只显示一次，需勾选“我已保存”后才能关闭。

import { useEffect, useState, type ReactNode } from 'react';
import { Alert, App as AntdApp, Button, Checkbox, Modal, Space } from 'antd';
import { CopyOutlined } from '@ant-design/icons';

export interface SecretOnceModalProps {
  open: boolean;
  title: string;
  secret: string | null;
  warning: string;
  extra?: ReactNode;
  onClose: () => void;
}

export function SecretOnceModal({ open, title, secret, warning, extra, onClose }: SecretOnceModalProps) {
  const { message } = AntdApp.useApp();
  const [saved, setSaved] = useState(false);

  useEffect(() => {
    if (open) {
      setSaved(false);
    }
  }, [open, secret]);

  const copy = async () => {
    if (!secret) {
      return;
    }
    try {
      await navigator.clipboard.writeText(secret);
      message.success('已复制到剪贴板');
    } catch {
      message.error('复制失败，请手动选择并复制');
    }
  };

  return (
    <Modal
      open={open}
      title={title}
      onCancel={saved ? onClose : undefined}
      closable={saved}
      maskClosable={false}
      keyboard={false}
      footer={
        <Button type="primary" disabled={!saved} onClick={onClose}>
          我已保存，关闭
        </Button>
      }
    >
      <Alert type="warning" showIcon message={warning} style={{ marginBottom: 12 }} />
      <code className="token-plaintext" data-testid="secret-plaintext">
        {secret ?? ''}
      </code>
      <Space style={{ marginTop: 12 }} wrap>
        <Button icon={<CopyOutlined />} onClick={() => void copy()}>
          复制
        </Button>
        {extra}
      </Space>
      <div style={{ marginTop: 12 }}>
        <Checkbox checked={saved} onChange={(e) => setSaved(e.target.checked)}>
          我已保存此凭据，关闭后无法再次查看
        </Checkbox>
      </div>
    </Modal>
  );
}
