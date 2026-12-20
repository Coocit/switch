import { describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import type { TopologyLinkView, TopologyNodeView, TopologyView } from '../../shared/api/types';
import { isCandidateLink, linkPortLabel, TopologyCanvas } from './TopologyCanvas';

function node(deviceId: string, name: string, positioned: boolean, x = 0, y = 0): TopologyNodeView {
  return {
    deviceId,
    name,
    mgmtIp: '10.0.0.1',
    category: 'network',
    vendor: 'huawei',
    model: 'S5735',
    haGroupId: null,
    haRole: null,
    lastStatus: 'online',
    x,
    y,
    layer: 0,
    style: null,
    positioned,
  };
}

function link(partial: Partial<TopologyLinkView>): TopologyLinkView {
  return {
    id: 'l1',
    siteId: 's1',
    srcDeviceId: 'd1',
    srcPort: null,
    dstDeviceId: 'd2',
    dstPort: null,
    discoverMethod: 'lldp',
    status: 'confirmed',
    createdAt: null,
    updatedAt: null,
    ...partial,
  };
}

const topology: TopologyView = {
  siteId: 's1',
  generatedAt: 0,
  nodes: [node('d1', '核心交换机-1', true, 100, 100), node('d2', '接入交换机-2', false), node('d3', '接入交换机-3', false)],
  links: [link({}), link({ id: 'l2', discoverMethod: 'candidate', status: 'candidate', srcPort: 'GE0/0/1', dstPort: 'GE0/0/2' })],
  areas: [],
};

function renderCanvas(overrides: Partial<Parameters<typeof TopologyCanvas>[0]> = {}) {
  const props = {
    topology,
    devicesById: new Map(),
    visibleDeviceIds: null,
    selectedDeviceId: null,
    showPorts: false,
    onSelect: vi.fn(),
    onOpenDetail: vi.fn(),
    onTogglePorts: vi.fn(),
    ...overrides,
  };
  const view = render(<TopologyCanvas {...props} />);
  return { ...props, unmount: view.unmount };
}

describe('拓扑连线辅助函数', () => {
  it('候选连线识别', () => {
    expect(isCandidateLink(link({ status: 'candidate' }))).toBe(true);
    expect(isCandidateLink(link({ status: 'pending' }))).toBe(true);
    expect(isCandidateLink(link({ discoverMethod: 'Candidate' }))).toBe(true);
    expect(isCandidateLink(link({}))).toBe(false);
  });

  it('端口标签', () => {
    expect(linkPortLabel(link({}))).toBe('');
    expect(linkPortLabel(link({ srcPort: 'GE0/0/1' }))).toBe('GE0/0/1 ↔ ?');
    expect(linkPortLabel(link({ srcPort: 'GE0/0/1', dstPort: 'GE0/0/2' }))).toBe('GE0/0/1 ↔ GE0/0/2');
  });
});

describe('TopologyCanvas', () => {
  it('渲染全部节点与连线，候选连线标记为虚线', () => {
    renderCanvas();
    const nodes = screen.getAllByTestId('topology-node');
    expect(nodes).toHaveLength(3);
    expect(nodes[0]).toHaveAttribute('aria-label', '核心交换机-1 在线');
    const links = screen.getAllByTestId('topology-link');
    expect(links).toHaveLength(2);
    expect(links[0]).toHaveAttribute('data-candidate', 'false');
    expect(links[1]).toHaveAttribute('data-candidate', 'true');
    expect(links[1].querySelector('line')).toHaveAttribute('stroke-dasharray', '6 4');
  });

  it('可见设备过滤后只渲染可见节点及其之间的连线', () => {
    const first = renderCanvas({ visibleDeviceIds: new Set(['d1', 'd2']) });
    expect(screen.getAllByTestId('topology-node')).toHaveLength(2);
    expect(screen.getAllByTestId('topology-link')).toHaveLength(2);
    first.unmount();
    renderCanvas({ visibleDeviceIds: new Set(['d1']) });
    expect(screen.getAllByTestId('topology-node')).toHaveLength(1);
    expect(screen.queryAllByTestId('topology-link')).toHaveLength(0);
  });

  it('单击选中、双击打开详情', () => {
    const props = renderCanvas();
    const first = screen.getAllByTestId('topology-node')[0];
    fireEvent.click(first);
    expect(props.onSelect).toHaveBeenCalledWith('d1');
    fireEvent.doubleClick(first);
    expect(props.onOpenDetail).toHaveBeenCalledWith('d1');
  });

  it('端口标签开关控制连线端口文字显示', () => {
    const withPorts = renderCanvas({ showPorts: true });
    expect(screen.getByText('GE0/0/1 ↔ GE0/0/2')).toBeInTheDocument();
    withPorts.unmount();
    const props = renderCanvas({ showPorts: false });
    expect(screen.queryByText('GE0/0/1 ↔ GE0/0/2')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '端口标签' }));
    expect(props.onTogglePorts).toHaveBeenCalledTimes(1);
  });

  it('折叠区域以计数徽标显示，点击可展开', () => {
    const onExpandArea = vi.fn();
    renderCanvas({
      collapsedBadges: [{ areaId: 'a1', name: '核心区', count: 4, x: 40, y: 40 }],
      onExpandArea,
    });
    const badge = screen.getByTestId('collapsed-area-badge');
    expect(badge).toHaveTextContent('核心区（4 台）');
    fireEvent.click(badge);
    expect(onExpandArea).toHaveBeenCalledWith('a1');
  });
});
