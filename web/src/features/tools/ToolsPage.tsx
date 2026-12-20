// 网络工具页（M0）：Ping 与端口连通性检查（executor 固定为 center，见 06 接口设计 2.4）。

import { useState } from 'react';
import { Alert, Button, Card, Col, Descriptions, Form, Input, InputNumber, Row, Select, Space, Typography } from 'antd';
import { api, describeError } from '../../shared/api/http';
import type { PingResult, PortCheckResult } from '../../shared/api/types';
import { StatusBadge } from '../../shared/components/StatusBadge';
import { formatNumber } from '../../shared/utils/format';
import { SEMANTIC_COLORS } from '../../shared/utils/status';

interface PingForm {
  target: string;
  count?: number;
  timeoutMs?: number;
  executor: string;
}

interface PortCheckForm {
  target: string;
  port: number;
  timeoutMs?: number;
  executor: string;
}

const EXECUTOR_OPTIONS = [{ value: 'center', label: '中心执行（M0 仅支持）' }];
const TARGET_RULE = [
  { required: true, message: '请输入目标主机名或 IP' },
  { pattern: /^[A-Za-z0-9._:-]+$/, message: '目标只允许主机名或 IP 字符' },
];

export function ToolsPage() {
  const [pingForm] = Form.useForm<PingForm>();
  const [portForm] = Form.useForm<PortCheckForm>();
  const [pingResult, setPingResult] = useState<PingResult | null>(null);
  const [pingError, setPingError] = useState<{ message: string; traceId: string | null } | null>(null);
  const [pingLoading, setPingLoading] = useState(false);
  const [portResult, setPortResult] = useState<PortCheckResult | null>(null);
  const [portError, setPortError] = useState<{ message: string; traceId: string | null } | null>(null);
  const [portLoading, setPortLoading] = useState(false);

  const runPing = async (values: PingForm) => {
    setPingLoading(true);
    setPingError(null);
    setPingResult(null);
    try {
      setPingResult(await api.post<PingResult>('/api/v1/tools/ping', values));
    } catch (e) {
      const info = describeError(e);
      setPingError({ message: info.message, traceId: info.traceId });
    } finally {
      setPingLoading(false);
    }
  };

  const runPortCheck = async (values: PortCheckForm) => {
    setPortLoading(true);
    setPortError(null);
    setPortResult(null);
    try {
      setPortResult(await api.post<PortCheckResult>('/api/v1/tools/port-check', values));
    } catch (e) {
      const info = describeError(e);
      setPortError({ message: info.message, traceId: info.traceId });
    } finally {
      setPortLoading(false);
    }
  };

  return (
    <Row gutter={[12, 12]}>
      <Col xs={24} lg={12}>
        <Card size="small" title="Ping">
          <Form<PingForm>
            form={pingForm}
            layout="vertical"
            requiredMark={false}
            initialValues={{ count: 4, timeoutMs: 2000, executor: 'center' }}
            onFinish={(values) => void runPing(values)}
          >
            <Form.Item name="target" label="目标" rules={TARGET_RULE}>
              <Input placeholder="例如：10.0.0.1 或 core-sw1.example.internal" />
            </Form.Item>
            <Space size={12} wrap>
              <Form.Item name="count" label="次数">
                <InputNumber min={1} max={10} />
              </Form.Item>
              <Form.Item name="timeoutMs" label="超时（毫秒）">
                <InputNumber min={200} max={10000} step={100} />
              </Form.Item>
              <Form.Item name="executor" label="执行位置">
                <Select options={EXECUTOR_OPTIONS} style={{ width: 180 }} disabled />
              </Form.Item>
            </Space>
            <Button type="primary" htmlType="submit" loading={pingLoading}>
              开始 Ping
            </Button>
          </Form>
          {pingError && (
            <Alert
              style={{ marginTop: 12 }}
              type="error"
              showIcon
              message={pingError.message}
              description={pingError.traceId ? `追踪号：${pingError.traceId}` : undefined}
            />
          )}
          {pingResult && (
            <Space direction="vertical" size={8} style={{ width: '100%', marginTop: 12 }}>
              <StatusBadge
                label={pingResult.reachable ? '可达' : '不可达'}
                color={pingResult.reachable ? SEMANTIC_COLORS.ok : SEMANTIC_COLORS.alarm}
                pill
              />
              <Descriptions size="small" column={2} bordered>
                <Descriptions.Item label="目标">{pingResult.target}</Descriptions.Item>
                <Descriptions.Item label="解析地址">{pingResult.resolvedIp ?? '—'}</Descriptions.Item>
                <Descriptions.Item label="发送 / 接收">{pingResult.sent} / {pingResult.received}</Descriptions.Item>
                <Descriptions.Item label="丢包率">{formatNumber(pingResult.lossPercent, 1)}%</Descriptions.Item>
                <Descriptions.Item label="时延 最小/平均/最大">
                  {pingResult.rttAvgMs === null
                    ? '—'
                    : `${formatNumber(pingResult.rttMinMs, 2)} / ${formatNumber(pingResult.rttAvgMs, 2)} / ${formatNumber(pingResult.rttMaxMs, 2)} ms`}
                </Descriptions.Item>
                <Descriptions.Item label="耗时">{pingResult.durationMs} ms</Descriptions.Item>
              </Descriptions>
            </Space>
          )}
        </Card>
      </Col>
      <Col xs={24} lg={12}>
        <Card size="small" title="端口连通性检查">
          <Form<PortCheckForm>
            form={portForm}
            layout="vertical"
            requiredMark={false}
            initialValues={{ timeoutMs: 2000, executor: 'center' }}
            onFinish={(values) => void runPortCheck(values)}
          >
            <Form.Item name="target" label="目标" rules={TARGET_RULE}>
              <Input placeholder="例如：10.0.0.1" />
            </Form.Item>
            <Space size={12} wrap>
              <Form.Item name="port" label="端口" rules={[{ required: true, message: '请输入端口' }]}>
                <InputNumber min={1} max={65535} />
              </Form.Item>
              <Form.Item name="timeoutMs" label="超时（毫秒）">
                <InputNumber min={200} max={10000} step={100} />
              </Form.Item>
              <Form.Item name="executor" label="执行位置">
                <Select options={EXECUTOR_OPTIONS} style={{ width: 180 }} disabled />
              </Form.Item>
            </Space>
            <Button type="primary" htmlType="submit" loading={portLoading}>
              检查端口
            </Button>
          </Form>
          {portError && (
            <Alert
              style={{ marginTop: 12 }}
              type="error"
              showIcon
              message={portError.message}
              description={portError.traceId ? `追踪号：${portError.traceId}` : undefined}
            />
          )}
          {portResult && (
            <Space direction="vertical" size={8} style={{ width: '100%', marginTop: 12 }}>
              <StatusBadge
                label={portResult.open ? '端口开放' : '端口未开放 / 不可达'}
                color={portResult.open ? SEMANTIC_COLORS.ok : SEMANTIC_COLORS.alarm}
                pill
              />
              <Descriptions size="small" column={2} bordered>
                <Descriptions.Item label="目标">{portResult.target}</Descriptions.Item>
                <Descriptions.Item label="端口">{portResult.port}</Descriptions.Item>
                <Descriptions.Item label="时延">{portResult.latencyMs === null ? '—' : `${portResult.latencyMs} ms`}</Descriptions.Item>
                <Descriptions.Item label="说明">{portResult.error ?? '—'}</Descriptions.Item>
              </Descriptions>
            </Space>
          )}
          <Typography.Paragraph type="secondary" style={{ marginTop: 12, marginBottom: 0 }}>
            站点侧执行（executor = siteId）将在后续里程碑提供。
          </Typography.Paragraph>
        </Card>
      </Col>
    </Row>
  );
}
