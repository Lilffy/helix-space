import io
import math
import shutil
import struct
import subprocess
import tempfile
import unittest
import wave
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient

from app.main import create_app
from app.segments import audio_duration, silence_segments


class SegmentTests(unittest.TestCase):
    def setUp(self):
        root = Path(__file__).resolve().parent.parent / "test-results"
        root.mkdir(exist_ok=True)
        self.temp = tempfile.TemporaryDirectory(dir=root)
        self.directory = Path(self.temp.name)
        self.client = TestClient(create_app(self.directory))
        output = io.BytesIO()
        with wave.open(output, "wb") as audio:
            audio.setnchannels(1)
            audio.setsampwidth(2)
            audio.setframerate(8000)
            audio.writeframes(b"\x00\x00" * 8000 * 30)
        self.unit = self.client.post("/api/audio-units", files={"file": ("unit.wav", output.getvalue(), "audio/wav")}).json()
        self.route = f"/api/audio-units/{self.unit['id']}"
        self.duration_patch = patch("app.main.audio_duration", return_value=30.0)
        self.duration_patch.start()

    def tearDown(self):
        self.duration_patch.stop()
        self.client.close()
        self.temp.cleanup()

    def add(self, start=0, end=10, **extra):
        return self.client.post(f"{self.route}/segments", json={"start_time": start, "end_time": end, **extra})

    def test_crud_chronology_and_persistence(self):
        self.assertEqual(self.add(15, 25).status_code, 201)
        response = self.add(0, 10, question_start=1, question_end=3)
        self.assertEqual(response.status_code, 201)
        segments = response.json()["segments"]
        self.assertEqual([segment["start_time"] for segment in segments], [0, 15])
        self.assertEqual([segment["position"] for segment in segments], [0, 1])
        first_id = segments[0]["id"]
        changed = self.client.patch(f"{self.route}/segments/{first_id}", json={"start_time": 1, "end_time": 12}).json()
        self.assertEqual(changed["segments"][0]["id"], first_id)
        with TestClient(create_app(self.directory)) as reopened:
            self.assertEqual(reopened.get(self.route).json()["segments"][0]["start_time"], 1)
        response = self.client.delete(f"{self.route}/segments/{first_id}")
        self.assertEqual(len(response.json()["segments"]), 1)
        self.assertEqual(response.json()["segments"][0]["position"], 0)

    def test_invalid_ranges_and_foreign_segment(self):
        self.add(0, 10)
        for start, end in [(-1, 1), (5, 5), (5, 3), (9, 12), (20, 31)]:
            self.assertEqual(self.add(start, end).status_code, 422)
        for extra in [{"question_start": 1}, {"question_start": 3, "question_end": 2}, {"question_start": True, "question_end": 3}]:
            self.assertEqual(self.add(15, 20, **extra).status_code, 422)
        self.assertEqual(self.client.delete(f"{self.route}/segments/not-owned").status_code, 404)
        self.assertEqual(self.client.patch(f"{self.route}/segments/not-owned", json={"start_time": 15, "end_time": 20}).status_code, 404)
        self.assertEqual(len(self.client.get(self.route).json()["segments"]), 1)

    def test_import_markers_and_atomic_rollback(self):
        document = {"segments": [
            {"start_time": 0, "end_time": 15, "question_start": 1, "question_end": 3},
            {"start_time": 15, "end_time": 30, "question_start": 4, "question_end": 5},
        ], "question_markers": [{"question_number": 1, "time": 10}, {"question_number": 4, "time": 15}]}
        response = self.client.put(f"{self.route}/segments", json=document)
        self.assertEqual(response.status_code, 200)
        original = response.json()
        self.assertEqual(original["question_markers"][1]["segment_id"], original["segments"][1]["id"])
        document["question_markers"][1]["question_number"] = 2
        self.assertEqual(self.client.put(f"{self.route}/segments", json=document).status_code, 422)
        self.assertEqual(self.client.get(self.route).json(), original)
        document["question_markers"] = [{"question_number": 1, "time": 16}, {"question_number": 1, "time": 20}]
        self.assertEqual(self.client.put(f"{self.route}/segments", json=document).status_code, 422)
        self.assertEqual(self.client.get(self.route).json(), original)
        self.assertEqual(self.client.put(f"{self.route}/segments", json={"segments": []}).status_code, 422)

    def test_marker_assignment_on_edit_and_delete(self):
        document = {"segments": [{"start_time": 0, "end_time": 20}], "question_markers": [{"question_number": 1, "time": 12}]}
        unit = self.client.put(f"{self.route}/segments", json=document).json()
        segment_id = unit["segments"][0]["id"]
        changed = self.client.patch(f"{self.route}/segments/{segment_id}", json={"start_time": 0, "end_time": 10}).json()
        self.assertIsNone(changed["question_markers"][0]["segment_id"])
        added = self.add(10, 20).json()
        self.assertEqual(added["question_markers"][0]["segment_id"], added["segments"][1]["id"])
        self.client.delete(self.route)
        from app.database import Database
        with Database(self.directory / "helix.sqlite3").connect() as connection:
            self.assertEqual(connection.execute("SELECT COUNT(*) FROM segments").fetchone()[0], 0)
            self.assertEqual(connection.execute("SELECT COUNT(*) FROM question_markers").fetchone()[0], 0)

    def test_processing_errors_do_not_replace_segments(self):
        original = self.add().json()["segments"]
        with patch("app.segments.shutil.which", return_value=None):
            self.assertEqual(self.client.post(f"{self.route}/segments/detect").status_code, 503)
        with patch("app.segments.subprocess.run", side_effect=subprocess.TimeoutExpired("ffmpeg", 180)):
            self.assertEqual(self.client.post(f"{self.route}/segments/detect").status_code, 504)
        self.assertEqual(self.client.get(self.route).json()["segments"], original)

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_real_silence_detection_preview_and_clip(self):
        # Eight seconds of tone, two seconds of silence, then eight seconds of tone.
        source = self.directory / "tone.wav"
        with wave.open(str(source), "wb") as audio:
            audio.setnchannels(1); audio.setsampwidth(2); audio.setframerate(8000)
            audio.writeframes(b"".join(struct.pack("<h", 0 if 8 <= i / 8000 < 10 else int(8000 * math.sin(2 * math.pi * 440 * i / 8000))) for i in range(18 * 8000)))
        self.assertAlmostEqual(audio_duration(source), 18)
        document = silence_segments(source, 18)
        self.assertEqual(len(document.segments), 2)
        self.assertAlmostEqual(document.segments[0].end_time, 9, places=2)
        self.assertIsNone(document.segments[0].question_start)
        original = self.add(1, 3).json()["segments"]
        preview = self.client.post(f"{self.route}/segments/detect")
        self.assertEqual(preview.status_code, 200)
        self.assertEqual(self.client.get(self.route).json()["segments"], original)
        clip = self.client.get(f"{self.route}/segments/{original[0]['id']}/audio")
        self.assertEqual(clip.status_code, 200)
        with wave.open(io.BytesIO(clip.content), "rb") as audio:
            self.assertAlmostEqual(audio.getnframes() / audio.getframerate(), 3)
        self.assertEqual(list((self.directory / "clips").iterdir()), [])

    def test_lead_in_clamping_and_logical_ownership(self):
        unit = self.client.put(f'{self.route}/segments', json={
            'segments': [{'start_time': 0, 'end_time': 10, 'kind': 'section_intro', 'title': 'Section A'},
                         {'start_time': 10, 'end_time': 30, 'question_start': 1, 'question_end': 2}],
            'question_markers': [{'question_number': 1, 'time': 9.5}, {'question_number': 2, 'time': 10.5}],
        }).json()
        self.assertEqual(unit['segments'][0]['playback_start_time'], 0)
        self.assertEqual(unit['segments'][1]['playback_start_time'], 9)
        self.assertIsNone(unit['question_markers'][0]['segment_id'])
        self.assertEqual(unit['question_markers'][1]['segment_id'], unit['segments'][1]['id'])
        route = f"{self.route}/segments/{unit['segments'][1]['id']}"
        for _ in range(2):
            unit = self.client.patch(route, json={'start_time': 10, 'end_time': 30, 'lead_in_seconds': 1}).json()
            self.assertEqual(unit['segments'][1]['start_time'], 10)
            self.assertEqual(unit['segments'][1]['playback_start_time'], 9)
        unit = self.client.patch(route, json={'start_time': 10, 'end_time': 30, 'lead_in_seconds': 0}).json()
        self.assertEqual(unit['segments'][1]['playback_start_time'], 10)
        self.assertEqual(self.add(0, 1, kind='exam_intro', question_start=1, question_end=1).status_code, 422)
        self.assertEqual(self.add(0, 1, lead_in_seconds=-1).status_code, 422)

    def test_legacy_segment_schema_migration_preserves_data(self):
        from contextlib import closing
        import sqlite3
        from app.database import Database
        legacy = self.directory / 'legacy.sqlite3'
        with closing(sqlite3.connect(legacy)) as connection, connection:
            connection.execute('CREATE TABLE segments (id TEXT PRIMARY KEY, audio_unit_id TEXT, position INTEGER, start_time REAL, end_time REAL, question_start INTEGER, question_end INTEGER)')
            connection.execute("INSERT INTO segments VALUES ('old','unit',0,0.5,10,1,2)")
        database = Database(legacy)
        with database.connect() as connection:
            row = dict(connection.execute("SELECT * FROM segments WHERE id='old'").fetchone())
        self.assertEqual((row['start_time'], row['end_time'], row['question_start']), (0.5, 10, 1))
        self.assertEqual((row['title'], row['kind'], row['lead_in_seconds']), ('', 'material', 1))
        self.assertEqual(row['part'], 'whole')

    def test_part_constraints_and_question_marker_ownership(self):
        for extra in [
            {'part': 'body', 'question_start': 1, 'question_end': 2},
            {'part': 'prompt', 'question_start': 1, 'question_end': 1},
            {'part': 'question'},
            {'part': 'question', 'question_start': 1, 'question_end': 2},
            {'part': 'body', 'kind': 'exam_intro'},
            {'part': 'invalid'},
        ]:
            self.assertEqual(self.add(0, 1, **extra).status_code, 422)
        document = {
            'segments': [{'start_time': 0, 'end_time': 5, 'part': 'body'},
                         {'start_time': 5, 'end_time': 10, 'part': 'prompt'},
                         {'start_time': 10, 'end_time': 20, 'part': 'question', 'question_start': 3, 'question_end': 3}],
            'question_markers': [{'question_number': 1, 'time': 1}, {'question_number': 2, 'time': 6}, {'question_number': 3, 'time': 10}],
        }
        response = self.client.put(f'{self.route}/segments', json=document)
        self.assertEqual(response.status_code, 200)
        unit = response.json()
        self.assertEqual([marker['segment_id'] for marker in unit['question_markers']], [None, None, unit['segments'][2]['id']])
        exported = {'segments': [{key: segment[key] for key in document['segments'][index]} for index, segment in enumerate(unit['segments'])],
                    'question_markers': document['question_markers']}
        imported = self.client.put(f'{self.route}/segments', json=exported)
        self.assertEqual(imported.status_code, 200)
        segment = imported.json()['segments'][2]
        changed = self.client.patch(f"{self.route}/segments/{segment['id']}", json={'start_time': 10, 'end_time': 21, 'part': 'question', 'question_start': 3, 'question_end': 3})
        self.assertEqual(changed.status_code, 200)
        self.assertEqual(changed.json()['segments'][2]['part'], 'question')
        self.assertEqual(changed.json()['question_markers'][2]['segment_id'], segment['id'])

    def test_existing_intro_schema_gains_part_without_changing_records(self):
        from contextlib import closing
        import sqlite3
        from app.database import Database, SCHEMA
        legacy = self.directory / 'intro-schema.sqlite3'
        old_schema = SCHEMA.replace(",\n    part TEXT NOT NULL DEFAULT 'whole' CHECK(part IN ('whole','body','prompt','question'))", '')
        with closing(sqlite3.connect(legacy)) as connection, connection:
            connection.executescript(old_schema)
            connection.execute("INSERT INTO audio_units (id,name,original_filename,stored_filename,mime_type,size_bytes,created_at) VALUES ('unit','name','test.wav','test.wav','audio/wav',1,'2026-10-15')")
            connection.execute("INSERT INTO segments VALUES ('intro','unit',0,0,5,NULL,NULL,'Section A','section_intro',1)")
            connection.execute("INSERT INTO segments VALUES ('old','unit',1,5,30,1,2,'News 1','material',0.5)")
            connection.execute("INSERT INTO question_markers VALUES ('marker','unit','old',1,20)")
        for _ in range(2):
            with Database(legacy).connect() as connection:
                rows = [dict(row) for row in connection.execute('SELECT * FROM segments ORDER BY position')]
                self.assertEqual([(row['id'], row['kind'], row['part'], row['lead_in_seconds']) for row in rows], [('intro', 'section_intro', 'whole', 1), ('old', 'material', 'whole', 0.5)])
                self.assertEqual(connection.execute('SELECT segment_id FROM question_markers').fetchone()[0], 'old')
                self.assertEqual(list(connection.execute('PRAGMA foreign_key_check')), [])

    def test_edit_queue_persists_and_keeps_timeline_untouched(self):
        unit = self.client.put(f'{self.route}/segments', json={
            'segments': [{'start_time': 0, 'end_time': 10}, {'start_time': 10, 'end_time': 20},
                         {'start_time': 20, 'end_time': 30}],
            'question_markers': [{'question_number': 1, 'time': 12}],
        }).json()
        ids = [segment['id'] for segment in unit['segments']]
        self.assertEqual(unit['edit_queue'], ids)
        changed = self.client.put(f'{self.route}/segments/edit-queue', json={'segment_ids': [ids[2], ids[0]]})
        self.assertEqual(changed.status_code, 200)
        self.assertEqual(changed.json()['edit_queue'], [ids[2], ids[0]])
        self.assertEqual([segment['id'] for segment in changed.json()['segments']], ids)
        self.assertEqual(changed.json()['question_markers'], unit['question_markers'])
        with TestClient(create_app(self.directory)) as reopened:
            self.assertEqual(reopened.get(self.route).json()['edit_queue'], [ids[2], ids[0]])
        for invalid in [[ids[0], ids[0]], [ids[0], 'foreign']]:
            self.assertEqual(self.client.put(f'{self.route}/segments/edit-queue', json={'segment_ids': invalid}).status_code, 422)
            self.assertEqual(self.client.get(self.route).json()['edit_queue'], [ids[2], ids[0]])
        self.client.delete(f'{self.route}/segments/{ids[2]}')
        self.assertEqual(self.client.get(self.route).json()['edit_queue'], [ids[0]])
        replaced = self.client.put(f'{self.route}/segments', json={
            'segments': [{'start_time': 0, 'end_time': 30}], 'question_markers': []
        }).json()
        self.assertEqual(replaced['edit_queue'], [replaced['segments'][0]['id']])

    @unittest.skipUnless(shutil.which('ffmpeg'), 'FFmpeg required')
    def test_edit_queue_real_wav_export_uses_selected_order_and_lead_in(self):
        source = self.directory / 'uploads' / f"{self.unit['id']}.wav"
        with wave.open(str(source), 'wb') as audio:
            audio.setnchannels(1); audio.setsampwidth(2); audio.setframerate(8000)
            for level in (1000, 2000, 3000):
                audio.writeframes(struct.pack('<h', level) * 8000 * 10)
        unit = self.client.put(f'{self.route}/segments', json={
            'segments': [{'start_time': 0, 'end_time': 10, 'lead_in_seconds': 0},
                         {'start_time': 10, 'end_time': 20, 'lead_in_seconds': 0},
                         {'start_time': 20, 'end_time': 30, 'lead_in_seconds': 1}],
            'question_markers': [],
        }).json()
        ids = [segment['id'] for segment in unit['segments']]
        self.client.put(f'{self.route}/segments/edit-queue', json={'segment_ids': [ids[2], ids[0]]})
        response = self.client.get(f'{self.route}/segments/edit-queue/audio')
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers['content-type'], 'audio/wav')
        with wave.open(io.BytesIO(response.content), 'rb') as audio:
            rate = audio.getframerate()
            self.assertAlmostEqual(audio.getnframes() / rate, 21, places=1)
            audio.setpos(rate * 2)
            self.assertEqual(struct.unpack('<h', audio.readframes(1))[0], 3000)
            audio.setpos(rate * 12)
            self.assertEqual(struct.unpack('<h', audio.readframes(1))[0], 1000)
        self.assertEqual(list((self.directory / 'clips').iterdir()), [])
        self.client.put(f'{self.route}/segments/edit-queue', json={'segment_ids': []})
        self.assertEqual(self.client.get(f'{self.route}/segments/edit-queue/audio').status_code, 422)
        self.assertEqual(list((self.directory / 'clips').iterdir()), [])
