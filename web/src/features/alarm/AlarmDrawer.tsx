// 告警详情抽屉（08 §3.3）：时间线（触发 → 确认 → 恢复 → 清除）、关联设备与指标入口。

import { Button, Descriptions, Drawer, Space, Steps, Typography } from 'antd';
import { useNavigate } from 'react-router-dom';
import type { AlarmEvent } from '../../shared/api/types';
import { StatusBadge } from '../../shared/components/StatusBadge';
import { formatDateTime } from '../../shared/utils/format';
import { alarmLevelMeta, alarmStateMeta } from '../../shared/utils/status';
import { buildAlarmTimeline } from './timeline';

export interface AlarmDrawerProps {
  alarm: AlarmEvent | null;
  open: boolean;
  siteName?: string;
  deviceName?: string;
  timeZone?: string;
  canHandle: boolean;
  onClose: () => void;
  onAck: (alarm: AlarmEvent) => void;
  onClear: (alarm: AlarmEvent) => void;
}

export function AlarmDrawer({ alarm, open, siteName, deviceName, timeZone = 'Asia/Shanghai', canHandle, onClose, onAck, onClear }: AlarmDrawerProps) {
  const navigate = useNavigate();
  if (!alarm) {
    return <Drawer open={open} onClose={onClose} width={480} title="告警详情" />;
  }
  const level = alarmLevelMeta(alarm.level);
  const state = alarmStateMeta(alarm.state);
  const timeline = buildAlarmTimeline(alarm);
  const currentIndex = Math.max(0, timeline.reduce((acc, step, index) => (step.done ? index : acc), 0));

  return (
    <Drawer
      open={open}
      onClose={onClose}
      width={480}
      title={
        <Space size={8} wrap>
          <span>告警详情</span>
          <StatusBadge label={level.label} color={level.color} />
          <StatusBadge label={state.label} color={state.color} />
        </Space>
      }
    >
      <Space direction="vertical" size={16} style={{ width: '100%' }}>
        <Typography.Title level={5} style={{ margin: 0 }}>
          {alarm.title}
        </Typography.Title>

        {canHandle && (
          <Space>
            {alarm.state !== 'acked' && alarm.state !== 'cleared' && (
              <Button type="primary" onClick={() => onAck(alarm)}>
                确认告警
              </Button>
            )}
            {alarm.state !== 'cleared' && (
              <Button danger onClick={() => onClear(alarm)}>
                清除告警
              </Button>
            )}
          </Space>
        )}

        <Steps
          direction="vertical"
          size="small"
          current={currentIndex}
          items={timeline.map((step) => ({
            title: step.title,
            description: (
              <span>
                {step.at ? `${formatDateTime(step.at, timeZone)} · ` : ''}
                {step.description}
              </span>
            ),
          }))}
        />

        <Descriptions size="small" column={1} bordered>
          <Descriptions.Item label="告警 ID">{alarm.id}</Descriptions.Item>
          <Descriptions.Item label="类型">{alarm.type}</Descriptions.Item>
          <Descriptions.Item label="站点">{siteName ?? alarm.siteId}</Descriptions.Item>
          <Descriptions.Item label="设备">
            {alarm.deviceId ? (
              <Button
                type="link"
                size="small"
                style={{ padding: 0 }}
                onClick={() => navigate(`/devices?siteId=${encodeURIComponent(alarm.siteId)}&deviceId=${encodeURIComponent(alarm.deviceId ?? '')}`)}
              >
                {deviceName ?? alarm.deviceId}
              </Button>
            ) : (
              '—'
            )}
          </Descriptions.Item>
          <Descriptions.Item label="首次触发">{formatDateTime(alarm.firstAt, timeZone)}</Descriptions.Item>
          <Descriptions.Item label="最近触发">{formatDateTime(alarm.lastAt, timeZone)}</Descriptions.Item>
          <Descriptions.Item label="次数">{alarm.count}</Descriptions.Item>
          {alarm.deviceId && (
            <Descriptions.Item label="关联指标">
              <Button
                type="link"
                size="small"
                style={{ padding: 0 }}
                onClick={() => navigate(`/metrics?deviceId=${encodeURIComponent(alarm.deviceId ?? '')}&metric=cpu_usage`)}
              >
                查看设备曲线
              </Button>
            </Descriptions.Item>
          )}
        </Descriptions>
      </Space>
    </Drawer>
  );
}
