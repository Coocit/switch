import { describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { App as AntdApp } from 'antd';
import { SecretOnceModal } from './SecretOnceModal';

function renderModal(onClose = vi.fn()) {
  render(
    <AntdApp>
      <SecretOnceModal open title="令牌已创建" secret="nop_tok_abc123" warning="明文只显示一次" onClose={onClose} />
    </AntdApp>,
  );
  return { onClose };
}

describe('SecretOnceModal', () => {
  it('展示明文；未勾选“我已保存”时关闭按钮禁用，勾选后可以关闭', async () => {
    const { onClose } = renderModal();
    const plain = await screen.findByTestId('secret-plaintext');
    expect(plain).toHaveTextContent('nop_tok_abc123');
    expect(screen.getByText('明文只显示一次')).toBeInTheDocument();

    const closeButton = screen.getByRole('button', { name: '我已保存，关闭' });
    expect(closeButton).toBeDisabled();
    expect(document.querySelector('.ant-modal-close')).toBeNull();

    fireEvent.click(screen.getByRole('checkbox'));
    expect(closeButton).toBeEnabled();
    expect(document.querySelector('.ant-modal-close')).not.toBeNull();

    fireEvent.click(closeButton);
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('点击复制按钮把明文写入剪贴板', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
    renderModal();
    fireEvent.click(await screen.findByRole('button', { name: /复制/ }));
    await waitFor(() => expect(writeText).toHaveBeenCalledWith('nop_tok_abc123'));
  });

  it('复制失败时提示手动复制', async () => {
    const writeText = vi.fn().mockRejectedValue(new Error('denied'));
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
    renderModal();
    fireEvent.click(await screen.findByRole('button', { name: /复制/ }));
    expect(await screen.findByText('复制失败，请手动选择并复制')).toBeInTheDocument();
  });
});
