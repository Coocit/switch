// 批量导入设备（08 §3.2）：三步 —— 粘贴清单 → 预检结果 → 确认导入。

import { useMemo, useState } from 'react';
import { Alert, App as AntdApp, Button, Input, Modal, Select, Space, Steps, Table, Typography } from 'antd';
import { api, describeError } from '../../shared/api/http';
import type { ImportError, ImportItem, ImportResult } from '../../shared/api/types';
import { useSite } from '../../app/SiteContext';
import { parseImportText } from './importParse';

const PLACEHOLDER = `# 每行一台设备：管理地址,名称,类别,厂商,型号,Profile
10.0.0.1,Core-SW1,network,huawei,S5735-L48T4X
10.0.0.2,Agg-SW1,network,h3c,S6520X`;

export interface ImportModalProps {
  open: boolean;
  siteId: string | null;
  onCancel: () => void;
  onImported: () => void;
}

export function ImportModal({ open, siteId, onCancel, onImported }: ImportModalProps) {
  const { sites } = useSite();
  const { message } = AntdApp.useApp();
  const [step, setStep] = useState(0);
  const [targetSiteId, setTargetSiteId] = useState<string | null>(siteId);
  const [text, setText] = useState('');
  const [loading, setLoading] = useState(false);
  const [result, setResult] = useState<ImportResult | null>(null);
  const [error, setError] = useState<{ message: string; traceId: string | null } | null>(null);

  const parsed = useMemo(() => parseImportText(text), [text]);
  const effectiveSiteId = targetSiteId ?? siteId ?? sites[0]?.id ?? null;

  const reset = () => {
    setStep(0);
    setText('');
    setResult(null);
    setError(null);
  };

  const close = () => {
    reset();
    onCancel();
  };

  const runImport = async (dryRun: boolean) => {
    if (!effectiveSiteId) {
      setError({ message: '请先选择站点', traceId: null });
      return;
    }
    setLoading(true);
    setError(null);
    try {
      const items: ImportItem[] = parsed.items;
      const res = await api.post<ImportResult>('/api/v1/devices/import', { siteId: effectiveSiteId, dryRun, items });
      setResult(res);
      if (dryRun) {
        setStep(1);
      } else {
        setStep(2);
        message.success(`导入完成：新建 ${res.created} 台，跳过 ${res.skipped} 台`);
        onImported();
      }
    } catch (e) {
      const info = describeError(e);
      setError({ message: info.message, traceId: info.traceId });
    } finally {
      setLoading(false);
    }
  };

  const errorColumns = [
    { title: '序号', dataIndex: 'index', width: 70 },
    { title: '管理地址', dataIndex: 'mgmtIp', width: 130 },
    { title: '错误码', dataIndex: 'code', width: 100 },
    { title: '原因', dataIndex: 'message' },
  ];

  return (
    <Modal
      open={open}
      title="批量导入设备"
      onCancel={close}
      width={720}
      destroyOnHidden
      footer={
        step === 0 ? (
          <Space>
            <Button onClick={close}>取消</Button>
            <Button
              type="primary"
              disabled={parsed.items.length === 0 || parsed.errors.length > 0}
              loading={loading}
              onClick={() => void runImport(true)}
            >
              下一步：预检
            </Button>
          </Space>
        ) : step === 1 ? (
          <Space>
            <Button onClick={() => setStep(0)}>上一步</Button>
            <Button type="primary" loading={loading} disabled={(result?.valid ?? 0) === 0} onClick={() => void runImport(false)}>
              确认导入
            </Button>
          </Space>
        ) : (
          <Button type="primary" onClick={close}>
            关闭
          </Button>
        )
      }
    >
      <Steps
        size="small"
        current={step}
        items={[{ title: '粘贴清单' }, { title: '预检结果' }, { title: '完成导入' }]}
        style={{ marginBottom: 16 }}
      />
      {error && (
        <Alert
          style={{ marginBottom: 12 }}
          type="error"
          showIcon
          message={error.message}
          description={error.traceId ? `追踪号：${error.traceId}` : undefined}
        />
      )}

      {step === 0 && (
        <Space direction="vertical" size={8} style={{ width: '100%' }}>
          <Select
            aria-label="导入目标站点"
            style={{ width: 240 }}
            placeholder="选择站点"
            value={effectiveSiteId ?? undefined}
            options={sites.map((s) => ({ value: s.id, label: s.name }))}
            onChange={(value) => setTargetSiteId(value)}
          />
          <Input.TextArea
            aria-label="设备清单"
            rows={9}
            value={text}
            onChange={(e) => setText(e.target.value)}
            placeholder={PLACEHOLDER}
          />
          <Typography.Text type="secondary">
            已解析 {parsed.items.length} 台设备
            {parsed.errors.length > 0 ? `，${parsed.errors.length} 行有误` : ''}；凭据引用与 HA 组可在导入后于设备编辑中补充。
          </Typography.Text>
          {parsed.errors.length > 0 && (
            <Alert
              type="warning"
              showIcon
              message="以下行无法解析，请修正后再预检"
              description={
                <ul style={{ margin: 0, paddingLeft: 18 }}>
                  {parsed.errors.slice(0, 5).map((e) => (
                    <li key={e.line}>
                      第 {e.line} 行：{e.message}
                    </li>
                  ))}
                </ul>
              }
            />
          )}
        </Space>
      )}

      {step >= 1 && result && (
        <Space direction="vertical" size={12} style={{ width: '100%' }}>
          <Alert
            type={result.errors.length > 0 ? 'warning' : 'success'}
            showIcon
            message={`${result.dryRun ? '预检' : '导入'}结果：共 ${result.total} 条，有效 ${result.valid} 条，新建 ${result.created} 条，跳过 ${result.skipped} 条，错误 ${result.errors.length} 条`}
          />
          {result.errors.length > 0 && (
            <Table<ImportError>
              size="small"
              rowKey={(r) => `${r.index}-${r.code}`}
              dataSource={result.errors}
              columns={errorColumns}
              pagination={{ pageSize: 5, size: 'small', showSizeChanger: false }}
            />
          )}
        </Space>
      )}
    </Modal>
  );
}
