import { describe, expect, it } from 'vitest';
import { SEMANTIC_COLORS, tunnelStateMeta } from '../../shared/utils/status';
import { buildSecretRequest, validateSecretRef, validateSecretValue } from './SecretsPage';

describe('密钥管理表单校验', () => {
  it('引用必须以 secret:// 开头且不含 .. 或以 / 结尾', () => {
    expect(validateSecretRef('secret://tunnels/SH-IDC-01/key')).toBeNull();
    expect(validateSecretRef('  secret://a_b.c-1/site-token  ')).toBeNull();
    expect(validateSecretRef('')).toBe('请输入密钥引用');
    expect(validateSecretRef('   ')).toBe('请输入密钥引用');
    expect(validateSecretRef('cred://local')).toContain('secret://');
    expect(validateSecretRef('plain-text')).toContain('secret://');
    expect(validateSecretRef('secret://')).not.toBeNull();
    expect(validateSecretRef('secret://tunnels/../escape')).toContain('..');
    expect(validateSecretRef('secret://tunnels/')).toContain('..');
    expect(validateSecretRef('secret://tunnels/SH IDC')).not.toBeNull();
    expect(validateSecretRef('secret://' + 'a'.repeat(201))).not.toBeNull();
  });

  it('密钥内容不能为空且不超过 16384 个字符', () => {
    expect(validateSecretValue('-----BEGIN PRIVATE KEY-----\nabc\n')).toBeNull();
    expect(validateSecretValue('')).toBe('请输入密钥内容');
    expect(validateSecretValue(null)).toBe('请输入密钥内容');
    expect(validateSecretValue('x'.repeat(16 * 1024))).toBeNull();
    expect(validateSecretValue('x'.repeat(16 * 1024 + 1))).toContain('过长');
  });

  it('请求体只去除引用首尾空白，内容原样保留', () => {
    expect(buildSecretRequest({ ref: ' secret://tunnels/SZ/key ', value: '  line1\nline2\n' })).toEqual({
      ref: 'secret://tunnels/SZ/key',
      value: '  line1\nline2\n',
    });
  });
});

describe('隧道运行状态语义映射', () => {
  it('各状态使用颜色 + 文字双编码', () => {
    expect(tunnelStateMeta('HEALTHY')).toEqual({ label: '隧道正常', color: SEMANTIC_COLORS.ok });
    expect(tunnelStateMeta('CONNECTING')).toEqual({ label: '隧道连接中', color: SEMANTIC_COLORS.maintenance });
    expect(tunnelStateMeta('DEGRADED')).toEqual({ label: '隧道同步异常', color: SEMANTIC_COLORS.warning });
    expect(tunnelStateMeta('DOWN')).toEqual({ label: '隧道已断开', color: SEMANTIC_COLORS.alarm });
    expect(tunnelStateMeta('CONFIG_ERROR')).toEqual({ label: '隧道配置错误', color: SEMANTIC_COLORS.alarm });
    expect(tunnelStateMeta('DISABLED')).toEqual({ label: '隧道已停用', color: SEMANTIC_COLORS.offline });
    expect(tunnelStateMeta('down').label).toBe('隧道已断开');
    expect(tunnelStateMeta('SOMETHING').label).toBe('隧道 SOMETHING');
    expect(tunnelStateMeta(null).label).toBe('隧道状态未知');
  });
});
