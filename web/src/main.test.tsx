import { StrictMode } from 'react';
import { expect, it, vi } from 'vitest';
import App from './App';

const render = vi.hoisted(() => vi.fn());
vi.mock('react-dom/client', () => ({
  createRoot: vi.fn(() => ({ render }))
}));

it('mounts the application under StrictMode in the page root', async () => {
  const root = document.body.appendChild(document.createElement('div'));
  root.id = 'root';
  try {
    const { createRoot } = await import('react-dom/client');
    await import('./main');
    expect(createRoot).toHaveBeenCalledWith(root);
    expect(render).toHaveBeenCalledTimes(1);
    const [tree] = render.mock.calls[0];
    expect(tree.type).toBe(StrictMode);
    expect(tree.props.children.type).toBe(App);
  } finally {
    root.remove();
  }
});
