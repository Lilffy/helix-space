import hashlib
import io
import json
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient

from app.main import create_app
from app.model_store import MODEL_FILES


def archive_bytes(*, corrupt=False, extra=None):
    payload = {name: name.encode() for name in MODEL_FILES}
    hashes = {name: hashlib.sha256(value).hexdigest() for name, value in payload.items()}
    manifest = {"format": 1, "model": "tiny.en", "sha256": hashes}
    if corrupt:
        payload["model.bin"] = b"broken"
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w") as archive:
        for name, value in payload.items():
            archive.writestr(name, value)
        archive.writestr("helix-model.json", json.dumps(manifest))
        if extra:
            archive.writestr(extra, b"bad")
    return output.getvalue()


class ModelImportTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.data = Path(self.temp.name)
        with patch.dict("os.environ", {"HELIX_MODEL_IMPORT_ONLY": "1"}):
            self.client = TestClient(create_app(self.data))

    def tearDown(self):
        self.client.close()
        self.temp.cleanup()

    def upload(self, content):
        return self.client.post("/api/models/import", files={"file": ("model.zip", content, "application/zip")})

    def test_install_and_reject_repeat(self):
        self.assertFalse(self.client.get("/api/models").json()["models"][0]["installed"])
        self.assertEqual(self.upload(archive_bytes()).status_code, 201)
        self.assertTrue(self.client.get("/api/models").json()["models"][0]["installed"])
        self.assertEqual(self.upload(archive_bytes()).status_code, 422)

    def test_bad_checksum_does_not_install(self):
        self.assertEqual(self.upload(archive_bytes(corrupt=True)).status_code, 422)
        self.assertFalse(self.client.get("/api/models").json()["models"][0]["installed"])
        self.assertEqual(list((self.data / "muse" / "models" / "imported").iterdir()), [])

    def test_extra_file_and_bad_zip_rejected(self):
        self.assertEqual(self.upload(archive_bytes(extra="../bad.txt")).status_code, 422)
        self.assertEqual(self.upload(b"not a zip").status_code, 422)

    def test_offline_muse_requires_model(self):
        import wave
        output = io.BytesIO()
        with wave.open(output, "wb") as audio:
            audio.setnchannels(1); audio.setsampwidth(2); audio.setframerate(8000)
            audio.writeframes(b"\0\0" * 8000)
        unit = self.client.post("/api/audio-units", files={"file": ("test.wav", output.getvalue(), "audio/wav")}).json()
        route = f"/api/audio-units/{unit['id']}"
        self.assertEqual(self.client.post(route + "/transcript/transcribe").status_code, 409)
        with patch.dict("os.environ", {"HELIX_MODEL_IMPORT_ONLY": "1"}), patch("app.muse.MuseService.dependencies", return_value={"ready": True}):
            self.assertEqual(self.client.post(route + "/muse/jobs", json={}).status_code, 409)
