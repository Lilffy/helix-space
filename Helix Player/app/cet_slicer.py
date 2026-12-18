#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""CET-4 听力自动切片工具。

核心思路：
1. 用 faster-whisper 取得词级时间戳；
2. 将英文数字词和阿拉伯数字统一为题号；
3. 只接受按 1→N 顺序出现的 ``Question N`` 候选；
4. 将切点吸附到附近静音区，避免切断单词；
5. 输出逐题音频、词级时间戳和校验报告。

安装：
    pip install faster-whisper pydub
并确保系统可以调用 ffmpeg。

示例：
    python CET-4听力自动切片.py sample.mp3 --out ./slices --expected 25
    python CET-4听力自动切片.py sample.mp3 --out ./slices --model medium --concat

如果个别题号漏识别，可创建 corrections.json：
    {"7": 312.48, "18": 911.20}
然后传入：
    --corrections corrections.json
"""

from __future__ import annotations

import argparse
import json
import math
import re
import shutil
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple


ONES = {
    "zero": 0,
    "one": 1,
    "two": 2,
    "three": 3,
    "four": 4,
    "five": 5,
    "six": 6,
    "seven": 7,
    "eight": 8,
    "nine": 9,
    "ten": 10,
    "eleven": 11,
    "twelve": 12,
    "thirteen": 13,
    "fourteen": 14,
    "fifteen": 15,
    "sixteen": 16,
    "seventeen": 17,
    "eighteen": 18,
    "nineteen": 19,
}
TENS = {
    "twenty": 20,
    "thirty": 30,
    "forty": 40,
    "fifty": 50,
    "sixty": 60,
    "seventy": 70,
    "eighty": 80,
    "ninety": 90,
}


@dataclass
class TimedToken:
    text: str
    normalized: str
    start: float
    end: float
    probability: Optional[float]
    source_word_index: int


@dataclass
class Candidate:
    number: int
    time: float
    end: float
    score: float
    token_index: int
    phrase: str
    reason: str


@dataclass
class CutPoint:
    number: int
    marker_time: float
    cut_time: float
    confidence: str
    source: str
    phrase: str


def fail(message: str, code: int = 2) -> None:
    print(f"错误：{message}", file=sys.stderr)
    raise SystemExit(code)


def lexical_parts(text: str) -> List[str]:
    """把一个 Whisper word 拆成可比较的词元，保留数字。"""
    return re.findall(r"[a-z]+|\d+", text.lower().replace("’", "'"))


def parse_number(tokens: Sequence[TimedToken], start: int) -> Optional[Tuple[int, int]]:
    """从 start 解析 0~99 的英文/阿拉伯数字，返回 (值, 消耗词元数)。"""
    if start >= len(tokens):
        return None
    first = tokens[start].normalized
    if first.isdigit():
        return int(first), 1
    if first in ONES:
        return ONES[first], 1
    if first in TENS:
        value = TENS[first]
        if start + 1 < len(tokens) and tokens[start + 1].normalized in ONES:
            tail = ONES[tokens[start + 1].normalized]
            if 0 < tail < 10:
                return value + tail, 2
        return value, 1
    return None


def flatten_words(words: Sequence[Dict[str, Any]]) -> List[TimedToken]:
    result: List[TimedToken] = []
    for word_index, word in enumerate(words):
        raw = str(word.get("word", ""))
        parts = lexical_parts(raw)
        for part in parts:
            result.append(
                TimedToken(
                    text=raw,
                    normalized=part,
                    start=float(word["start"]),
                    end=float(word["end"]),
                    probability=(
                        None
                        if word.get("probability") is None
                        else float(word["probability"])
                    ),
                    source_word_index=word_index,
                )
            )
    return result


def context_phrase(tokens: Sequence[TimedToken], index: int, radius: int = 5) -> str:
    lo = max(0, index - radius)
    hi = min(len(tokens), index + radius + 1)
    return " ".join(token.normalized for token in tokens[lo:hi])


def discover_candidates(tokens: Sequence[TimedToken], expected: int) -> List[Candidate]:
    candidates: List[Candidate] = []
    for i, token in enumerate(tokens):
        if token.normalized not in {"question", "questions"}:
            continue

        j = i + 1
        used_number_word = False
        if j < len(tokens) and tokens[j].normalized in {"number", "no"}:
            used_number_word = True
            j += 1

        parsed = parse_number(tokens, j)
        if parsed is None:
            continue
        number, consumed = parsed
        if not (1 <= number <= expected):
            continue

        score = 4.0 if token.normalized == "question" else 1.5
        reasons = ["singular" if token.normalized == "question" else "plural"]
        if used_number_word:
            score += 0.5
            reasons.append("number-word")

        probability_values = [
            item.probability
            for item in tokens[i : min(len(tokens), j + consumed)]
            if item.probability is not None
        ]
        if probability_values:
            mean_probability = sum(probability_values) / len(probability_values)
            score += max(-1.0, min(1.0, (mean_probability - 0.5) * 2.0))
            reasons.append(f"p={mean_probability:.2f}")

        # “Questions 1 to 4 are based on ...” 是题组说明，不是第 1 题切点。
        after = j + consumed
        if after < len(tokens) and tokens[after].normalized in {
            "to",
            "through",
            "and",
            "until",
        }:
            next_number = parse_number(tokens, after + 1)
            if next_number is not None and next_number[0] > number:
                score -= 8.0
                reasons.append("range-header")

        # 常见真题提示语会提高可信度。
        previous = {t.normalized for t in tokens[max(0, i - 4) : i]}
        if previous.intersection({"answer", "now", "next"}):
            score += 0.4
            reasons.append("cue")

        candidates.append(
            Candidate(
                number=number,
                time=token.start,
                end=tokens[min(len(tokens) - 1, j + consumed - 1)].end,
                score=score,
                token_index=i,
                phrase=context_phrase(tokens, i),
                reason=",".join(reasons),
            )
        )
    return candidates


def choose_ordered_candidates(
    candidates: Sequence[Candidate], expected: int, min_score: float
) -> Tuple[Dict[int, Candidate], Dict[int, List[Candidate]]]:
    """按题号顺序选候选；同题重复时选分数最高且位于上一题之后者。"""
    grouped: Dict[int, List[Candidate]] = {number: [] for number in range(1, expected + 1)}
    for candidate in candidates:
        grouped[candidate.number].append(candidate)
    for values in grouped.values():
        values.sort(key=lambda item: item.time)

    chosen: Dict[int, Candidate] = {}
    previous_time = -math.inf
    for number in range(1, expected + 1):
        viable = [
            candidate
            for candidate in grouped[number]
            if candidate.score >= min_score and candidate.time > previous_time + 0.15
        ]
        if not viable:
            continue
        # 分数优先；分数相同则优先较早出现者。
        best = max(viable, key=lambda item: (item.score, -item.time))
        chosen[number] = best
        previous_time = best.time
    return chosen, grouped


def load_corrections(path: Optional[Path], expected: int) -> Dict[int, float]:
    if path is None:
        return {}
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        fail(f"无法读取 corrections 文件：{exc}")
    if not isinstance(raw, dict):
        fail("corrections 必须是 JSON 对象，例如 {\"7\": 312.48}")

    result: Dict[int, float] = {}
    for key, value in raw.items():
        try:
            number = int(key)
            seconds = float(value)
        except (TypeError, ValueError):
            fail(f"非法 corrections 条目：{key!r}: {value!r}")
        if not (1 <= number <= expected) or seconds < 0:
            fail(f"corrections 超出范围：第 {number} 题 = {seconds}")
        result[number] = seconds
    return result


def snap_to_silence(audio: Any, seconds: float, search_ms: int, min_silence_ms: int) -> float:
    """将候选时间吸附到附近静音区中点；找不到静音则保留原值。"""
    from pydub.silence import detect_silence

    target_ms = int(round(seconds * 1000))
    left = max(0, target_ms - search_ms)
    right = min(len(audio), target_ms + search_ms)
    if right <= left:
        return seconds

    chunk = audio[left:right]
    base_dbfs = audio.dBFS
    threshold = -40.0 if not math.isfinite(base_dbfs) else base_dbfs - 16.0
    intervals = detect_silence(
        chunk,
        min_silence_len=min_silence_ms,
        silence_thresh=threshold,
        seek_step=5,
    )
    if not intervals:
        return seconds

    centers = [left + (start + end) / 2.0 for start, end in intervals]
    nearest = min(centers, key=lambda center: abs(center - target_ms))
    # 不让“吸附”跨太远；search_ms 本身只是搜索窗，不代表都合理。
    if abs(nearest - target_ms) > search_ms:
        return seconds
    return nearest / 1000.0


def transcribe_audio(audio_path: Path, model_name: str, device: str, compute_type: str,
                     language: str, beam_size: int) -> Tuple[List[Dict[str, Any]], Dict[str, Any]]:
    try:
        from faster_whisper import WhisperModel
    except ImportError:
        fail("缺少 faster-whisper。请先运行：pip install faster-whisper pydub")

    print(f"[1/4] 加载 Whisper 模型：{model_name}")
    try:
        model = WhisperModel(model_name, device=device, compute_type=compute_type)
        segments, info = model.transcribe(
            str(audio_path),
            language=language,
            beam_size=beam_size,
            word_timestamps=True,
            vad_filter=True,
            condition_on_previous_text=True,
        )
    except Exception as exc:
        fail(f"Whisper 转写启动失败：{exc}")

    words: List[Dict[str, Any]] = []
    segment_rows: List[Dict[str, Any]] = []
    try:
        for segment in segments:
            segment_words = []
            for word in segment.words or []:
                row = {
                    "word": word.word,
                    "start": float(word.start),
                    "end": float(word.end),
                    "probability": (
                        None if word.probability is None else float(word.probability)
                    ),
                }
                words.append(row)
                segment_words.append(row)
            segment_rows.append(
                {
                    "start": float(segment.start),
                    "end": float(segment.end),
                    "text": segment.text,
                    "words": segment_words,
                }
            )
    except Exception as exc:
        fail(f"Whisper 转写过程中失败：{exc}")

    metadata = {
        "language": getattr(info, "language", language),
        "language_probability": getattr(info, "language_probability", None),
        "duration": getattr(info, "duration", None),
        "segments": segment_rows,
    }
    return words, metadata


def ensure_strictly_increasing(cuts: Dict[int, CutPoint]) -> None:
    ordered = [cuts[number] for number in sorted(cuts)]
    for previous, current in zip(ordered, ordered[1:]):
        if current.cut_time <= previous.cut_time:
            # 静音吸附偶尔可能把相邻点吸到同一个静音区；退回识别时间。
            current.cut_time = current.marker_time
        if current.cut_time <= previous.cut_time:
            fail(
                f"第 {previous.number}、{current.number} 题切点不递增，"
                "请用 --corrections 手动指定时间"
            )


def format_timestamp(seconds: float) -> str:
    minutes, sec = divmod(max(0.0, seconds), 60.0)
    return f"{int(minutes):02d}:{sec:06.3f}"


def export_slices(
    audio: Any,
    cuts: Dict[int, CutPoint],
    out_dir: Path,
    audio_format: str,
    bitrate: str,
    concat: bool,
) -> List[Dict[str, Any]]:
    ordered_numbers = sorted(cuts)
    rows: List[Dict[str, Any]] = []
    combined = None

    for index, number in enumerate(ordered_numbers):
        cut = cuts[number]
        start_ms = max(0, int(round(cut.cut_time * 1000)))
        if index + 1 < len(ordered_numbers):
            next_number = ordered_numbers[index + 1]
            end_ms = int(round(cuts[next_number].cut_time * 1000))
        else:
            end_ms = len(audio)
        if end_ms <= start_ms:
            continue

        clip = audio[start_ms:end_ms]
        filename = f"question_{number:02d}.{audio_format}"
        export_args: Dict[str, Any] = {"format": audio_format}
        if audio_format in {"mp3", "ogg"}:
            export_args["bitrate"] = bitrate
        clip.export(out_dir / filename, **export_args)
        if concat:
            combined = clip if combined is None else combined + clip
        rows.append(
            {
                "question": number,
                "file": filename,
                "start": start_ms / 1000.0,
                "end": end_ms / 1000.0,
                "duration": (end_ms - start_ms) / 1000.0,
                "start_text": format_timestamp(start_ms / 1000.0),
                "end_text": format_timestamp(end_ms / 1000.0),
            }
        )

    if concat and combined is not None:
        filename = f"all_questions.{audio_format}"
        export_args = {"format": audio_format}
        if audio_format in {"mp3", "ogg"}:
            export_args["bitrate"] = bitrate
        combined.export(out_dir / filename, **export_args)
    return rows


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="使用 Whisper 词级时间戳、题号顺序约束和静音吸附切分 CET-4 听力音频。"
    )
    parser.add_argument("audio", type=Path, help="输入音频文件")
    parser.add_argument("--out", type=Path, default=Path("slices"), help="输出目录")
    parser.add_argument("--expected", type=int, default=25, help="预期题数，默认 25")
    parser.add_argument("--model", default="small.en", help="faster-whisper 模型，默认 small.en")
    parser.add_argument("--device", default="auto", choices=["auto", "cpu", "cuda"], help="推理设备")
    parser.add_argument("--compute-type", default="default", help="如 default、int8、float16")
    parser.add_argument("--language", default="en", help="音频语言，默认 en")
    parser.add_argument("--beam-size", type=int, default=5, help="Whisper beam size")
    parser.add_argument("--min-score", type=float, default=1.0, help="题号候选最低分")
    parser.add_argument("--silence-search-ms", type=int, default=900, help="切点两侧静音搜索范围")
    parser.add_argument("--min-silence-ms", type=int, default=220, help="最短静音长度")
    parser.add_argument("--corrections", type=Path, help="手工修正 JSON：题号到秒数")
    parser.add_argument("--format", default="mp3", choices=["mp3", "wav", "flac", "ogg"], help="切片格式")
    parser.add_argument("--bitrate", default="192k", help="有损格式码率")
    parser.add_argument("--concat", action="store_true", help="另存重新拼接的 all_questions 音频")
    parser.add_argument("--overwrite", action="store_true", help="允许覆盖已有输出目录")
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = build_parser().parse_args(argv)
    if args.expected <= 0:
        fail("--expected 必须大于 0")
    if args.beam_size <= 0:
        fail("--beam-size 必须大于 0")
    if not args.audio.is_file():
        fail(f"找不到输入音频：{args.audio}")
    if shutil.which("ffmpeg") is None and args.audio.suffix.lower() != ".wav":
        fail("未找到 ffmpeg；请先安装并确保 ffmpeg 在 PATH 中")

    if args.out.exists() and any(args.out.iterdir()):
        if not args.overwrite:
            fail(f"输出目录非空：{args.out}；如需覆盖请加 --overwrite")
        shutil.rmtree(args.out)
    args.out.mkdir(parents=True, exist_ok=True)

    words, transcript_meta = transcribe_audio(
        args.audio,
        args.model,
        args.device,
        args.compute_type,
        args.language,
        args.beam_size,
    )
    if not words:
        fail("Whisper 没有返回带时间戳的词")

    print(f"[2/4] 分析 {len(words)} 个词级时间戳")
    tokens = flatten_words(words)
    candidates = discover_candidates(tokens, args.expected)
    chosen, grouped = choose_ordered_candidates(candidates, args.expected, args.min_score)
    corrections = load_corrections(args.corrections, args.expected)

    try:
        from pydub import AudioSegment
        audio = AudioSegment.from_file(args.audio)
    except ImportError:
        fail("缺少 pydub。请先运行：pip install faster-whisper pydub")
    except Exception as exc:
        fail(f"无法读取音频：{exc}")

    duration_seconds = len(audio) / 1000.0
    cuts: Dict[int, CutPoint] = {}
    for number, candidate in chosen.items():
        snapped = snap_to_silence(
            audio,
            candidate.time,
            args.silence_search_ms,
            args.min_silence_ms,
        )
        cuts[number] = CutPoint(
            number=number,
            marker_time=candidate.time,
            cut_time=snapped,
            confidence="high" if candidate.score >= 4.0 else "medium",
            source="whisper+sequence+silence",
            phrase=candidate.phrase,
        )

    for number, seconds in corrections.items():
        if seconds > duration_seconds:
            fail(f"第 {number} 题手工切点超过音频总时长")
        cuts[number] = CutPoint(
            number=number,
            marker_time=seconds,
            cut_time=seconds,
            confidence="manual",
            source="correction",
            phrase="manual correction",
        )

    ensure_strictly_increasing(cuts)
    missing = [number for number in range(1, args.expected + 1) if number not in cuts]

    print(f"[3/4] 已定位 {len(cuts)}/{args.expected} 题；导出切片")
    slices = export_slices(audio, cuts, args.out, args.format, args.bitrate, args.concat)

    transcript_payload = {
        "audio": str(args.audio),
        "model": args.model,
        "metadata": transcript_meta,
        "words": words,
    }
    (args.out / "transcript_words.json").write_text(
        json.dumps(transcript_payload, ensure_ascii=False, indent=2), encoding="utf-8"
    )

    report = {
        "audio": str(args.audio),
        "duration_seconds": duration_seconds,
        "expected_questions": args.expected,
        "located_questions": len(cuts),
        "missing_questions": missing,
        "cuts": [asdict(cuts[number]) for number in sorted(cuts)],
        "slices": slices,
        "all_candidates": [asdict(candidate) for candidate in candidates],
        "candidate_count_by_question": {
            str(number): len(values) for number, values in grouped.items()
        },
        "notes": (
            "全部题号已定位。"
            if not missing
            else "存在漏识别题号；请试听相邻切片，并用 --corrections 补充秒数后重跑。"
        ),
    }
    (args.out / "slice_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8"
    )

    print("[4/4] 完成")
    if missing:
        print("漏识别题号：" + ", ".join(map(str, missing)))
        print("请在 corrections.json 中填写对应秒数后重跑。")
        return 1
    print(f"输出目录：{args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
