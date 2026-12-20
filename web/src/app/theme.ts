// AntD 5 主题 Token（对应 08 UI/UX 设计说明 §4.1 色彩语义与 §4.3 组件约定）。

import type { ThemeConfig } from 'antd';

export const themeConfig: ThemeConfig = {
  token: {
    colorPrimary: '#1565C0',
    colorInfo: '#1565C0',
    colorSuccess: '#2E7D32',
    colorError: '#C62828',
    colorWarning: '#ED6C02',
    borderRadius: 4,
    fontSize: 13,
  },
  components: {
    Table: {
      cellPaddingBlockSM: 6,
      cellPaddingInlineSM: 8,
    },
    Layout: {
      headerHeight: 48,
      headerPadding: '0 16px',
    },
  },
};
