import { describe, expect, it } from 'vitest';
import { parseImportText } from './importParse';

describe('parseImportText', () => {
  it('解析逗号分隔清单，跳过注释与空行，中英文逗号均可', () => {
    const result = parseImportText('# 注释\n\n10.0.0.1,Core-SW1,network,huawei,S5735\n10.0.0.2\n 10.0.0.3，Agg-SW1，host,,,huawei-vrp ');
    expect(result.errors).toEqual([]);
    expect(result.items).toEqual([
      { mgmtIp: '10.0.0.1', name: 'Core-SW1', category: 'network', vendor: 'huawei', model: 'S5735', profileCode: null },
      { mgmtIp: '10.0.0.2', name: '10.0.0.2', category: 'network', vendor: null, model: null, profileCode: null },
      { mgmtIp: '10.0.0.3', name: 'Agg-SW1', category: 'host', vendor: null, model: null, profileCode: 'huawei-vrp' },
    ]);
  });

  it('报告非法行并保留行号', () => {
    const result = parseImportText('bad ip,sw\n10.0.0.9,sw,switch\n');
    expect(result.items).toHaveLength(0);
    expect(result.errors).toEqual([
      { line: 1, text: 'bad ip,sw', message: '管理地址格式不正确：bad ip' },
      { line: 2, text: '10.0.0.9,sw,switch', message: '类别无效：switch（可选 network、host、ap、aux）' },
    ]);
  });

  it('空文本返回空结果', () => {
    expect(parseImportText('')).toEqual({ items: [], errors: [] });
    expect(parseImportText('   \n# 只有注释\n')).toEqual({ items: [], errors: [] });
  });
});
