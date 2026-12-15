# PocketServer Server (NestStore by default) 1.35.2

PocketServer turns an old phone (Termux) or a Linux box on your LAN
into a configurable home server: NestStore by default (Drive/gallery, automatic uploads, backups and
lightweight on-demand services (Notes, Voice, Assistant, Sensors),
each in its own directory/port with its own token, started only
when consulted and stopped when idle. Music, Documents and Backups
are NestStore features, not separate services. No router opening,
no cloud, no root. The LAN web UI is complementary, not a full
equivalent of the Android app.

## Timeline index (1.28.0, no schema change)

`GET /api/timeline/index` (alias `/api/v1/timeline/index`,
authenticated, drive scope) returns the full scrubber range in one
lightweight aggregation: `{ok,total,min_at,max_at,tz_offset_minutes,
sections:[{year,month,count,min_at,max_at,offset,cursor}]}` with
descending month/year sections (month 1-12), cumulative `offset`
and a `cursor` ready for `GET /api/timeline?cursor=...` starting
exactly at the section (synthetic cursor over its `max_at`). Same
filters as the timeline (`q`/`search`, `favorite`, `motion`, `type`,
`folder_id`/`folder`, `album_id`/`album`, `trashed`; live only by
default, now also on `GET /api/timeline`); `limit`/`cursor` ignored.
Sections are UTC unless `tz_offset_minutes` (fixed client offset, no
DST). Strong ETag (SHA-256 of the body) with `If-None-Match` -> 304
and `Cache-Control: private, no-cache`.

## Motion photos (1.27.0, schema v15)

Bounded detection of the embedded MP4 (GCamera MotionPhoto/
MicroVideo XMP, Samsung SEF, Oppo/realme) without touching the
original; `is_motion`/`motion_offset`/`motion_length`/
`motion_duration_ms` in the API, idempotent background backfill
at startup per SHA-256, detection on upload completion,
`GET /api/files/{id}/motion` with Range over the slice
(`?download=1` attachment), `motion=1` filter and
"motion"/"foto en movimiento" search terms, columns preserved
in backups, badge/play in the web UI.

## Experience + languages (1.26.0, block 5)

- Home by services and aggregated global search:
  `GET /api/experience/home`, `GET /api/experience/search`
  (plus `/api/v1` aliases) across files, services, notes,
  documents and music. Read-only; notes are read from the service
  data directory without starting the service.
- Spanish/English throughout the main surfaces from a single
  catalog (`redmi_drive/i18n.py`, `GET /api/i18n`) with Spanish
  fallback; `?lang=` wins over `Accept-Language`. Local date,
  number and size formats and plurals; API errors keep the original
  message and add `error_localized`.
- Web UI: persistent System/Español/English selector, home by
  services, global search, high-contrast toggle and accessibility
  (skip link, aria-live, visible focus, ≥48px targets, large-font
  friendly). Guest/share pages are localized too.
- Unauthenticated experience/i18n requests return 401.

Spanish documentation: `README.md`. Reliability (guided external
backup with evidence, periodic integrity, restore rehearsal,
health/alerts, verified migration, SD/USB expansion plan) shipped
in 1.25.0; the service catalog in 1.24.0.
