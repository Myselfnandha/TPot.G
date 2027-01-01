import { fireEvent, render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { Header } from '@/components/Header';

const mockUseApp = vi.hoisted(() => vi.fn());

vi.mock('@/context/AppContext', () => ({
  useApp: mockUseApp,
}));

function makeAppState(overrides: Record<string, unknown> = {}) {
  return {
    activeTab: 'cinema',
    setActiveTab: vi.fn(),
    authStatus: { authenticated: false },
    setAuthModalOpen: vi.fn(),
    theme: 'dark',
    resolvedTheme: 'dark',
    toggleTheme: vi.fn(),
    toggleAutoTheme: vi.fn(),
    activeUploadsCount: 0,
    failedUploadsCount: 0,
    ...overrides,
  };
}

describe('Header', () => {
  beforeEach(() => {
    mockUseApp.mockReset();
  });

  it('renders brand, tabs, upload badges, and triggers navigation', () => {
    const state = makeAppState({
      activeTab: 'uploader', // should normalize to dashboard
      activeUploadsCount: 3,
      failedUploadsCount: 1,
    });
    mockUseApp.mockReturnValue(state);

    render(<Header />);

    expect(screen.getByText('TPot.G')).toBeInTheDocument();
    expect(screen.getByText('PRO')).toBeInTheDocument();

    const mainNav = screen.getByRole('tablist', { name: 'Main Navigation' });
    const dashboardTab = mainNav.querySelector('[role="tab"][aria-label^="Dashboard"]');
    expect(dashboardTab).toHaveAttribute('aria-selected', 'true');

    // Upload count badges appear (desktop + mobile nav)
    expect(screen.getAllByLabelText('3 active or queued uploads')).toHaveLength(2);
    expect(screen.getAllByLabelText('1 failed uploads')).toHaveLength(2);

    fireEvent.click(screen.getByTitle('Go to Cinema'));
    expect(state.setActiveTab).toHaveBeenCalledWith('cinema');

    const releasesTab = mainNav.querySelector('[role="tab"][aria-label^="Releases"]') as HTMLElement;
    fireEvent.click(releasesTab);
    expect(state.setActiveTab).toHaveBeenCalledWith('releases');
  });

  it('toggles theme, auto theme, and opens auth modal', () => {
    const state = makeAppState({
      theme: 'auto',
      resolvedTheme: 'light',
      authStatus: { authenticated: true, first_name: 'Alice' },
    });
    mockUseApp.mockReturnValue(state);

    render(<Header />);

    const autoBtn = screen.getByRole('button', { name: /Auto theme is on/i });
    expect(autoBtn).toHaveAttribute('aria-pressed', 'true');
    fireEvent.click(autoBtn);
    expect(state.toggleAutoTheme).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole('button', { name: /Current theme: Auto/i }));
    expect(state.toggleTheme).toHaveBeenCalledTimes(1);

    const authBtn = screen.getByRole('button', { name: /Telegram account connected as Alice/i });
    fireEvent.click(authBtn);
    expect(state.setAuthModalOpen).toHaveBeenCalledWith(true);
  });

  it('supports keyboard tab shortcuts (1-4 and Alt+Arrow) and ignores them inside inputs or dialogs', () => {
    const state = makeAppState({ activeTab: 'cinema' });
    mockUseApp.mockReturnValue(state);

    const { container } = render(
      <div>
        <Header />
        <input aria-label="test input" />
      </div>,
    );

    fireEvent.keyDown(document.body, { key: '2' });
    expect(state.setActiveTab).toHaveBeenCalledWith('dashboard');

    fireEvent.keyDown(document.body, { key: 'ArrowLeft', altKey: true });
    expect(state.setActiveTab).toHaveBeenCalledWith('settings');

    fireEvent.keyDown(document.body, { key: 'ArrowRight', altKey: true });
    expect(state.setActiveTab).toHaveBeenCalledWith('dashboard');

    state.setActiveTab.mockClear();

    // Ignored when target is an input
    const input = screen.getByLabelText('test input');
    fireEvent.keyDown(input, { key: '3' });
    expect(state.setActiveTab).not.toHaveBeenCalled();

    // Ignored when a dialog is open in the DOM
    const dialog = document.createElement('div');
    dialog.setAttribute('role', 'dialog');
    container.appendChild(dialog);
    fireEvent.keyDown(document.body, { key: '4' });
    expect(state.setActiveTab).not.toHaveBeenCalled();
  });
});
