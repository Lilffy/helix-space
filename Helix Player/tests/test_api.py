import io
import sqlite3
import tempfile
import unittest
import wave
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient

from app.main import create_app
from app.providers import WordTimestamp


def wav_bytes():
    output = io.BytesIO()
    with wave.open(output, "wb") as audio:
        audio.setnchannels(1)
        audio.setsampwidth(2)
        audio.setframerate(8000)
        audio.writeframes(b"\x00\x00" * 8000)
    return output.getvalue()


class AudioUnitTests(unittest.TestCase):
    def setUp(self):
        test_root = Path(__file__).resolve().parent.parent / "test-results"
        test_root.mkdir(exist_ok=True)
        self.temp = tempfile.TemporaryDirectory(dir=test_root)
        self.directory = Path(self.temp.name)
        self.client = TestClient(create_app(self.directory))

    def tearDown(self):
        self.client.close()
        self.temp.cleanup()

    def upload(self, filename="lesson.wav", content=None):
        return self.client.post("/api/audio-units", files={
            "file": (filename, wav_bytes() if content is None else content, "audio/wav")
        })

    def test_lifecycle_persistence_and_audio_seek(self):
        self.assertEqual(self.client.get("/").status_code, 200)
        self.assertEqual(self.client.get("/api/audio-units").json(), [])
        response = self.upload()
        self.assertEqual(response.status_code, 201)
        unit = response.json()
        self.assertNotIn("stored_filename", unit)
        route = f"/api/audio-units/{unit['id']}"
        detail = self.client.get(route).json()
        self.assertEqual(detail["segments"], [])
        self.assertEqual(detail["question_markers"], [])
        self.assertEqual(detail["words"], [])
        self.assertEqual(self.client.get(unit["audio_url"]).content, wav_bytes())
        seek = self.client.get(unit["audio_url"], headers={"Range": "bytes=0-43"})
        self.assertEqual(seek.status_code, 206)
        self.assertEqual(seek.content, wav_bytes()[:44])
        self.assertEqual(self.client.patch(route, json={"name": " 新名称 "}).json()["name"], "新名称")
        with TestClient(create_app(self.directory)) as reopened:
            self.assertEqual(reopened.get(route).json()["name"], "新名称")
        self.assertEqual(self.client.delete(route).status_code, 204)
        self.assertEqual(self.client.get(route).status_code, 404)
        self.assertEqual(self.client.get(unit["audio_url"]).status_code, 404)
        self.assertEqual(list((self.directory / "uploads").iterdir()), [])

    def test_invalid_uploads_leave_no_files(self):
        self.assertEqual(self.upload("file.exe").status_code, 415)
        self.assertEqual(self.upload(content=b"").status_code, 422)
        with patch("app.main.MAX_UPLOAD_BYTES", 12):
            self.assertEqual(self.upload(content=b"a" * 13).status_code, 413)
        self.assertEqual(self.client.get("/api/audio-units").json(), [])
        self.assertEqual(list((self.directory / "uploads").iterdir()), [])

    def test_filename_safety_duplicate_names_and_name_validation(self):
        first = self.upload("../../lesson.wav").json()
        second = self.upload("lesson.wav").json()
        self.assertNotEqual(first["id"], second["id"])
        self.assertEqual(first["original_filename"], "lesson.wav")
        route = f"/api/audio-units/{first['id']}"
        for name in ["", "   ", "a" * 121]:
            self.assertEqual(self.client.patch(route, json={"name": name}).status_code, 422)
        self.assertEqual(len(list((self.directory / "uploads").iterdir())), 2)

    def test_material_types_upload_edit_and_validation(self):
        for material_type in ('general', 'cet4', 'cet6', 'gaokao', 'practice', 'talk'):
            response = self.client.post('/api/audio-units',
                files={'file': (f'{material_type}.wav', wav_bytes(), 'audio/wav')},
                data={'material_type': material_type})
            self.assertEqual(response.status_code, 201)
            self.assertEqual(response.json()['material_type'], material_type)
            route = f"/api/audio-units/{response.json()['id']}"
            self.assertEqual(self.client.get(route).json()['material_type'], material_type)
        self.assertEqual(self.upload('legacy.wav').json()['material_type'], 'general')
        self.assertEqual(len(self.client.get('/api/audio-units').json()), 7)
        invalid = self.client.post('/api/audio-units',
            files={'file': ('bad.wav', wav_bytes(), 'audio/wav')}, data={'material_type': 'unknown'})
        self.assertEqual(invalid.status_code, 422)
        self.assertEqual(len(self.client.get('/api/audio-units').json()), 7)
        unit = next(unit for unit in self.client.get('/api/audio-units').json() if unit['material_type'] == 'talk')
        route = f"/api/audio-units/{unit['id']}"
        self.assertEqual(self.client.patch(route, json={'material_type': 'practice'}).json()['material_type'], 'practice')
        self.assertEqual(self.client.patch(route, json={'material_type': 'invalid'}).status_code, 422)
        self.assertEqual(self.client.patch(route, json={}).status_code, 422)
        with TestClient(create_app(self.directory)) as reopened:
            self.assertEqual(reopened.get(route).json()['material_type'], 'practice')

    def test_existing_audio_units_migrate_without_reclassification(self):
        legacy = self.directory / 'legacy.sqlite3'
        with closing(sqlite3.connect(legacy)) as connection, connection:
            connection.execute('CREATE TABLE audio_units (id TEXT PRIMARY KEY, name TEXT NOT NULL, original_filename TEXT NOT NULL, stored_filename TEXT NOT NULL UNIQUE, mime_type TEXT NOT NULL, size_bytes INTEGER NOT NULL, created_at TEXT NOT NULL)')
            connection.execute("INSERT INTO audio_units VALUES ('old','Existing CET audio','old.wav','old.wav','audio/wav',1,'2026-10-14')")
        from app.database import Database
        for _ in range(2):
            with Database(legacy).connect() as connection:
                row = connection.execute("SELECT name,material_type FROM audio_units WHERE id='old'").fetchone()
                self.assertEqual(tuple(row), ('Existing CET audio', 'general'))

    def test_missing_resources(self):
        for method, path in [("get", "/missing"), ("get", "/missing/audio"), ("delete", "/missing")]:
            self.assertEqual(getattr(self.client, method)(f"/api/audio-units{path}").status_code, 404)
        self.assertEqual(self.client.patch("/api/audio-units/missing", json={"name": "name"}).status_code, 404)

    def test_transcription_reuses_words_and_preserves_segments(self):
        unit = self.upload().json()
        route = f"/api/audio-units/{unit['id']}"
        before = self.client.put(f"{route}/segments", json={
            "segments": [{"start_time": 0, "end_time": 1, "question_start": 1, "question_end": 1}],
            "question_markers": [{"question_number": 1, "time": 0.5}],
        }).json()
        with patch("app.main.FasterWhisperProvider") as provider:
            provider.return_value.transcribe.return_value = [
                WordTimestamp(" Hello", 0, 0.3), WordTimestamp(" world", 0.5, 0.8),
            ]
            result = self.client.post(f"{route}/transcript/transcribe")
            self.assertEqual(result.status_code, 200)
            detail = result.json()
            self.assertEqual([word["word"] for word in detail["words"]], [" Hello", " world"])
            self.assertEqual(detail["segments"], before["segments"])
            self.assertEqual(detail["question_markers"], before["question_markers"])
            self.assertEqual(self.client.post(f"{route}/transcript/transcribe").json(), detail)
            provider.assert_called_once()
        with TestClient(create_app(self.directory)) as reopened:
            self.assertEqual(reopened.get(route).json()["words"], detail["words"])

    def test_invalid_asr_words_do_not_change_data(self):
        unit = self.upload().json()
        route = f"/api/audio-units/{unit['id']}"
        original = self.client.get(route).json()
        for words in ([], [WordTimestamp("word", float("nan"), 0.3)],
                      [WordTimestamp("one", 0.7, 0.8), WordTimestamp("two", 0.2, 0.3)],
                      [WordTimestamp("late", 0, 2)]):
            with patch("app.main.FasterWhisperProvider") as provider:
                provider.return_value.transcribe.return_value = words
                self.assertEqual(self.client.post(f"{route}/transcript/transcribe").status_code, 422)
            self.assertEqual(self.client.get(route).json(), original)
        with patch("app.main.FasterWhisperProvider", side_effect=ImportError):
            self.assertEqual(self.client.post(f"{route}/transcript/transcribe").status_code, 503)

    def test_ui_assets_revalidate_after_upgrade(self):
        for path in ["/", "/static/app.js?v=0.4.2", "/static/styles.css?v=0.4.2"]:
            response = self.client.get(path)
            self.assertEqual(response.status_code, 200)
            self.assertEqual(response.headers["Cache-Control"], "no-cache")
        asset = self.client.get("/static/segments.js")
        cached = self.client.get("/static/segments.js", headers={"If-None-Match": asset.headers["ETag"]})
        self.assertEqual(cached.status_code, 304)
        self.assertEqual(cached.headers["Cache-Control"], "no-cache")


if __name__ == "__main__":
    unittest.main()
