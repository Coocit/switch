// 批量导入文本解析（纯函数）：每行一台设备，逗号分隔（中英文逗号均可），以 # 开头的行视为注释。
// 格式：管理地址[，名称[，类别[，厂商[，型号[，Profile 编码]]]]]

import type { ImportItem } from '../../shared/api/types';

const CATEGORIES = new Set(['network', 'host', 'ap', 'aux']);

export interface ParsedImport {
  items: ImportItem[];
  /** 解析失败的行（行号从 1 起）与原因。 */
  errors: Array<{ line: number; text: string; message: string }>;
}

export function parseImportText(text: string): ParsedImport {
  const items: ImportItem[] = [];
  const errors: ParsedImport['errors'] = [];
  const lines = text.split(/\r?\n/);
  lines.forEach((raw, index) => {
    const line = raw.trim();
    if (!line || line.startsWith('#')) {
      return;
    }
    const parts = line.split(/[,，]/).map((p) => p.trim());
    const mgmtIp = parts[0] ?? '';
    if (!mgmtIp) {
      errors.push({ line: index + 1, text: line, message: '缺少管理地址' });
      return;
    }
    if (!/^[0-9a-fA-F:.]+$/.test(mgmtIp)) {
      errors.push({ line: index + 1, text: line, message: `管理地址格式不正确：${mgmtIp}` });
      return;
    }
    const category = parts[2] || 'network';
    if (!CATEGORIES.has(category)) {
      errors.push({ line: index + 1, text: line, message: `类别无效：${category}（可选 network、host、ap、aux）` });
      return;
    }
    items.push({
      mgmtIp,
      name: parts[1] || mgmtIp,
      category,
      vendor: parts[3] || null,
      model: parts[4] || null,
      profileCode: parts[5] || null,
    });
  });
  return { items, errors };
}
