import { describe, expect, it } from 'vitest';
import { CINEMA_CARD_DENSITY_STYLES } from '@/components/media/cinemaCardStyles';

describe('CINEMA_CARD_DENSITY_STYLES', () => {
  it('defines fit, dense, and large density presets', () => {
    expect(Object.keys(CINEMA_CARD_DENSITY_STYLES).sort()).toEqual(['dense', 'fit', 'large']);
  });

  it('includes all required style slot keys for every density', () => {
    const requiredKeys = ['body', 'title', 'actionRow', 'actionBtn', 'actionIcon', 'moreBtn'];
    for (const preset of Object.values(CINEMA_CARD_DENSITY_STYLES)) {
      for (const key of requiredKeys) {
        expect(preset[key as keyof typeof preset]).toBeTruthy();
        expect(typeof preset[key as keyof typeof preset]).toBe('string');
      }
    }
  });

  it('uses progressively roomier padding from fit to large', () => {
    expect(CINEMA_CARD_DENSITY_STYLES.fit.body).toContain('p-1.5');
    expect(CINEMA_CARD_DENSITY_STYLES.dense.body).toContain('p-2');
    expect(CINEMA_CARD_DENSITY_STYLES.large.body).toContain('p-2.5');
  });
});
