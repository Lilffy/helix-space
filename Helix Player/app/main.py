import json
import math
import os
import shutil
import sys
import tempfile
import uuid
import zipfile
from datetime import datetime, timezone
from pathlib import Path
from typing import Literal

from fastapi import FastAPI, File, Form, HTTPException, UploadFile
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field, model_validator
from starlette.background import BackgroundTask

from app.database import Database
from app.edits import EditQueue, export_queue, queue_ids, save_queue
from app.materials import material_preview
from app.model_store import MAX_ARCHIVE_BYTES, ModelArchiveError, ModelStore
from app.muse import MuseImport, MuseOptions, MuseService, apply_outputs
from app.providers import FasterWhisperProvider
from app.segments import SegmentDocument, SegmentService, SegmentSpec, audio_duration, run_audio_tool, silence_segments


ROOT = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent.parent))
ALLOWED = {
    ".mp3": "audio/mpeg", ".wav": "audio/wav", ".m4a": "audio/mp4",
    ".ogg": "audio/ogg", ".flac": "audio/flac", ".aac": "audio/aac",
    ".webm": "audio/webm", ".opus": "audio/ogg",
}
MAX_UPLOAD_BYTES = 200 * 1024 * 1024


MaterialType = Literal['general', 'cet4', 'cet6', 'gaokao', 'practice', 'talk']


class UpdateUnit(BaseModel):
    name: str | None = Field(default=None, min_length=1, max_length=120)
    material_type: MaterialType | None = None

    @model_validator(mode='after')
    def require_change(self):
        if self.name is None and self.material_type is None:
            raise ValueError('Provide a name or material type')
        return self


