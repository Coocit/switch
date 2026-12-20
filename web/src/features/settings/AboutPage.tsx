// 系统设置 · 关于：前端版本、中心健康检查摘要。

import { Alert, Button, Card, Descriptions, Space, Typography } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { api, describeError } from '../../shared/api/http';
import type { HealthView } from '../../shared/api/types';
import { APP_VERSION } from '../../app/version';
import { formatDateTime } from '../../shared/utils/format';

export function AboutPage() {
  const healthQuery = useQuery({
    queryKey: ['health'],
    queryFn: () => api.get<HealthView>('/api/v1/health'),
    refetchInterval: 30_000,
  });
  const health = healthQuery.data;
  const errorInfo = healthQuery.error ? describeError(healthQuery.error) : null;

  return (
    <Card size="small" title="关于">
      <Space direction="vertical" size={12} style={{ width: '100%' }}>
        <Descriptions size="small" column={1} bordered>
          <Descriptions.Item label="产品">NetOps 网络监控平台（NOP）</Descriptions.Item>
          <Descriptions.Item label="前端版本">{APP_VERSION}</Descriptions.Item>
          <Descriptions.Item label="中心版本">{health?.version ?? '—'}</Descriptions.Item>
          <Descriptions.Item label="数据库">{health ? (health.db === 'up' ? '正常' : '异常') : '—'}</Descriptions.Item>
          <Descriptions.Item label="采集器在线">
            {health ? `${health.collectorsOnline} / ${health.collectorsTotal}` : '—'}
          </Descriptions.Item>
          <Descriptions.Item label="当前档位">
            {health && Object.keys(health.activeSlots).length > 0
              ? Object.entries(health.activeSlots)
                  .map(([siteId, slot]) => `${siteId}：${slot}`)
                  .join('；')
              : '—'}
          </Descriptions.Item>
          <Descriptions.Item label="中心时间">{health ? formatDateTime(health.serverTime) : '—'}</Descriptions.Item>
        </Descriptions>
        {errorInfo && (
          <Alert
            type="error"
            showIcon
            message={`健康检查失败：${errorInfo.message}`}
            description={errorInfo.traceId ? `追踪号：${errorInfo.traceId}` : undefined}
            action={
              <Button size="small" onClick={() => void healthQuery.refetch()}>
                重试
              </Button>
            }
          />
        )}
        <Typography.Text type="secondary">
          M0 框架期仅提供登录、拓扑、设备、监控曲线、告警、审计、网络工具与站点 / 令牌设置；其余功能随 M1–M5 里程碑提供。
        </Typography.Text>
      </Space>
    </Card>
  );
}
