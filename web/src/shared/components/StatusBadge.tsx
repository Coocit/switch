// 状态徽标：色点 + 文字（状态双编码，不单靠颜色表达）。

import type { CSSProperties } from 'react';

export interface StatusBadgeProps {
  label: string;
  color: string;
  /** 是否显示为“胶囊”底色（用于档位状态条等强调位置）。 */
  pill?: boolean;
  style?: CSSProperties;
}

export function StatusBadge({ label, color, pill = false, style }: StatusBadgeProps) {
  return (
    <span
      className={pill ? 'status-badge status-badge-pill' : 'status-badge'}
      style={pill ? { borderColor: color, color, background: `${color}14`, ...style } : style}
      aria-label={label}
    >
      <span className="status-dot" style={{ background: color }} aria-hidden="true" />
      <span>{label}</span>
    </span>
  );
}