def create_app(data_dir: Path | None = None) -> FastAPI:
    data_dir = data_dir or Path(os.environ.get("HELIX_DATA_DIR", ROOT / "data"))
    uploads = data_dir / "uploads"
    uploads.mkdir(parents=True, exist_ok=True)
    database = Database(data_dir / "helix.sqlite3")
    segment_service = SegmentService(database)
    muse_service = MuseService(database, data_dir)
    model_store = ModelStore(data_dir / "muse" / "models")
    import_only = os.environ.get("HELIX_MODEL_IMPORT_ONLY") == "1"
    application = FastAPI(title="Helix Player", version="0.4.4")
    application.mount("/static", StaticFiles(directory=ROOT / "static"), name="static")

    @application.middleware("http")
    async def revalidate_ui(request, call_next):
        response = await call_next(request)
        if request.url.path == "/" or request.url.path.startswith("/static/"):
            response.headers["Cache-Control"] = "no-cache"
        return response

    def get_unit(unit_id: str):
        with database.connect() as connection:
            row = connection.execute("SELECT * FROM audio_units WHERE id = ?", (unit_id,)).fetchone()
        if row is None:
            raise HTTPException(404, "AudioUnit not found")
        return dict(row)

    def present(row):
        return {key: value for key, value in dict(row).items() if key != "stored_filename"} | {
            "audio_url": f"/api/audio-units/{row['id']}/audio"
        }

    @application.get("/", include_in_schema=False)
    def index():
        return FileResponse(ROOT / "static" / "index.html")

    @application.get("/api/models")
    def list_models():
        return {"import_only": import_only, "models": model_store.list_models()}

    @application.post("/api/models/import", status_code=201)
    async def import_model(file: UploadFile = File(...)):
        if Path(file.filename or "").suffix.lower() != ".zip":
            raise HTTPException(415, "请选择模型 ZIP 文件")
        model_store.cache_dir.mkdir(parents=True, exist_ok=True)
        descriptor, filename = tempfile.mkstemp(prefix="model-upload-", suffix=".zip", dir=model_store.cache_dir)
        archive = Path(filename)
        total = 0
        try:
            with os.fdopen(descriptor, "wb") as output:
                while chunk := await file.read(1024 * 1024):
                    total += len(chunk)
                    if total > MAX_ARCHIVE_BYTES:
                        raise HTTPException(413, "模型 ZIP 超过 1 GB")
                    output.write(chunk)
            try:
                model = model_store.install_zip(archive)
            except (ModelArchiveError, zipfile.BadZipFile) as error:
                raise HTTPException(422, str(error)) from error
            return {"model": model, "models": model_store.list_models()}
        finally:
            await file.close()
            archive.unlink(missing_ok=True)

    @application.get("/api/audio-units")
    def list_units():
        with database.connect() as connection:
            return [present(row) for row in connection.execute(
                "SELECT * FROM audio_units ORDER BY created_at DESC, id DESC"
            ).fetchall()]

    @application.post("/api/audio-units", status_code=201)
    async def upload_unit(file: UploadFile = File(...), material_type: MaterialType = Form('general')):
        original = (file.filename or "").replace("\\", "/").rsplit("/", 1)[-1]
        extension = Path(original).suffix.lower()
        if extension not in ALLOWED:
            await file.close()
            raise HTTPException(415, "Unsupported audio format")
        unit_id = uuid.uuid4().hex
        stored = f"{unit_id}{extension}"
        destination = uploads / stored
        size = 0
        try:
            with destination.open("xb") as output:
                while chunk := await file.read(1024 * 1024):
                    size += len(chunk)
                    if size > MAX_UPLOAD_BYTES:
                        raise HTTPException(413, "Audio must be 200 MB or smaller")
                    output.write(chunk)
            if not size:
                raise HTTPException(422, "Audio file is empty")
            with database.connect() as connection:
                connection.execute(
                    "INSERT INTO audio_units (id,name,original_filename,stored_filename,mime_type,size_bytes,created_at,material_type) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    (unit_id, Path(original).stem[:120], original, stored, ALLOWED[extension],
                     size, datetime.now(timezone.utc).isoformat(), material_type),
                )
        except BaseException:
            destination.unlink(missing_ok=True)
            raise
        finally:
            await file.close()
        return present(get_unit(unit_id))

    @application.get("/api/audio-units/{unit_id}")
    def unit_detail(unit_id: str):
        unit = get_unit(unit_id)
        with database.connect() as connection:
            segments = [dict(row) for row in connection.execute(
                "SELECT * FROM segments WHERE audio_unit_id = ? ORDER BY position", (unit_id,))]
            for segment in segments:
                segment['playback_start_time'] = max(0, segment['start_time'] - segment['lead_in_seconds'])
            markers = [dict(row) for row in connection.execute(
                "SELECT * FROM question_markers WHERE audio_unit_id = ? ORDER BY time", (unit_id,))]
            words = [dict(row) for row in connection.execute(
                "SELECT word, start_time AS start, end_time AS end FROM transcript_words "
                "WHERE audio_unit_id = ? ORDER BY position", (unit_id,))]
            edit_queue = queue_ids(connection, unit_id)
        return present(unit) | {"segments": segments, "question_markers": markers, "words": words,
                                "edit_queue": edit_queue}

    @application.patch("/api/audio-units/{unit_id}")
    def update_unit(unit_id: str, body: UpdateUnit):
        unit = get_unit(unit_id)
        name = body.name.strip() if body.name is not None else unit['name']
        if not name:
            raise HTTPException(422, "Name cannot be blank")
        with database.connect() as connection:
            connection.execute("UPDATE audio_units SET name = ?, material_type = ? WHERE id = ?",
                               (name, body.material_type or unit['material_type'], unit_id))
        return present(get_unit(unit_id))

    def unit_audio_path(unit_id: str):
        return uploads / get_unit(unit_id)["stored_filename"]

    @application.get("/api/muse/status")
    def muse_status():
        dependencies = muse_service.dependencies()
        return {"ready": all(dependencies.values()), "dependencies": dependencies}

    def present_job(job):
        job = dict(job)
        job["options"] = json.loads(job["options"])
        job["progress"] = muse_service.progress(job)
        if job["status"] in ("succeeded", "partial"):
            report, transcript = muse_service.outputs(job["id"])
            job["result"] = {"cuts": report["cuts"], "missing_questions": report["missing_questions"],
                             "expected_questions": report["expected_questions"], "word_count": len(transcript["words"])}
        return job

    @application.get("/api/audio-units/{unit_id}/muse/jobs")
    def muse_jobs(unit_id: str):
        get_unit(unit_id)
        with database.connect() as connection:
            rows = connection.execute("SELECT * FROM muse_jobs WHERE audio_unit_id=? ORDER BY created_at DESC", (unit_id,)).fetchall()
        return [present_job(row) for row in rows]

    @application.post("/api/audio-units/{unit_id}/muse/jobs", status_code=202)
    def start_muse(unit_id: str, body: MuseOptions):
        return present_job(muse_service.start(unit_id, unit_audio_path(unit_id), body))

    @application.get("/api/audio-units/{unit_id}/muse/jobs/{job_id}")
    def muse_job(unit_id: str, job_id: str):
        get_unit(unit_id)
        return present_job(muse_service.get(unit_id, job_id))

    @application.post("/api/audio-units/{unit_id}/muse/jobs/{job_id}/apply")
    def apply_muse(unit_id: str, job_id: str):
        path = unit_audio_path(unit_id)
        job = muse_service.get(unit_id, job_id)
        if job["status"] not in ("succeeded", "partial"):
            raise HTTPException(409, "Muse job has no completed result")
        report, transcript = muse_service.outputs(job_id)
        apply_outputs(database, unit_id, report, transcript, audio_duration(path))
        return unit_detail(unit_id)

    @application.post("/api/audio-units/{unit_id}/muse/import")
    def import_muse(unit_id: str, body: MuseImport):
        apply_outputs(database, unit_id, body.report, body.transcript, audio_duration(unit_audio_path(unit_id)))
        return unit_detail(unit_id)

    @application.post("/api/audio-units/{unit_id}/transcript/transcribe")
    def transcribe_unit(unit_id: str):
        path = unit_audio_path(unit_id)
        with database.connect() as connection:
            if connection.execute("SELECT 1 FROM transcript_words WHERE audio_unit_id=? LIMIT 1", (unit_id,)).fetchone():
                return unit_detail(unit_id)
            if connection.execute("SELECT 1 FROM muse_jobs WHERE audio_unit_id=? AND status IN ('queued','running')", (unit_id,)).fetchone():
                raise HTTPException(409, "Muse is already processing this audio")
        try:
            if import_only and not model_store.installed_path("tiny.en"):
                raise HTTPException(409, "请先导入 tiny.en 模型 ZIP")
            words = FasterWhisperProvider(data_dir / "muse" / "models", import_only=import_only).transcribe(path)
        except (ImportError, ModuleNotFoundError):
            raise HTTPException(503, "Install faster-whisper to transcribe audio") from None
        duration = audio_duration(path)
        previous_start = -1.0
        for word in words:
            if (not isinstance(word.word, str) or not word.word.strip()
                    or not all(math.isfinite(value) for value in (word.start, word.end))
                    or word.start < previous_start or word.start < 0 or word.end < word.start
                    or word.end > duration + 0.1):
                raise HTTPException(422, "ASR returned invalid word timestamps")
            previous_start = word.start
        if not words:
            raise HTTPException(422, "ASR found no words in this audio")
        with database.connect() as connection:
            connection.execute("BEGIN IMMEDIATE")
            if not connection.execute("SELECT 1 FROM transcript_words WHERE audio_unit_id=? LIMIT 1", (unit_id,)).fetchone():
                connection.executemany(
                    "INSERT INTO transcript_words (audio_unit_id,position,word,start_time,end_time) VALUES (?,?,?,?,?)",
                    [(unit_id, position, word.word, word.start, min(word.end, duration))
                     for position, word in enumerate(words)],
                )
        return unit_detail(unit_id)

    @application.get("/api/audio-units/{unit_id}/muse/jobs/{job_id}/files/{filename}")
    def muse_file(unit_id: str, job_id: str, filename: str):
        get_unit(unit_id)
        job = muse_service.get(unit_id, job_id)
        directory = muse_service.root / job_id
        if filename == "run.log":
            path = directory / filename
        elif job["status"] in ("succeeded", "partial"):
            report, _ = muse_service.outputs(job_id)
            allowed = {"slice_report.json", "transcript_words.json"} | {row["file"] for row in report["slices"]}
            if filename not in allowed or Path(filename).name != filename:
                raise HTTPException(404, "Muse file not found")
            path = directory / "output" / filename
        else:
            raise HTTPException(404, "Muse file not found")
        if not path.is_file():
            raise HTTPException(404, "Muse file not found")
        return FileResponse(path, filename=filename)

    @application.post("/api/audio-units/{unit_id}/segments", status_code=201)
    def add_segment(unit_id: str, body: SegmentSpec):
        path = unit_audio_path(unit_id)
        segment_service.save(unit_id, body, audio_duration(path))
        return unit_detail(unit_id)

    @application.patch("/api/audio-units/{unit_id}/segments/{segment_id}")
    def edit_segment(unit_id: str, segment_id: str, body: SegmentSpec):
        path = unit_audio_path(unit_id)
        segment_service.save(unit_id, body, audio_duration(path), segment_id)
        return unit_detail(unit_id)

    @application.delete("/api/audio-units/{unit_id}/segments/{segment_id}")
    def remove_segment(unit_id: str, segment_id: str):
        get_unit(unit_id)
        segment_service.delete(unit_id, segment_id)
        return unit_detail(unit_id)

    @application.put("/api/audio-units/{unit_id}/segments")
    def import_segments(unit_id: str, body: SegmentDocument):
        path = unit_audio_path(unit_id)
        segment_service.replace(unit_id, body, audio_duration(path))
        return unit_detail(unit_id)

    @application.post("/api/audio-units/{unit_id}/segments/detect")
    def detect_segments(unit_id: str):
        path = unit_audio_path(unit_id)
        duration = audio_duration(path)
        document = silence_segments(path, duration)
        # Return candidates for review; never overwrite saved segments automatically.
        return document.model_dump()

    @application.post("/api/audio-units/{unit_id}/segments/materials")
    def detect_materials(unit_id: str):
        unit = unit_detail(unit_id)
        return material_preview(unit["words"], unit["question_markers"],
                                audio_duration(unit_audio_path(unit_id)), unit['material_type'])

    @application.put("/api/audio-units/{unit_id}/segments/edit-queue")
    def update_edit_queue(unit_id: str, body: EditQueue):
        get_unit(unit_id)
        save_queue(database, unit_id, body.segment_ids)
        return unit_detail(unit_id)

    @application.get("/api/audio-units/{unit_id}/segments/edit-queue/audio")
    def edited_audio(unit_id: str):
        path = unit_audio_path(unit_id)
        cache = data_dir / "clips"
        cache.mkdir(exist_ok=True)
        descriptor, filename = tempfile.mkstemp(suffix=".wav", dir=cache)
        os.close(descriptor)
        output = Path(filename)
        try:
            export_queue(database, unit_id, path, output)
        except BaseException:
            output.unlink(missing_ok=True)
            raise
        return FileResponse(output, media_type="audio/wav", filename="helix-edit.wav",
                            background=BackgroundTask(output.unlink, missing_ok=True))

    @application.get("/api/audio-units/{unit_id}/segments/{segment_id}/audio")
    def segment_clip(unit_id: str, segment_id: str):
        path = unit_audio_path(unit_id)
        with database.connect() as connection:
            segment = connection.execute("SELECT * FROM segments WHERE audio_unit_id=? AND id=?", (unit_id, segment_id)).fetchone()
        if segment is None:
            raise HTTPException(404, "Segment not found")
        cache = data_dir / "clips"
        cache.mkdir(exist_ok=True)
        descriptor, filename = tempfile.mkstemp(suffix=".wav", dir=cache)
        os.close(descriptor)
        clip = Path(filename)
        try:
            playback_start = max(0, segment['start_time'] - segment['lead_in_seconds'])
            run_audio_tool("ffmpeg", ["-nostdin", "-v", "error", "-y", "-ss", str(playback_start),
                "-i", str(path), "-t", str(segment["end_time"] - playback_start),
                "-map", "0:a:0", "-c:a", "pcm_s16le", str(clip)], timeout=180)
        except BaseException:
            clip.unlink(missing_ok=True)
            raise
        return FileResponse(clip, media_type="audio/wav", filename=f"seg-{segment['position'] + 1}.wav",
                            background=BackgroundTask(clip.unlink, missing_ok=True))

    @application.delete("/api/audio-units/{unit_id}", status_code=204)
    def delete_unit(unit_id: str):
        unit = get_unit(unit_id)
        with database.connect() as connection:
            if connection.execute("SELECT 1 FROM muse_jobs WHERE audio_unit_id=? AND status IN ('queued','running')", (unit_id,)).fetchone():
                raise HTTPException(409, "Wait for Muse processing to finish before deleting this material")
            jobs = connection.execute("SELECT id FROM muse_jobs WHERE audio_unit_id=?", (unit_id,)).fetchall()
            connection.execute("DELETE FROM audio_units WHERE id = ?", (unit_id,))
        (uploads / unit["stored_filename"]).unlink(missing_ok=True)
        root = muse_service.root.resolve()
        for job in jobs:
            directory = (root / job["id"]).resolve()
            if directory.is_relative_to(root) and directory != root and directory.is_dir():
                shutil.rmtree(directory)

    @application.get("/api/audio-units/{unit_id}/audio")
    def stream_audio(unit_id: str):
        unit = get_unit(unit_id)
        path = uploads / unit["stored_filename"]
        if not path.is_file():
            raise HTTPException(404, "Audio file is missing")
        return FileResponse(path, media_type=unit["mime_type"])

    return application


app = create_app()
