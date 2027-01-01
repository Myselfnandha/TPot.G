import { describe, expect, it } from 'vitest';
import type { CinemaVideo } from '@/types';
import {
  cleanSeriesTitle,
  draftWebSeriesBySeason,
  extractSeriesMetadata,
  formatMediaDate,
  isSeriesVideo,
  normalizeDateToSeconds,
  pickBestEpisodesPerNumber,
  type WebSeriesEpisode,
} from '@/lib/seriesDraftEngine';

function makeVideo(overrides: Partial<CinemaVideo> & { message_id: number; filename: string }): CinemaVideo {
  return {
    chat_id: -100999,
    size: 500 * 1024 * 1024,
    file_size: 500 * 1024 * 1024,
    duration: 2700,
    date: 1730764800,
    ...overrides,
  };
}

describe('seriesDraftEngine', () => {
  describe('formatMediaDate & normalizeDateToSeconds', () => {
    it('normalizes unix seconds, milliseconds, ISO strings, and invalid values', () => {
      expect(normalizeDateToSeconds(1730764800)).toBe(1730764800);
      expect(normalizeDateToSeconds(1730764800000)).toBe(1730764800);
      expect(normalizeDateToSeconds('2024-11-05T00:00:00Z')).toBeGreaterThan(1700000000);
      expect(normalizeDateToSeconds(undefined)).toBe(0);
      expect(normalizeDateToSeconds('not-a-date')).toBe(0);
    });

    it('formats valid dates and returns empty string for invalid/missing values', () => {
      expect(formatMediaDate(1730764800)).toMatch(/Nov\s+5,\s+2024|Nov\s+4,\s+2024/);
      expect(formatMediaDate(1730764800000)).toMatch(/Nov\s+5,\s+2024|Nov\s+4,\s+2024/);
      expect(formatMediaDate(undefined)).toBe('');
      expect(formatMediaDate('bad-date')).toBe('');
    });
  });

  describe('cleanSeriesTitle', () => {
    it('strips release noise, tags, years, spam prefixes, and trailing season tokens', () => {
      expect(cleanSeriesTitle('@MyChan.Dark.2017.1080p.NF.WEBRip.x265.HEVC.S01.mkv')).toBe('Dark');
      expect(cleanSeriesTitle('The.Boys.2019.Multi.Audio.Season 2.mkv')).toBe('The Boys');
      expect(cleanSeriesTitle('Show.Name.2024.1080p.WEB-DL.x265.mkv')).toBe('Show Name');
    });
  });

  describe('extractSeriesMetadata & isSeriesVideo', () => {
    it('extracts season and episode across common filename patterns', () => {
      const m1 = extractSeriesMetadata('Severance.S02E05.1080p.WEB-DL.mkv');
      expect(m1.isSeries).toBe(true);
      expect(m1.canonicalTitle).toBe('Severance');
      expect(m1.seasonNumber).toBe(2);
      expect(m1.episodeNumber).toBe(5);
      expect(m1.episodeLabel).toBe('S02E05');

      const m2 = extractSeriesMetadata('Show Name S01E(07) 720p.mkv');
      expect(m2.isSeries).toBe(true);
      expect(m2.seasonNumber).toBe(1);
      expect(m2.episodeNumber).toBe(7);

      const m3 = extractSeriesMetadata('Drama S03 Complete 1080p.mkv');
      expect(m3.isSeries).toBe(true);
      expect(m3.seasonNumber).toBe(3);
      expect(m3.episodeNumber).toBe(1);
    });

    it('rejects trailers/teasers even when they contain S01E01 patterns', () => {
      const trailer = makeVideo({ message_id: 1, filename: 'Awesome Show S01E01 Official Trailer 1080p.mkv' });
      expect(extractSeriesMetadata(trailer.filename).isSeries).toBe(false);
      expect(isSeriesVideo(trailer)).toBe(false);
    });

    it('recognizes explicit series metadata and series chat titles, but skips split movies', () => {
      expect(isSeriesVideo(makeVideo({ message_id: 1, filename: 'PlainName 03.mkv' }), 'My TV Series Channel')).toBe(true);
      expect(
        isSeriesVideo(makeVideo({ message_id: 2, filename: 'Epic Movie Part 2 1080p.mkv', is_series: true }))
      ).toBe(false);
      expect(
        isSeriesVideo(makeVideo({ message_id: 3, filename: 'Mystery.mkv', series_name: 'Mystery Show', season: 1 }))
      ).toBe(true);
    });
  });

  describe('pickBestEpisodesPerNumber', () => {
    it('keeps highest quality per (season, episode) and prefers activeVideo when provided', () => {
      const makeEp = (id: number, filename: string, size: number): WebSeriesEpisode => ({
        video: makeVideo({ message_id: id, filename, size, file_size: size }),
        canonicalTitle: 'Show',
        seasonNumber: 1,
        seasonLabel: 'Season 1',
        episodeNumber: 1,
        episodeLabel: 'S01E01',
        displayTitle: filename,
        releaseDate: 1700000000,
        formattedDate: 'Nov 14, 2023',
        durationFormatted: '45:00',
        sizeFormatted: '1 GB',
      });

      const ep720 = makeEp(1, 'Show S01E01 720p.mkv', 300);
      const ep1080 = makeEp(2, 'Show S01E01 1080p.mkv', 900);
      const ep4k = makeEp(3, 'Show S01E01 2160p.mkv', 2000);

      expect(pickBestEpisodesPerNumber([ep720, ep1080, ep4k]).map((e) => e.video.message_id)).toEqual([3]);
      expect(
        pickBestEpisodesPerNumber([ep720, ep1080, ep4k], { chat_id: -100999, message_id: 1 }).map(
          (e) => e.video.message_id
        )
      ).toEqual([1]);
    });
  });

  describe('draftWebSeriesBySeason', () => {
    it('clusters episodes by show and season, separates standalone videos, and sorts/filters', () => {
      const videos: CinemaVideo[] = [
        makeVideo({ message_id: 1, filename: 'Fallout.S01E02.1080p.mkv', date: 1710000200 }),
        makeVideo({ message_id: 2, filename: 'Fallout.S01E01.1080p.mkv', date: 1710000100 }),
        makeVideo({ message_id: 3, filename: 'fallout s02e01 1080p.mkv', date: 1720000100 }),
        makeVideo({ message_id: 4, filename: 'Andor S01E01 1080p.mkv', date: 1690000000 }),
        makeVideo({ message_id: 5, filename: 'Interstellar 2014 1080p.mkv', date: 1600000000 }),
        makeVideo({ message_id: 6, filename: 'Fallout S01 Official Teaser.mkv', date: 1705000000 }),
      ];

      const { drafts, standaloneVideos } = draftWebSeriesBySeason(videos, {
        seriesSortBy: 'episodes-desc',
        episodeSortBy: 'episode-asc',
      });

      expect(standaloneVideos.map((v) => v.message_id)).toEqual([5, 6]);
      expect(drafts).toHaveLength(2);
      expect(drafts[0].seriesTitle).toBe('Fallout');
      expect(drafts[0].totalSeasons).toBe(2);
      expect(drafts[0].totalEpisodes).toBe(3);
      expect(drafts[0].seasons[0].episodes.map((e) => e.episodeNumber)).toEqual([1, 2]);

      const filtered = draftWebSeriesBySeason(videos, { filterQuery: 'andor' });
      expect(filtered.drafts).toHaveLength(1);
      expect(filtered.drafts[0].seriesTitle).toBe('Andor');
    });
  });
});
