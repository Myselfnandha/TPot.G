import { fireEvent, render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { DashboardSubTab } from '@/context/AppContext';
import { ManagementDashboardView } from '@/views/ManagementDashboardView';

const appMock = vi.hoisted(() => ({
  dashboardSubTab: 'sniffer' as DashboardSubTab,
  setDashboardSubTab: vi.fn(),
  activeUploadsCount: 0,
  failedUploadsCount: 0,
}));

vi.mock('@/context/AppContext', () => ({
  useApp: () => appMock,
}));

vi.mock('@/views/SnifferView', () => ({
  SnifferView: () => <div data-testid="mock-sniffer-view">Sniffer Panel</div>,
}));

vi.mock('@/views/UploaderView', () => ({
  UploaderView: () => <div data-testid="mock-uploader-view">Uploader Panel</div>,
}));

vi.mock('@/views/HistoryView', () => ({
  HistoryView: () => <div data-testid="mock-history-view">History Panel</div>,
}));

describe('ManagementDashboardView', () => {
  beforeEach(() => {
    appMock.dashboardSubTab = 'sniffer';
    appMock.setDashboardSubTab.mockReset();
    appMock.activeUploadsCount = 0;
    appMock.failedUploadsCount = 0;
  });

  it('renders dashboard sub-tabs and mounts the active sub-tab view', () => {
    render(<ManagementDashboardView />);

    expect(screen.getByRole('tablist', { name: 'Dashboard Navigation' })).toBeInTheDocument();
    expect(screen.getByRole('tab', { name: 'Sniffer' })).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByRole('tab', { name: 'Upload' })).toHaveAttribute('aria-selected', 'false');
    expect(screen.getByRole('tab', { name: 'History' })).toHaveAttribute('aria-selected', 'false');
    expect(screen.getByTestId('mock-sniffer-view')).toBeInTheDocument();
    expect(screen.queryByTestId('mock-uploader-view')).not.toBeInTheDocument();
  });

  it('calls setDashboardSubTab when initialSubTab is provided and when tabs are clicked', () => {
    render(<ManagementDashboardView initialSubTab="uploader" />);

    expect(appMock.setDashboardSubTab).toHaveBeenCalledWith('uploader');

    fireEvent.click(screen.getByRole('tab', { name: 'History' }));
    expect(appMock.setDashboardSubTab).toHaveBeenCalledWith('history');
  });

  it('displays active and failed upload count badges on the Upload tab', () => {
    appMock.dashboardSubTab = 'uploader';
    appMock.activeUploadsCount = 3;
    appMock.failedUploadsCount = 2;

    render(<ManagementDashboardView />);

    expect(screen.getByTestId('mock-uploader-view')).toBeInTheDocument();
    expect(screen.getByLabelText('3 active or queued uploads')).toHaveTextContent('3');
    expect(screen.getByLabelText('2 failed uploads')).toHaveTextContent('2');
  });

  it('renders HistoryView when dashboardSubTab is history', () => {
    appMock.dashboardSubTab = 'history';

    render(<ManagementDashboardView />);

    expect(screen.getByRole('tab', { name: 'History' })).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByTestId('mock-history-view')).toBeInTheDocument();
  });
});
