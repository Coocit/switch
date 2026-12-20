import { describe, expect, it } from 'vitest';
import type { DevicePortsView, TokenView } from '../../shared/api/types';
import { buildDeviceRequest } from './DeviceFormModal';
import { portsHint, portStatusMeta } from './PortTable';
import { buildSiteRequest, tunnelSummary } from '../settings/SitesPage';
import { buildTokenRequest, tokenStatusMeta } from '../settings/TokensPage';
import type { SiteView } from '../../shared/api/types';

describe('buildDeviceRequest', () => {
  const base = { name: ' Core-SW1 ', mgmtIp: ' 10.0.0.1 ', category: 'network', vendor: ' huawei ', model: '', critical: true };

  it('新建：携带站点与凭据引用，空值转为 null', () => {
    const req = buildDeviceRequest({ ...base, siteId: 's1', credentialRef: ' secret://snmp ', snmpVersion: 'v2c' }, 'create');
    expect(req).toEqual({
      siteId: 's1',
      name: 'Core-SW1',
      mgmtIp: '10.0.0.1',
      category: 'network',
      vendor: 'huawei',
      model: null,
      profileCode: null,
      snmpVersion: 'v2c',
      credentialRef: 'secret://snmp',
      haRole: null,
      critical: true,
      enabled: true,
    });
  });

  it('编辑：凭据引用留空时不提交，避免覆盖原值；不提交 siteId', () => {
    const req = buildDeviceRequest({ ...base, siteId: 's1', credentialRef: '   ' }, 'edit');
    expect(req.credentialRef).toBeUndefined();
    expect(req.siteId).toBeUndefined();
    const changed = buildDeviceRequest({ ...base, credentialRef: 'cred://snmp2' }, 'edit');
    expect(changed.credentialRef).toBe('cred://snmp2');
  });
});

describe('端口辅助函数', () => {
  it('运行状态映射', () => {
    expect(portStatusMeta('up')).toMatchObject({ label: 'up', color: '#2E7D32' });
    expect(portStatusMeta('down')).toMatchObject({ label: 'down', color: '#757575' });
    expect(portStatusMeta(null).label).toBe('未知');
  });

  it('仅当 HA 备机且未直采时显示汇总采集提示', () => {
    const view = (haRole: string | null, directlyCollected: boolean): DevicePortsView => ({ deviceId: 'd1', haRole, directlyCollected, items: [] });
    expect(portsHint(view('secondary', false))).toBe('经主设备汇总采集；备机自身接口与传感器未直采');
    expect(portsHint(view('secondary', true))).toBeNull();
    expect(portsHint(view('primary', false))).toBeNull();
    expect(portsHint(null)).toBeNull();
  });
});

describe('站点与令牌请求构造', () => {
  it('direct 站点不带隧道配置', () => {
    const req = buildSiteRequest({ code: ' SH-IDC-01 ', name: ' 上海 ', timezone: '', accessMode: 'direct', sshHost: 'jumpserver-nat01' });
    expect(req).toEqual({ code: 'SH-IDC-01', name: '上海', timezone: 'Asia/Shanghai', accessMode: 'direct' });
  });

  it('ssh_tunnel 站点在填写入口主机时携带隧道配置与默认值', () => {
    const req = buildSiteRequest({
      code: 'BROKER-01',
      name: '券商托管机房',
      timezone: 'Asia/Shanghai',
      accessMode: 'ssh_tunnel',
      sshHost: ' jumpserver-nat01 ',
      sshUser: 'tunnel',
      keyRef: 'secret://tunnel-key',
    });
    expect(req.tunnel).toEqual({
      direction: 'center_dials',
      sshHost: 'jumpserver-nat01',
      sshPort: 22,
      sshUser: 'tunnel',
      keyRef: 'secret://tunnel-key',
      hostKeyFingerprint: null,
      localBind: '127.0.0.1:18443',
      remoteForward: '127.0.0.1:8443',
      keepaliveIntervalSec: 30,
      keepaliveCountMax: 3,
      siteTokenRef: null,
      enabled: true,
    });
  });

  it('ssh_tunnel 站点携带站点令牌引用（去除首尾空白，未填写时为 null）', () => {
    const base = {
      code: 'BROKER-01',
      name: '券商托管机房',
      timezone: 'Asia/Shanghai',
      accessMode: 'ssh_tunnel' as const,
      sshHost: 'jumpserver-nat01',
      sshUser: 'tunnel',
    };
    const withRef = buildSiteRequest({ ...base, siteTokenRef: ' secret://tunnels/SZ-IDC-02/site-token ' });
    expect((withRef.tunnel as Record<string, unknown>).siteTokenRef).toBe('secret://tunnels/SZ-IDC-02/site-token');
    const blank = buildSiteRequest({ ...base, siteTokenRef: '   ' });
    expect((blank.tunnel as Record<string, unknown>).siteTokenRef).toBeNull();
  });

  it('隧道配置摘要', () => {
    const site = (accessMode: string, tunnel: SiteView['tunnel']): SiteView => ({
      id: 's1',
      code: 'C',
      name: 'N',
      timezone: 'Asia/Shanghai',
      accessMode,
      calendarCode: null,
      policyId: null,
      status: 'active',
      tunnel,
      createdAt: 0,
      updatedAt: null,
    });
    const tunnel = { id: 't1', direction: 'center_dials', sshHost: 'jumpserver-nat01', sshPort: 22022, sshUser: 'tunnel', keyRef: '', hostKeyFingerprint: '', localBind: '127.0.0.1:18443', remoteForward: '127.0.0.1:8443', keepaliveIntervalSec: 30, keepaliveCountMax: 3, siteTokenRef: null, enabled: true };
    expect(tunnelSummary(site('direct', null)).label).toBe('无需隧道（direct 出站）');
    expect(tunnelSummary(site('ssh_tunnel', null)).label).toBe('未配置隧道参数');
    expect(tunnelSummary(site('ssh_tunnel', { ...tunnel, enabled: false })).label).toBe('隧道配置已停用');
    expect(tunnelSummary(site('ssh_tunnel', tunnel)).label).toBe('已配置（127.0.0.1:18443 → jumpserver-nat01:22022）');
  });

  it('令牌请求构造与状态判断', () => {
    expect(buildTokenRequest({ name: ' 监控 ', scopes: [], qpsLimit: 5, expiresAt: null })).toEqual({
      name: '监控',
      scopes: ['device:read', 'topology:read', 'alarm:read'],
      qpsLimit: 5,
      expiresAt: null,
    });
    const expiresAt = { valueOf: () => 1_900_000_000_000 };
    expect(buildTokenRequest({ name: 't', scopes: ['alarm:read'], qpsLimit: 10, expiresAt }).expiresAt).toBe(1_900_000_000_000);

    const token = (partial: Partial<TokenView>): TokenView => ({
      id: 'k1',
      name: 't',
      scopes: [],
      qpsLimit: 10,
      expiresAt: null,
      revokedAt: null,
      lastUsedAt: null,
      createdAt: 0,
      createdBy: null,
      ...partial,
    });
    expect(tokenStatusMeta(token({}), 1000).label).toBe('有效');
    expect(tokenStatusMeta(token({ expiresAt: 500 }), 1000).label).toBe('已过期');
    expect(tokenStatusMeta(token({ revokedAt: 500, expiresAt: 2000 }), 1000).label).toBe('已吊销');
  });
});
