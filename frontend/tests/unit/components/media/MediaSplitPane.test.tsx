import React from 'react';
import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { MediaSplitPane } from '@/components/media/MediaSplitPane';

describe('MediaSplitPane', () => {
  it('renders leftHeader, leftItems, and rightContent', () => {
    render(
      <MediaSplitPane
        leftHeader={<span>Header</span>}
        leftItems={<span>Item 1</span>}
        rightContent={<span>Right Body</span>}
      />,
    );

    expect(screen.getByText('Header')).toBeInTheDocument();
    expect(screen.getByText('Item 1')).toBeInTheDocument();
    expect(screen.getByText('Right Body')).toBeInTheDocument();
  });

  it('switches classes based on fillHeight', () => {
    const { container, rerender } = render(
      <MediaSplitPane
        leftHeader="H"
        leftItems="L"
        rightContent="R"
        fillHeight
      />,
    );
    expect(container.firstElementChild?.className).toContain('lg:overflow-hidden');

    rerender(
      <MediaSplitPane
        leftHeader="H"
        leftItems="L"
        rightContent="R"
        fillHeight={false}
      />,
    );
    expect(container.firstElementChild?.className).not.toContain('lg:overflow-hidden');
  });

  it('forwards rightPaneRef and resets scrollTop when resetScrollKey changes', () => {
    const ref = React.createRef<HTMLDivElement>();
    const { rerender } = render(
      <MediaSplitPane
        leftHeader="H"
        leftItems="L"
        rightContent="R"
        resetScrollKey="series-1"
        rightPaneRef={ref}
      />,
    );

    expect(ref.current).toBeInstanceOf(HTMLDivElement);
    if (ref.current) {
      ref.current.scrollTop = 240;
      expect(ref.current.scrollTop).toBe(240);
    }

    rerender(
      <MediaSplitPane
        leftHeader="H"
        leftItems="L"
        rightContent="R"
        resetScrollKey="series-2"
        rightPaneRef={ref}
      />,
    );

    expect(ref.current?.scrollTop).toBe(0);
  });
});
