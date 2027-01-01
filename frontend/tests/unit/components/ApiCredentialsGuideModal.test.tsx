import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { ApiCredentialsGuideModal } from '@/components/ApiCredentialsGuideModal';

describe('ApiCredentialsGuideModal', () => {
  it('renders nothing when closed', () => {
    render(<ApiCredentialsGuideModal open={false} onOpenChange={vi.fn()} />);
    expect(screen.queryByText(/How to get API ID/i)).not.toBeInTheDocument();
  });

  it('renders all setup steps, external link, local storage note, and closes on "Got it"', () => {
    const onOpenChange = vi.fn();
    render(<ApiCredentialsGuideModal open onOpenChange={onOpenChange} />);

    expect(screen.getByText(/How to get API ID & API Hash/i)).toBeInTheDocument();
    expect(screen.getByText('Open my.telegram.org')).toBeInTheDocument();
    expect(screen.getByText('Sign in with your Telegram phone number')).toBeInTheDocument();
    expect(screen.getByText('Select API development tools')).toBeInTheDocument();
    expect(screen.getByText('Create a new app')).toBeInTheDocument();
    expect(screen.getByText('Copy your API ID and API Hash')).toBeInTheDocument();
    expect(screen.getByText('Stored locally only')).toBeInTheDocument();

    const link = screen.getByRole('link', { name: /https:\/\/my\.telegram\.org/i });
    expect(link).toHaveAttribute('href', 'https://my.telegram.org');
    expect(link).toHaveAttribute('target', '_blank');
    expect(link).toHaveAttribute('rel', 'noopener noreferrer');

    fireEvent.click(screen.getByRole('button', { name: 'Got it' }));
    expect(onOpenChange).toHaveBeenCalledWith(false);
  });
});
