import json
import re
import shutil
import subprocess
import uuid
from pathlib import Path
from typing import Literal

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, model_validator

from app.database import Database


class SegmentSpec(BaseModel):
    model_config = ConfigDict(extra="forbid", allow_inf_nan=False)
    start_time: float = Field(ge=0)
    end_time: float = Field(gt=0)
    question_start: int | None = Field(default=None, ge=1, strict=True)
    question_end: int | None = Field(default=None, ge=1, strict=True)
    title: str = Field(default='', max_length=120)
    kind: Literal['material', 'exam_intro', 'section_intro'] = 'material'
    lead_in_seconds: float = Field(default=1, ge=0, le=5)
    part: Literal['whole', 'body', 'prompt', 'question'] = 'whole'

    @model_validator(mode="after")
    def validate_range(self):
        if self.end_time <= self.start_time:
            raise ValueError("End must be after start")
        if (self.question_start is None) != (self.question_end is None):
            raise ValueError("Both question numbers are required")
        if self.question_start is not None and self.question_end < self.question_start:
            raise ValueError("Invalid question range")
        if self.kind != 'material' and self.question_start is not None:
            raise ValueError('Introduction segments cannot have a question range')
        if self.kind != 'material' and self.part != 'whole':
            raise ValueError('Introduction segments cannot have material parts')
        if self.part in ('body', 'prompt') and self.question_start is not None:
            raise ValueError('Body and prompt segments cannot own question markers')
        if self.part == 'question' and (self.question_start is None or self.question_start != self.question_end):
            raise ValueError('A question segment must have exactly one question number')
        return self


class MarkerSpec(BaseModel):
    model_config = ConfigDict(extra="forbid", allow_inf_nan=False)
    question_number: int = Field(ge=1, strict=True)
    time: float = Field(ge=0)


class SegmentDocument(BaseModel):
    model_config = ConfigDict(extra="forbid")
    segments: list[SegmentSpec] = Field(min_length=1, max_length=1000)
    question_markers: list[MarkerSpec] = Field(default_factory=list, max_length=1000)


def run_audio_tool(name: str, args: list[str], timeout: int = 20):
    executable = shutil.which(name)
    if not executable:
        raise HTTPException(503, f"{name} is not installed or not on PATH")
    try:
        result = subprocess.run(
            [executable, *args], capture_output=True, text=True, encoding="utf-8",
            errors="replace", timeout=timeout,
            creationflags=subprocess.CREATE_NO_WINDOW if hasattr(subprocess, "CREATE_NO_WINDOW") else 0,
        )
    except subprocess.TimeoutExpired:
        raise HTTPException(504, "Audio processing timed out") from None
    if result.returncode:
        raise HTTPException(422, "Audio could not be decoded by FFmpeg")
    return result


def audio_duration(path: Path) -> float:
    result = run_audio_tool("ffprobe", ["-v", "error", "-select_streams", "a:0",
        "-show_entries", "format=duration:stream=codec_type", "-of", "json", str(path)])
    try:
        data = json.loads(result.stdout)
        duration = float(data["format"]["duration"])
        if not data.get("streams") or not 0 < duration < float("inf"):
            raise ValueError
        return duration
    except (KeyError, ValueError, TypeError):
        raise HTTPException(422, "Cannot determine audio duration") from None


def validate_segments(segments: list[dict], duration: float):
    previous_end = 0
    question_end = 0
    for segment in sorted(segments, key=lambda item: item["start_time"]):
        if segment["start_time"] < previous_end:
            raise HTTPException(422, "Segments must not overlap")
        if segment["end_time"] > duration + 0.001:
            raise HTTPException(422, "Segment extends beyond the audio duration")
        if segment["question_start"] is not None:
            if segment["question_start"] <= question_end:
                raise HTTPException(422, "Question ranges must increase without overlap")
            question_end = segment["question_end"]
        previous_end = segment["end_time"]


def reindex_and_assign(connection, unit_id: str):
    rows = connection.execute("SELECT * FROM segments WHERE audio_unit_id = ? ORDER BY start_time", (unit_id,)).fetchall()
    for position, row in enumerate(rows):
        connection.execute("UPDATE segments SET position = ? WHERE id = ?", (position, row["id"]))
    markers = connection.execute("SELECT * FROM question_markers WHERE audio_unit_id = ?", (unit_id,)).fetchall()
    for marker in markers:
        segment = next((row for row in rows if row['kind'] == 'material' and row['part'] in ('whole', 'question') and row["start_time"] <= marker["time"] < row["end_time"]), None)
        if segment and segment["question_start"] is not None and not segment["question_start"] <= marker["question_number"] <= segment["question_end"]:
            raise HTTPException(422, "Question marker conflicts with the segment question range")
        connection.execute("UPDATE question_markers SET segment_id = ? WHERE id = ?",
                           (segment["id"] if segment else None, marker["id"]))


