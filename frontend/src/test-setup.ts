import '@testing-library/jest-dom/vitest';
import { cleanup, configure } from '@testing-library/react';
import { afterEach, beforeEach } from 'vitest';

configure({ asyncUtilTimeout: 5000 });
// jsdom has no Web Locks, and hosted sign-in needs them: this one grants at once, as a lock nobody else holds does.
beforeEach(() => {
  Object.defineProperty(navigator, 'locks', { configurable: true, value: { request: async (_name: string, work: () => void) => work() } });
});
afterEach(() => cleanup());
