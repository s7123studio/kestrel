-- Kestrel Anonymous Device Compatibility Matrix Schema (Cloudflare D1 / SQLite)
-- Zero PII: no IMEI, no serial, no plaintext IP, no user identifiers.

CREATE TABLE IF NOT EXISTS compat_reports (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  device_model TEXT NOT NULL,
  soc_gpu TEXT NOT NULL,
  android_sdk INTEGER NOT NULL,
  page_size INTEGER NOT NULL,
  engine_tier TEXT NOT NULL,
  doctor_grade TEXT NOT NULL,
  avf_supported INTEGER NOT NULL DEFAULT 0,
  turnip_active INTEGER NOT NULL DEFAULT 0,
  app_version TEXT NOT NULL,
  verified_count INTEGER NOT NULL DEFAULT 1,
  maintainer_verified INTEGER NOT NULL DEFAULT 0,
  first_seen_at TEXT NOT NULL,
  last_seen_at TEXT NOT NULL,
  UNIQUE(device_model, android_sdk, engine_tier, app_version)
);

CREATE INDEX IF NOT EXISTS idx_compat_public
  ON compat_reports(verified_count DESC, last_seen_at DESC);

-- Version-scoped anonymous vote deduplication (prevents same install inflating verified_count for same version)
CREATE TABLE IF NOT EXISTS vote_dedup (
  dedup_hash TEXT PRIMARY KEY,
  created_at TEXT NOT NULL
);
