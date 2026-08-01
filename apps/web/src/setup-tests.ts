import { cleanup } from '@testing-library/react';
import { afterEach } from 'vitest';

// Unmount between tests; jsdom is shared within a file.
afterEach(() => {
  cleanup();
});
