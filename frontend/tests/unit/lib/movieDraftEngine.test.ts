import { describe, expect, it } from 'vitest';
import type { CinemaVideo } from '@/types';
import {
  cleanCanonicalMovieTitle,
  draftMoviesByFranchiseAndYear,
  extractMovieMetadata,
  getMovieQualityScore,
} from '@/lib/movieDraftEngine';

function makeVideo(overrides: Partial<CinemaVideo> & { message_id: number; filename: string }): CinemaVideo {
  return {
    chat_id: -100123456,
    size: 1024 * 1024 * 500,
    file_size: 1024 * 1024 * 500,
    duration: 7200,
    date: 1700000000,
    ...overrides,
  };
}

describe('movieDraftEngine', () => {
  describe('getMovieQualityScore', () => {
    it('ranks 4K > 1080p > 720p > 480p and BluRay > WEB-DL > HDRip', () => {
      const uhd = getMovieQualityScore(makeVideo({ message_id: 1, filename: 'Movie.2160p.BluRay.mkv' }));
      const fhdRemux = getMovieQualityScore(makeVideo({ message_id: 2, filename: 'Movie.1080p.REMUX.mkv' }));
      const fhdWeb = getMovieQualityScore(makeVideo({ message_id: 3, filename: 'Movie.1080p.WEB-DL.mkv' }));
      const hd = getMovieQualityScore(makeVideo({ message_id: 4, filename: 'Movie.720p.HDRip.mkv' }));
      const sd = getMovieQualityScore(makeVideo({ message_id: 5, filename: 'Movie.480p.mkv' }));

      expect(uhd).toBeGreaterThan(fhdRemux);
      expect(fhdRemux).toBeGreaterThan(fhdWeb);
      expect(fhdWeb).toBeGreaterThan(hd);
      expect(hd).toBeGreaterThan(sd);
    });

    it('uses file size as tie-breaker within same resolution and source', () => {
      const bigger = getMovieQualityScore(
        makeVideo({ message_id: 1, filename: 'A.1080p.WEB-DL.mkv', size: 2_000_000_000, file_size: 2_000_000_000 })
      );
      const smaller = getMovieQualityScore(
        makeVideo({ message_id: 2, filename: 'A.1080p.WEB-DL.mkv', size: 1_000_000_000, file_size: 1_000_000_000 })
      );
      expect(bigger).toBeGreaterThan(smaller);
    });
  });

  describe('cleanCanonicalMovieTitle', () => {
    it('strips release spam and extracts normalized title + year group key', () => {
      const parsed = cleanCanonicalMovieTitle('@TamilMV - Vikram 2022 1080p WEB-DL x265 HEVC DDP Atmos.mkv');
      expect(parsed.year).toBe(2022);
      expect(parsed.displayTitle).toBe('Vikram (2022)');
      expect(parsed.groupKey).toBe('vikram__2022');
    });

    it('handles titles without release years', () => {
      const parsed = cleanCanonicalMovieTitle('Classic_Film_HD_x264.mp4');
      expect(parsed.year).toBeUndefined();
      expect(parsed.groupKey).toMatch(/__na$/);
    });

    it('strips WEB-DL even when underscores/hyphens normalize to spaces', () => {
      const parsed = cleanCanonicalMovieTitle('Movie_Name_2024_1080p_WEB_DL_x265.mkv');
      expect(parsed.displayTitle).toBe('Movie Name (2024)');
      expect(parsed.displayTitle).not.toMatch(/web[\s._-]*dl/i);
    });
  });

  describe('extractMovieMetadata', () => {
    it('extracts year, part number (numeric and roman), and franchise root', () => {
      const part2 = extractMovieMetadata('Dune Part 2 2024 1080p BluRay.mkv');
      expect(part2.year).toBe(2024);
      expect(part2.partNumber).toBe(2);
      expect(part2.franchiseTitle.toLowerCase()).toBe('dune');

      const roman = extractMovieMetadata('Godfather Part II 1974 BluRay.mkv');
      expect(roman.year).toBe(1974);
      expect(roman.partNumber).toBe(2);
      expect(roman.franchiseTitle.toLowerCase()).toBe('godfather');
    });

    it('splits franchise title on colon or dash separator', () => {
      const colon = extractMovieMetadata('Matrix: Reloaded 2003 1080p.mkv');
      expect(colon.franchiseTitle.toLowerCase()).toBe('matrix');
      expect(colon.year).toBe(2003);

      const trailing = extractMovieMetadata('Avatar 2 2022 2160p.mkv');
      expect(trailing.franchiseTitle.toLowerCase()).toBe('avatar');
      expect(trailing.partNumber).toBe(2);

      const webDl = extractMovieMetadata('Signal_WEB_DL_2024_1080p.mkv');
      expect(webDl.franchiseTitle).not.toMatch(/web[\s._-]*dl/i);
    });
  });

  describe('draftMoviesByFranchiseAndYear', () => {
    it('excludes series videos, detects franchises, groups by year, and deduplicates title groups by quality', () => {
      const videos: CinemaVideo[] = [
        makeVideo({ message_id: 1, filename: 'John Wick 2014 720p HDRip.mkv', date: 1700000100 }),
        makeVideo({ message_id: 2, filename: 'John Wick: Chapter 2 2017 1080p BluRay.mkv', date: 1700000200 }),
        makeVideo({ message_id: 3, filename: 'John Wick 2014 2160p BluRay.mkv', date: 1700000300, size: 5_000_000_000, file_size: 5_000_000_000 }),
        makeVideo({ message_id: 4, filename: 'Love Story 2021 1080p.mkv', date: 1650000000 }),
        makeVideo({ message_id: 5, filename: 'Love Actually 2003 1080p.mkv', date: 1600000000 }),
        makeVideo({ message_id: 6, filename: 'Breaking Bad S01E01 1080p.mkv', date: 1700000500 }),
      ];

      const result = draftMoviesByFranchiseAndYear(videos);

      // Series episode excluded
      expect(result.allMovieDrafts.some((m) => m.video.message_id === 6)).toBe(false);
      expect(result.allMovieDrafts).toHaveLength(5);

      // John Wick grouped as a franchise, generic "Love" root NOT merged
      const wickFranchise = result.franchises.find((f) => f.collectionTitle.toLowerCase().includes('john wick'));
      expect(wickFranchise).toBeDefined();
      expect(wickFranchise?.totalMovies).toBe(3);
      expect(result.franchises.some((f) => f.collectionTitle.toLowerCase().startsWith('love'))).toBe(false);

      // Title group keeps 4K version as lead movie
      const wick2014 = result.movieTitleGroups.find((g) => g.collectionTitle === 'John Wick (2014)');
      expect(wick2014).toBeDefined();
      expect(wick2014?.movies[0].video.message_id).toBe(3);

      // Year collections created
      expect(result.yearCollections.some((y) => y.collectionTitle === '2014 Movies')).toBe(true);
      expect(result.yearCollections.some((y) => y.collectionTitle === '2017 Movies')).toBe(true);
    });

    it('supports sorting and filterQuery', () => {
      const videos: CinemaVideo[] = [
        makeVideo({ message_id: 1, filename: 'Alpha 2020 1080p.mkv', date: 1600000000, size: 100 }),
        makeVideo({ message_id: 2, filename: 'Zulu 2024 1080p.mkv', date: 1700000000, size: 900 }),
      ];

      const byTitle = draftMoviesByFranchiseAndYear(videos, { sortBy: 'title-asc' });
      expect(byTitle.movieTitleGroups.map((g) => g.collectionTitle)).toEqual(['Alpha (2020)', 'Zulu (2024)']);

      const bySize = draftMoviesByFranchiseAndYear(videos, { sortBy: 'size-desc' });
      expect(bySize.movieTitleGroups[0].collectionTitle).toBe('Zulu (2024)');

      const filtered = draftMoviesByFranchiseAndYear(videos, { filterQuery: 'alpha' });
      expect(filtered.movieTitleGroups).toHaveLength(1);
      expect(filtered.movieTitleGroups[0].collectionTitle).toBe('Alpha (2020)');
    });
  });
});
