import importlib.util
import json
import math
import os
import shutil
import subprocess
import sys
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from typing import Literal

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from app.database import Database
from app.model_store import ModelStore
from app.segments import MarkerSpec, reindex_and_assign


class MuseOptions(BaseModel):
    model_config = ConfigDict(extra="forbid")
    model: str = Field(default="tiny.en", pattern=r"^(tiny|base|small|medium)(\.en)?$")
    expected: int = Field(default=25, ge=1, le=100, strict=True)
    device: Literal["auto", "cpu", "cuda"] = "auto"
    beam_size: Literal[1, 5] = 1


class MuseImport(BaseModel):
    model_config = ConfigDict(extra="forbid")
    report: dict
    transcript: dict


def parse_outputs(report: dict, transcript: dict, duration: float):
    try:
        reported_duration = float(report["duration_seconds"])
        if not math.isfinite(reported_duration) or abs(reported_duration - duration) > max(1, duration * 0.001):
            raise ValueError("Report duration does not match this audio")
        markers = [MarkerSpec(question_number=cut["number"], time=cut["marker_time"]) for cut in report["cuts"]]
        markers.sort(key=lambda marker: marker.time)
        if any(marker.time >= duration for marker in markers):
            raise ValueError("Question marker is outside this audio")
        if any(left.question_number >= right.question_number or left.time >= right.time for left, right in zip(markers, markers[1:])):
            raise ValueError("Question numbers and times must increase")
        words = []
        previous_start = -1
        for row in transcript["words"]:
            word = row["word"]
            start, end = float(row["start"]), float(row["end"])
            if not isinstance(word, str) or not word.strip() or not math.isfinite(start) or not math.isfinite(end):
                raise ValueError("Invalid transcript word")
            if start < previous_start or start < 0 or end < start or end > duration + 0.1:
                raise ValueError("Invalid transcript timestamps")
            words.append({"word": word, "start": start, "end": min(end, duration)})
            previous_start = start
        if not words:
            raise ValueError("Transcript contains no words")
        return markers, words
    except (KeyError, TypeError, ValueError, ValidationError) as error:
        raise HTTPException(422, f"Invalid Muse output: {error}") from None


def apply_outputs(database: Database, unit_id: str, report: dict, transcript: dict, duration: float):
    markers, words = parse_outputs(report, transcript, duration)
    with database.connect() as connection:
        if not connection.execute("SELECT 1 FROM audio_units WHERE id=?", (unit_id,)).fetchone():
            raise HTTPException(404, "AudioUnit not found")
        connection.execute("DELETE FROM question_markers WHERE audio_unit_id=?", (unit_id,))
        connection.execute("DELETE FROM transcript_words WHERE audio_unit_id=?", (unit_id,))
        connection.executemany("INSERT INTO question_markers VALUES (?, ?, NULL, ?, ?)",
            [(uuid.uuid4().hex, unit_id, marker.question_number, marker.time) for marker in markers])
        connection.executemany("INSERT INTO transcript_words (audio_unit_id, position, word, start_time, end_time) VALUES (?, ?, ?, ?, ?)",
            [(unit_id, index, word["word"], word["start"], word["end"]) for index, word in enumerate(words)])
        reindex_and_assign(connection, unit_id)