class SegmentService:
    def __init__(self, database: Database):
        self.database = database

    def save(self, unit_id: str, spec: SegmentSpec, duration: float, segment_id: str | None = None):
        with self.database.connect() as connection:
            rows = [dict(row) for row in connection.execute("SELECT * FROM segments WHERE audio_unit_id = ?", (unit_id,))]
            if segment_id and not any(row["id"] == segment_id for row in rows):
                raise HTTPException(404, "Segment not found")
            validate_segments([row for row in rows if row["id"] != segment_id] + [spec.model_dump()], duration)
            if segment_id:
                connection.execute("UPDATE segments SET start_time=?, end_time=?, question_start=?, question_end=?, title=?, kind=?, lead_in_seconds=?, part=? WHERE id=?",
                                   (*spec.model_dump().values(), segment_id))
            else:
                segment_id = uuid.uuid4().hex
                connection.execute("INSERT INTO segments (id,audio_unit_id,position,start_time,end_time,question_start,question_end,title,kind,lead_in_seconds,part) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                                   (segment_id, unit_id, 0, *spec.model_dump().values()))
            reindex_and_assign(connection, unit_id)
        return segment_id

    def delete(self, unit_id: str, segment_id: str):
        with self.database.connect() as connection:
            cursor = connection.execute("DELETE FROM segments WHERE audio_unit_id=? AND id=?", (unit_id, segment_id))
            if not cursor.rowcount:
                raise HTTPException(404, "Segment not found")
            reindex_and_assign(connection, unit_id)

    def replace(self, unit_id: str, document: SegmentDocument, duration: float):
        specs = [segment.model_dump() for segment in document.segments]
        validate_segments(specs, duration)
        markers = sorted(document.question_markers, key=lambda marker: marker.time)
        if any(marker.time >= duration for marker in markers):
            raise HTTPException(422, "Question marker is outside the audio")
        if any(left.question_number >= right.question_number or left.time >= right.time for left, right in zip(markers, markers[1:])):
            raise HTTPException(422, "Question markers must have increasing numbers and times")
        with self.database.connect() as connection:
            connection.execute("DELETE FROM edit_queues WHERE audio_unit_id=?", (unit_id,))
            connection.execute("DELETE FROM question_markers WHERE audio_unit_id=?", (unit_id,))
            connection.execute("DELETE FROM segments WHERE audio_unit_id=?", (unit_id,))
            connection.executemany("INSERT INTO segments (id,audio_unit_id,position,start_time,end_time,question_start,question_end,title,kind,lead_in_seconds,part) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                [(uuid.uuid4().hex, unit_id, index, *spec.values()) for index, spec in enumerate(sorted(specs, key=lambda item: item["start_time"]))])
            connection.executemany("INSERT INTO question_markers VALUES (?, ?, NULL, ?, ?)",
                [(uuid.uuid4().hex, unit_id, marker.question_number, marker.time) for marker in markers])
            reindex_and_assign(connection, unit_id)


def silence_segments(path: Path, duration: float) -> SegmentDocument:
    result = run_audio_tool("ffmpeg", ["-nostdin", "-hide_banner", "-i", str(path), "-map", "0:a:0",
        "-af", "silencedetect=noise=-35dB:d=1", "-f", "null", "-"], timeout=180)
    # FFmpeg emits silencedetect events to stderr; cut at each silence midpoint.
    cuts = [0.0]
    silence_start = None
    for kind, value in re.findall(r"silence_(start|end):\s*([0-9.eE+-]+)", result.stderr):
        if kind == "start":
            silence_start = float(value)
        elif silence_start is not None:
            midpoint = (silence_start + float(value)) / 2
            if silence_start > 0.1 and float(value) < duration - 0.1 and midpoint - cuts[-1] >= 5 and duration - midpoint >= 5:
                cuts.append(midpoint)
            silence_start = None
    cuts.append(duration)
    if len(cuts) > 1001:
        raise HTTPException(422, "Too many silence boundaries; create segments manually")
    return SegmentDocument(segments=[SegmentSpec(start_time=start, end_time=end) for start, end in zip(cuts, cuts[1:])])
