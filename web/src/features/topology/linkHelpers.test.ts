import { describe, expect, it } from 'vitest';
import type { TopologyLinkView } from '../../shared/api/types';
import {
  buildLinkCreateRequest,
  buildLinkUpdateRequest,
  findExistingManualLink,
  isManualLink,
  LINK_PORT_MAX_LEN,
  linkPortError,
} from './linkHelpers';

function link(partial: Partial<TopologyLinkView>): TopologyLinkView {
  return {
    id: 'l1',
    siteId: 's1',
    srcDeviceId: 'd1',
    srcPort: null,
    dstDeviceId: 'd2',
    dstPort: null,
    discoverMethod: 'manual',
    status: 'active',
    createdAt: null,
    updatedAt: null,
    ...partial,
  };
}

describe('拓扑手工连线辅助函数', () => {
  it('识别手工连线（不区分大小写，其余来源不算）', () => {
    expect(isManualLink(link({}))).toBe(true);
    expect(isManualLink(link({ discoverMethod: 'MANUAL' }))).toBe(true);
    expect(isManualLink(link({ discoverMethod: 'lldp' }))).toBe(false);
    expect(isManualLink(link({ discoverMethod: null }))).toBe(false);
  });

  it('按无向查找两台设备之间已有的手工连线', () => {
    const links = [
      link({ id: 'l-lldp', srcDeviceId: 'd1', dstDeviceId: 'd3', discoverMethod: 'lldp' }),
      link({ id: 'l-manual', srcDeviceId: 'd2', dstDeviceId: 'd1' }),
    ];
    expect(findExistingManualLink(links, 'd1', 'd2')?.id).toBe('l-manual');
    expect(findExistingManualLink(links, 'd2', 'd1')?.id).toBe('l-manual');
    expect(findExistingManualLink(links, 'd1', 'd3')).toBeNull();
    expect(findExistingManualLink([], 'd1', 'd2')).toBeNull();
  });

  it('构造创建请求：端口去首尾空白，空值转为 null', () => {
    expect(buildLinkCreateRequest('s1', 'd1', 'd2', '  GE0/0/1 ', '')).toEqual({
      siteId: 's1',
      srcDeviceId: 'd1',
      srcPort: 'GE0/0/1',
      dstDeviceId: 'd2',
      dstPort: null,
    });
    expect(buildLinkCreateRequest('s1', 'd1', 'd2', undefined, null)).toEqual({
      siteId: 's1',
      srcDeviceId: 'd1',
      srcPort: null,
      dstDeviceId: 'd2',
      dstPort: null,
    });
    expect(buildLinkCreateRequest('s1', 'd1', 'd2', '   ', 'GE0/0/24')).toEqual({
      siteId: 's1',
      srcDeviceId: 'd1',
      srcPort: null,
      dstDeviceId: 'd2',
      dstPort: 'GE0/0/24',
    });
  });

  it('构造更新请求：端口去首尾空白，空串保留用于清空端口', () => {
    expect(buildLinkUpdateRequest(' GE0/0/2 ', '  ', 'inactive')).toEqual({
      srcPort: 'GE0/0/2',
      dstPort: '',
      status: 'inactive',
    });
    expect(buildLinkUpdateRequest(undefined, null, 'active')).toEqual({ srcPort: '', dstPort: '', status: 'active' });
  });

  it('端口名长度校验与后端上限 64 一致', () => {
    expect(LINK_PORT_MAX_LEN).toBe(64);
    expect(linkPortError(undefined)).toBeNull();
    expect(linkPortError('   ')).toBeNull();
    expect(linkPortError('GE0/0/1')).toBeNull();
    expect(linkPortError('x'.repeat(64))).toBeNull();
    expect(linkPortError(` ${'x'.repeat(65)} `)).toContain('64');
  });
});
