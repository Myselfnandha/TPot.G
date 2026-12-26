CREATE TABLE IF NOT EXISTS error_groups (
  fingerprint TEXT PRIMARY KEY,
  platform TEXT,
  component TEXT,
  error_code TEXT,
  level TEXT,
  sample_message TEXT,
  sample_stack TEXT,
  occurrences INTEGER DEFAULT 1,
  status TEXT DEFAULT 'pending',
  pr_url TEXT,
  pr_note TEXT,
  first_seen_at TEXT,
  last_seen_at TEXT,
  app_version TEXT
);

CREATE TABLE IF NOT EXISTS log_samples (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  fingerprint TEXT,
  install_id TEXT,
  platform TEXT,
  app_version TEXT,
  flavor TEXT,
  level TEXT,
  component TEXT,
  error_code TEXT,
  message TEXT,
  stack TEXT,
  context_info TEXT,
  meta TEXT,
  created_at TEXT
);

CREATE INDEX IF NOT EXISTS idx_error_groups_status_last_seen
  ON error_groups (status, last_seen_at);

CREATE INDEX IF NOT EXISTS idx_log_samples_fingerprint_created
  ON log_samples (fingerprint, created_at);
