"""Reviewable material boundaries from explicit CET transcript headings."""

from fastapi import HTTPException

from app.cet_slicer import flatten_words, parse_number
from app.segments import MarkerSpec, SegmentDocument, SegmentSpec, validate_segments


TITLE_KINDS = {
    'cet4': {'news', 'conversation', 'passage'},
    'cet6': {'conversation', 'passage', 'recording', 'lecture', 'talk', 'speech', 'report'},
}
RECORDING_KINDS = {'recording', 'lecture', 'talk', 'speech', 'report'}
KIND_LABELS = {
    'news': '新闻', 'conversation': '对话', 'passage': '篇章',
    'recording': '录音', 'lecture': '讲座', 'talk': '讲话',
    'speech': '讲话', 'report': '报道',
}


def _group(kind: str) -> str:
    return 'recording' if kind in RECORDING_KINDS else kind


def material_preview(words: list[dict], markers: list[dict], duration: float, material_type: str = 'cet4'):
    if material_type not in TITLE_KINDS:
        raise HTTPException(422, '按题型细分仅适用于四级或六级；其他材料请使用静音分段或手动编辑')
    tokens = flatten_words(words)
    titles, headers, section_starts, sections = [], [], [], []
    for index, token in enumerate(tokens):
        kind, offset = None, 1
        if token.normalized == "news" and index + 1 < len(tokens) and tokens[index + 1].normalized == "report":
            kind, offset = "news", 2
        elif token.normalized in TITLE_KINDS[material_type] and not (
                token.normalized == 'report' and index and tokens[index - 1].normalized == 'news'):
            kind = token.normalized
        if kind in TITLE_KINDS[material_type]:
            number = parse_number(tokens, index + offset)
            if number and number[0] > 0:
                start = token.start
                if kind == 'conversation' and index and tokens[index - 1].normalized == 'long':
                    start = tokens[index - 1].start
                if kind == 'passage' and index and tokens[index - 1].normalized == 'listening':
                    start = tokens[index - 1].start
                titles.append({"kind": kind, "number": number[0], "start": start})
        if token.normalized == "section" and index + 1 < len(tokens) and tokens[index + 1].normalized in ("a", "b", "c"):
            if "directions" in [item.normalized for item in tokens[index + 2:index + 5]]:
                section_starts.append(token.start)
                sections.append({'start': token.start, 'label': tokens[index + 1].normalized.upper()})
        if token.normalized not in ("question", "questions"):
            continue
        first = parse_number(tokens, index + 1)
        if not first:
            continue
        start, used = first
        cursor = index + 1 + used
        if cursor >= len(tokens):
            continue
        separator = tokens[cursor].normalized
        if separator in ("to", "through", "and"):
            second = parse_number(tokens, cursor + 1)
            after = cursor + 1 + (second[1] if second else 0)
        elif "-" in tokens[cursor].text or "–" in tokens[cursor].text:
            second = parse_number(tokens, cursor)
            after = cursor + (second[1] if second else 0)
        else:
            continue
        if not second or not 1 <= start < second[0] <= 100:
            continue
        # "and" is only an inclusive range when it names adjacent questions.
        if separator == "and" and second[0] != start + 1:
            continue
        tail_tokens = tokens[after:after + 12]
        tail = [item.normalized for item in tail_tokens]
        if not any(tail[i:i + 2] == ["based", "on"] for i in range(len(tail) - 1)):
            continue
        header_kind = None
        for reference, value in enumerate(tail):
            if value == 'news' and tail[reference:reference + 2] == ['news', 'report']:
                header_kind = 'news'
                reference_end = tail_tokens[reference + 1].end
                break
            if value in TITLE_KINDS[material_type]:
                header_kind = value
                reference_end = tail_tokens[reference].end
                break
        if header_kind:
            headers.append({"kind": _group(header_kind), "start": token.start, "reference_end": reference_end, "first": start, "last": second[0]})
    if not titles or not markers:
        raise HTTPException(422, "缺少材料标题或题号标记，无法按材料自动分段；请先应用 Muse 结果，或手动划分材料")
    specs, evidence, cursor = [], [], 0.0
    for index, title in enumerate(titles):
        end = titles[index + 1]["start"] if index + 1 < len(titles) else duration
        end = min([end, *(time for time in section_starts if title["start"] < time < end)])
        matches = [header for header in headers if header["kind"] == _group(title["kind"]) and title["start"] < header["start"] < end]
        if len(matches) != 1:
            raise HTTPException(422, "材料标题与题组提示未能唯一对应，请手动调整分段；现有分段未修改")
        header = matches[0]
        material_markers = sorted((marker for marker in markers if title["start"] <= marker["time"] < end), key=lambda marker: marker["time"])
        expected = list(range(header["first"], header["last"] + 1))
        if [marker["question_number"] for marker in material_markers] != expected:
            raise HTTPException(422, "题号缺失或与题组范围冲突，无法逐题分段；请核对 Muse 题号标记，现有分段未修改")
        times = [header["start"], *(marker["time"] for marker in material_markers)]
        if material_markers[0]["time"] < header["reference_end"] or any(left >= right for left, right in zip(times, times[1:])):
            raise HTTPException(422, "题前提示与单题时间冲突，请核对题号标记；现有分段未修改")
        label = KIND_LABELS[title["kind"]]
        material_title = f"{label} {title['number']}"
        if cursor < title["start"]:
            gap_sections = [section for section in sections if cursor <= section['start'] < title["start"]]
            boundaries = sorted({cursor, title["start"], *(section['start'] for section in gap_sections)})
            for intro_start, intro_end in zip(boundaries, boundaries[1:]):
                section = next((item for item in gap_sections if item['start'] == intro_start), None)
                intro_title = f"Section {section['label']} · 题型介绍" if section else '考试说明' if intro_start == 0 else '过渡说明'
                kind = 'section_intro' if section or intro_start != 0 else 'exam_intro'
                specs.append(SegmentSpec(start_time=intro_start, end_time=intro_end, title=intro_title, kind=kind))
                evidence.append({'title': intro_title, 'group_prompt_time': None})
        parts = [
            SegmentSpec(start_time=title["start"], end_time=header["start"], title=f"{material_title} · 正文", part="body"),
            SegmentSpec(start_time=header["start"], end_time=material_markers[0]["time"], title=f"{material_title} · 题前提示", part="prompt"),
        ]
        for position, marker in enumerate(material_markers):
            question = marker["question_number"]
            question_end = material_markers[position + 1]["time"] if position + 1 < len(material_markers) else end
            parts.append(SegmentSpec(start_time=marker["time"], end_time=question_end,
                                     title=f"{material_title} · 问题 {question}", part="question",
                                     question_start=question, question_end=question))
        specs.extend(parts)
        evidence.extend({"title": part.title, "group_prompt_time": header["start"]} for part in parts)
        cursor = end
    validate_segments([spec.model_dump() for spec in specs], duration)
    if any(not any(spec.part == 'question' and spec.start_time <= marker["time"] < spec.end_time for spec in specs) for marker in markers):
        raise HTTPException(422, "有题号位于候选材料之外，无法完整自动分组；现有分段未修改")
    return {"document": SegmentDocument(segments=specs, question_markers=[MarkerSpec(**{key: marker[key] for key in ("question_number", "time")}) for marker in markers]).model_dump(), "materials": evidence}
