import { describe, expect, it, vi, beforeEach } from 'vitest';
import { scrollRightSideToTop } from '@/lib/scrollUtils';

describe('scrollRightSideToTop', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
    window.scrollTo = vi.fn();
    document.documentElement.scrollTo = vi.fn();
    document.body.scrollTo = vi.fn();
  });

  it('resets window, document, main, and cinema containers', () => {
    const main = document.createElement('main');
    main.scrollTo = vi.fn();
    const catalog = document.createElement('div');
    catalog.id = 'cinema-files-catalog';
    catalog.scrollTo = vi.fn();
    const container = document.createElement('div');
    container.id = 'cinema-view-container';
    Object.defineProperty(container, 'scrollTop', { value: 120, writable: true });
    container.scrollTo = vi.fn();

    document.body.append(main, catalog, container);

    scrollRightSideToTop(true);

    expect(window.scrollTo).toHaveBeenCalledWith({ top: 0, behavior: 'smooth' });
    expect(main.scrollTo).toHaveBeenCalledWith({ top: 0, behavior: 'smooth' });
    expect(catalog.scrollTo).toHaveBeenCalledWith({ top: 0, behavior: 'smooth' });
    expect(container.scrollTo).toHaveBeenCalledWith({ top: 0, behavior: 'smooth' });
  });

  it('uses auto behavior when smooth is false', () => {
    scrollRightSideToTop(false);
    expect(window.scrollTo).toHaveBeenCalledWith({ top: 0, behavior: 'auto' });
  });
});
