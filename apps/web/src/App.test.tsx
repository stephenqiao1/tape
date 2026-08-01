import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { App } from './App';

describe('App', () => {
  it('renders the app name', () => {
    render(<App />);
    // getByText throws when absent; the assertion pins the node type too.
    expect(screen.getByText('tape').tagName).toBe('MAIN');
  });
});