class MuseService:
    def __init__(self, database: Database, data_dir: Path):
        self.database = database
        self.root = data_dir / "muse"
        self.models = ModelStore(self.root / "models")
        self.pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="helix-muse")
        self.lock = threading.Lock()
        with database.connect() as connection:
            connection.execute("UPDATE muse_jobs SET status='failed', error='Server restarted before completion' WHERE status IN ('queued','running')")

    def dependencies(self):
        return {name: importlib.util.find_spec(module) is not None for name, module in
                [("faster_whisper", "faster_whisper"), ("pydub", "pydub")]} | {
                    "ffmpeg": bool(shutil.which("ffmpeg")), "ffprobe": bool(shutil.which("ffprobe"))}

    def get(self, unit_id: str, job_id: str):
        with self.database.connect() as connection:
            row = connection.execute("SELECT * FROM muse_jobs WHERE id=? AND audio_unit_id=?", (job_id, unit_id)).fetchone()
        if row is None:
            raise HTTPException(404, "Muse job not found")
        return dict(row)

    def start(self, unit_id: str, audio_path: Path, options: MuseOptions):
        if not all(self.dependencies().values()):
            raise HTTPException(503, "Muse requires faster-whisper, pydub, FFmpeg and ffprobe")
        if os.environ.get("HELIX_MODEL_IMPORT_ONLY") == "1" and not self.models.installed_path(options.model):
            raise HTTPException(409, f"请先导入 {options.model} 模型 ZIP")
        with self.lock, self.database.connect() as connection:
            connection.execute("BEGIN IMMEDIATE")
            if connection.execute("SELECT 1 FROM muse_jobs WHERE status IN ('queued','running')").fetchone():
                raise HTTPException(409, "Another Muse job is already running")
            job_id = uuid.uuid4().hex
            connection.execute("INSERT INTO muse_jobs VALUES (?, ?, 'queued', ?, NULL, ?)",
                (job_id, unit_id, options.model_dump_json(), datetime.now(timezone.utc).isoformat()))
        self.pool.submit(self.run, unit_id, job_id, audio_path, options)
        return self.get(unit_id, job_id)

    def outputs(self, job_id: str):
        output = self.root / job_id / "output"
        return (json.loads((output / "slice_report.json").read_text(encoding="utf-8")),
                json.loads((output / "transcript_words.json").read_text(encoding="utf-8")))

    def progress(self, job):
        path = self.root / job["id"] / "progress.json"
        try:
            values = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            values = {"stage": job["status"]}
        if job["status"] in ("queued", "running"):
            values["elapsed_seconds"] = max(0, (datetime.now(timezone.utc) - datetime.fromisoformat(job["created_at"])).total_seconds())
        return values

    def run(self, unit_id: str, job_id: str, audio_path: Path, options: MuseOptions):
        directory = self.root / job_id
        try:
            directory.mkdir(parents=True, exist_ok=True)
            self.update(job_id, "running")
            environment = os.environ.copy()
            environment["PYTHONIOENCODING"] = "utf-8"
            environment["HF_HUB_CACHE"] = str(self.root / "models")
            environment["HF_HUB_DISABLE_XET"] = "1"
            installed = self.models.installed_path(options.model)
            if installed:
                environment["HELIX_SELECTED_MODEL_PATH"] = str(installed.resolve())
            if getattr(sys, "frozen", False):
                command = [sys.executable, "--muse-runner"]
            else:
                command = [sys.executable, "-u", "-m", "app.muse_runner"]
            with (directory / "run.log").open("w", encoding="utf-8") as log:
                result = subprocess.run([*command,
                    "--progress-file", str((directory / "progress.json").resolve()), str(audio_path.resolve()),
                    "--out", str((directory / "output").resolve()), "--expected", str(options.expected),
                    "--model", options.model, "--device", options.device, "--beam-size", str(options.beam_size), "--format", "wav",
                ], stdout=log, stderr=subprocess.STDOUT, env=environment, timeout=3600, cwd=Path(__file__).resolve().parent.parent,
                   creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0)
            if result.returncode not in (0, 1):
                raise RuntimeError("Muse failed; see run.log")
            report, transcript = self.outputs(job_id)
            parse_outputs(report, transcript, float(report["duration_seconds"]))
            self.update(job_id, "partial" if result.returncode == 1 or report.get("missing_questions") else "succeeded")
        except subprocess.TimeoutExpired:
            self.update(job_id, "failed", "Muse timed out after 60 minutes")
        except Exception as error:
            self.update(job_id, "failed", str(error)[:500])

    def update(self, job_id: str, status: str, error: str | None = None):
        with self.database.connect() as connection:
            connection.execute("UPDATE muse_jobs SET status=?, error=? WHERE id=?", (status, error, job_id))
