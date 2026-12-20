package com.netops.platform.core.event;

/**
 * WebSocket 事件主题（见 06 接口设计 2.6 节）。
 */
public final class Topics {

    /** 设备上线 / 离线。 */
    public static final String DEVICE_STATUS = "device.status";
    /** 告警进入 active。 */
    public static final String ALARM_RAISED = "alarm.raised";
    /** 告警恢复。 */
    public static final String ALARM_RECOVERED = "alarm.recovered";
    /** 拓扑 / 连线 / 检查点变化。 */
    public static final String TOPOLOGY_CHANGED = "topology.changed";
    /** 导入、发现、报告等长任务进度。 */
    public static final String TASK_PROGRESS = "task.progress";
    /** 站点档位切换。 */
    public static final String SITE_SLOT = "site.slot";
    /** 隧道站点（ssh_tunnel）隧道状态变化。 */
    public static final String SITE_TUNNEL = "site.tunnel";
    /** 订阅全部主题的通配符。 */
    public static final String ALL = "*";

    private Topics() {
    }
}
