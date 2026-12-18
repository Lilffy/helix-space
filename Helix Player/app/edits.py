from pathlib import Path

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field

from app.database import Database
from app.segments import run_audio_tool


class EditQueue(BaseModel):
    model_config = ConfigDict(extra="forbid")
    segment_ids: list[str] = Field(max_length=200)


def queue_ids(connection, unit_id: str) -> list[str]:
    saved = connection.execute("SELECT 1 FROM edit_queues WHERE audio_unit_id=?", (unit_id,)).fetchone()
    if saved:
        rows = connection.execute(
            "SELECT segment_id FROM edit_queue_items WHERE audio_unit_id=? ORDER BY position", (unit_id,)
        ).fetchall()
    else:
        rows = connection.execute(
            "SELECT id AS segment_id FROM segments WHERE audio_unit_id=? ORDER BY position", (unit_id,)
        ).fetchall()
    return [row["segment_id"] for row in rows]


def save_queue(database: Database, unit_id: str, segment_ids: list[str]) -> list[str]:
    if len(segment_ids) != len(set(segment_ids)):
        raise HTTPException(422, "An edit queue cannot contain a segment twice")
    with database.connect() as connection:
        valid_ids = {row["id"] for row in connection.execute(
            "SELECT id FROM segments WHERE audio_unit_id=?", (unit_id,)
        )}
        if not set(segment_ids) <= valid_ids:
            raise HTTPException(422, "Edit queue contains a missing or foreign segment")
        connection.execute("INSERT OR IGNORE INTO edit_queues VALUES (?)", (unit_id,))
        connection.execute("DELETE FROM edit_queue_items WHERE audio_unit_id=?", (unit_id,))
        connection.executemany(
            "INSERT INTO edit_queue_items VALUES (?,?,?)",
            [(unit_id, position, segment_id) for position, segment_id in enumerate(segment_ids)],
        )
    return segment_ids


def export_queue(database: Database, unit_id: str, source: Path, destination: Path):
    with database.connect() as connection:
        ids = queue_ids(connection, unit_id)
        rows = {row["id"]: row for row in connection.execute(
            "SELECT * FROM segments WHERE audio_unit_id=?", (unit_id,)
        )}
    if not ids:
        raise HTTPException(422, "Choose at least one segment to export")
    if len(ids) > 200:
        raise HTTPException(422, "Export supports at most 200 segments")
    segments = [rows[segment_id] for segment_id in ids]
    ranges = [(max(0, row["start_time"] - row["lead_in_seconds"]), row["end_time"]) for row in segments]
    if sum(end - start for start, end in ranges) > 3600:
        raise HTTPException(422, "Export is limited to one hour of audio")

    if len(ranges) == 1:
        start, end = ranges[0]
        filters = f"[0:a]atrim=start={start:g}:end={end:g},asetpts=PTS-STARTPTS[out]"
    else:
        branches = "".join(f"[s{index}]" for index in range(len(ranges)))
        pieces = [f"[0:a]asplit={len(ranges)}{branches}"]
        for index, (start, end) in enumerate(ranges):
            pieces.append(f"[s{index}]atrim=start={start:g}:end={end:g},asetpts=PTS-STARTPTS[a{index}]")
        inputs = "".join(f"[a{index}]" for index in range(len(ranges)))
        pieces.append(f"{inputs}concat=n={len(ranges)}:v=0:a=1[out]")
        filters = ";".join(pieces)

    run_audio_tool("ffmpeg", ["-nostdin", "-v", "error", "-y", "-i", str(source),
        "-filter_complex", filters, "-map", "[out]", "-ac", "1", "-ar", "16000",
        "-c:a", "pcm_s16le", str(destination)], timeout=600)
