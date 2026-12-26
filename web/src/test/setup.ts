import '@testing-library/jest-dom/vitest';
import { cleanup, configure } from '@testing-library/react';
import { afterEach, beforeEach, vi } from 'vitest';

// The first render in a file loads its modules, which passes the default of one second on a busy CI runner.
configure({ asyncUtilTimeout: 4000 });

// Warehouse fixtures represent a developer who explicitly opted into the seeded workspace.
beforeEach(() => vi.stubEnv('VITE_DEMO_AUTO_LOGIN', 'true'));

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
});

if (!HTMLDialogElement.prototype.showModal) {
  HTMLDialogElement.prototype.showModal = function () {
    this.setAttribute('open', '');
  };
  HTMLDialogElement.prototype.close = function () {
    this.removeAttribute('open');
  };
}
