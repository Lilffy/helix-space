import sqlite3
from contextlib import contextmanager
from pathlib import Path


SCHEMA = """
CREATE TABLE IF NOT EXISTS audio_units (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    original_filename TEXT NOT NULL,
    stored_filename TEXT NOT NULL UNIQUE,
    mime_type TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    created_at TEXT NOT NULL,
    material_type TEXT NOT NULL DEFAULT 'general' CHECK(material_type IN ('general','cet4','cet6','gaokao','practice','talk'))
);
CREATE TABLE IF NOT EXISTS segments (
    id TEXT PRIMARY KEY,
    audio_unit_id TEXT NOT NULL REFERENCES audio_units(id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    start_time REAL NOT NULL CHECK(start_time >= 0),
    end_time REAL NOT NULL CHECK(end_time > start_time),
    question_start INTEGER,
    question_end INTEGER,
    title TEXT NOT NULL DEFAULT '',
    kind TEXT NOT NULL DEFAULT 'material' CHECK(kind IN ('material','exam_intro','section_intro')),
    lead_in_seconds REAL NOT NULL DEFAULT 1 CHECK(lead_in_seconds >= 0 AND lead_in_seconds <= 5),
    part TEXT NOT NULL DEFAULT 'whole' CHECK(part IN ('whole','body','prompt','question'))
);
CREATE TABLE IF NOT EXISTS question_markers (
    id TEXT PRIMARY KEY,
    audio_unit_id TEXT NOT NULL REFERENCES audio_units(id) ON DELETE CASCADE,
    segment_id TEXT REFERENCES segments(id) ON DELETE SET NULL,
    question_number INTEGER NOT NULL,
    time REAL NOT NULL CHECK(time >= 0)
);
CREATE TABLE IF NOT EXISTS transcript_words (
    id INTEGER PRIMARY KEY,
    audio_unit_id TEXT NOT NULL REFERENCES audio_units(id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    word TEXT NOT NULL,
    start_time REAL NOT NULL CHECK(start_time >= 0),
    end_time REAL NOT NULL CHECK(end_time >= start_time)
);
CREATE TABLE IF NOT EXISTS edit_queues (
    audio_unit_id TEXT PRIMARY KEY REFERENCES audio_units(id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS edit_queue_items (
    audio_unit_id TEXT NOT NULL REFERENCES edit_queues(audio_unit_id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    segment_id TEXT NOT NULL REFERENCES segments(id) ON DELETE CASCADE,
    PRIMARY KEY (audio_unit_id, position),
    UNIQUE (audio_unit_id, segment_id)
);
CREATE TABLE IF NOT EXISTS muse_jobs (
    id TEXT PRIMARY KEY,
    audio_unit_id TEXT NOT NULL REFERENCES audio_units(id) ON DELETE CASCADE,
    status TEXT NOT NULL,
    options TEXT NOT NULL,
    error TEXT,
    created_at TEXT NOT NULL
);
"""


class Database:
    def __init__(self, path: Path):
        self.path = path
        with self.connect() as connection:
            connection.executescript(SCHEMA)
            unit_columns = {row['name'] for row in connection.execute('PRAGMA table_info(audio_units)')}
            if 'material_type' not in unit_columns:
                connection.execute("ALTER TABLE audio_units ADD COLUMN material_type TEXT NOT NULL DEFAULT 'general' CHECK(material_type IN ('general','cet4','cet6','gaokao','practice','talk'))")
            columns = {row['name'] for row in connection.execute('PRAGMA table_info(segments)')}
            for name, definition in {
                'title': "TEXT NOT NULL DEFAULT ''",
                'kind': "TEXT NOT NULL DEFAULT 'material' CHECK(kind IN ('material','exam_intro','section_intro'))",
                'lead_in_seconds': 'REAL NOT NULL DEFAULT 1 CHECK(lead_in_seconds >= 0 AND lead_in_seconds <= 5)',
                'part': "TEXT NOT NULL DEFAULT 'whole' CHECK(part IN ('whole','body','prompt','question'))",
            }.items():
                if name not in columns:
                    connection.execute(f'ALTER TABLE segments ADD COLUMN {name} {definition}')

    @contextmanager
    def connect(self):
        connection = sqlite3.connect(self.path)
        connection.row_factory = sqlite3.Row
        connection.execute("PRAGMA foreign_keys = ON")
        try:
            with connection:
                yield connection
        finally:
            connection.close()
