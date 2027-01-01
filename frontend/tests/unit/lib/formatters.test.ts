import { describe, expect, it } from 'vitest';
import {
  cleanFileName,
  formatBytes,
  formatDuration,
  formatETA,
  formatSpeed,
  getFileCategory,
  parseMediaInfo,
  stripLeadingChannelSpam,
} from '@/lib/formatters';

describe('formatters', () => {
  it('formatBytes handles edge cases and scales', () => {
    expect(formatBytes(0)).toBe('0 B');
    expect(formatBytes(-5)).toBe('0 B');
    expect(formatBytes(1024)).toBe('1 KB');
    expect(formatBytes(1024 * 1024 * 2.5, 1)).toBe('2.5 MB');
    expect(formatBytes(1024 ** 5)).toBe('1024 TB');
  });

  it('formatSpeed formats bytes/sec', () => {
    expect(formatSpeed(0)).toBe('0 KB/s');
    expect(formatSpeed(1024 * 512)).toBe('512 KB/s');
  });

  it('formatETA formats seconds, minutes, hours, and invalid values', () => {
    expect(formatETA(0)).toBe('--');
    expect(formatETA(Infinity)).toBe('--');
    expect(formatETA(45)).toBe('45s');
    expect(formatETA(125)).toBe('2m 5s');
    expect(formatETA(3660)).toBe('1h 1m');
  });

  it('formatDuration formats mm:ss and hh:mm:ss', () => {
    expect(formatDuration(0)).toBe('0:00');
    expect(formatDuration(75)).toBe('1:15');
    expect(formatDuration(3723)).toBe('1:02:03');
  });

  it('getFileCategory classifies common extensions', () => {
    expect(getFileCategory('movie.mkv')).toBe('video');
    expect(getFileCategory('song.flac')).toBe('audio');
    expect(getFileCategory('pic.webp')).toBe('photo');
    expect(getFileCategory('takeout.zip')).toBe('archive');
    expect(getFileCategory('notes.pdf')).toBe('document');
    expect(getFileCategory(undefined)).toBe('document');
  });

  it('stripLeadingChannelSpam strips stacked channel handles and promos', () => {
    expect(stripLeadingChannelSpam('@CineTamilOfficial - Madam Police S01E12')).toBe(
      'Madam Police S01E12',
    );
  });

  it('parseMediaInfo and cleanFileName parse movie and series filenames', () => {
    const info = parseMediaInfo('@MyChannel Celebrity Master Chef (2026) S01 EP29 1080p Tamil.mkv');
    expect(info.cleanTitle.toLowerCase()).toContain('celebrity master chef');
    expect(info.year).toBe('2026');
    expect(info.resolution).toBe('1080P');
    expect(info.season).toBe('S01');
    expect(info.episode).toBe('EP29');
    expect(cleanFileName(undefined)).toBe('File');
  });
});
