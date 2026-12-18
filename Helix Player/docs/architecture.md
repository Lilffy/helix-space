# Helix Player Architecture

Version: v0.4.4 desktop packaging and model import. Last updated: 2026-10-18.

## Product and strategy

An English listening player for CET-4 practice, audio management, intensive listening, and AI-assisted learning. The long-term learning unit combines audio, transcript, segments, word timestamps, and AI analysis.

Web first: local browser plus Python FastAPI backend. A Windows single-file desktop build now wraps the same loopback app in WebView2; Android remains future work. Frontend: plain HTML/CSS/JavaScript. Storage: SQLite and a local uploads directory. Audio processing: FFmpeg. ASR: replaceable providers, initially faster-whisper. NLP: pluggable local or API providers.

## Data structures defined before implementation

- Imported ASR Model: model ID plus a manifest of SHA-256 hashes for `config.json`, `model.bin`, `tokenizer.json` and `vocabulary.txt`. The model ZIP contains only these files and `helix-model.json`. Installation validates names, size and hashes before an atomic move to `muse/models/imported/{model_id}`. A desktop build requires an installed model for Muse and transcription; the web development build retains cached/downloaded model fallback.

- AudioUnit: UUID, display name, original filename, internal stored filename, MIME type, byte size, UTC creation time and `material_type` (`general`, `cet4`, `cet6`, `gaokao`, `practice`, `talk`). Owns the original audio, transcript, segments and learning information. Type is editable metadata, not an automatic algorithm selector; old rows migrate to `general` without guessing from filenames.
- Segment: UUID, AudioUnit reference, ordering position, logical start/end seconds, optional question range, title, kind (`material`, `exam_intro`, `section_intro`), lead-in seconds (default 1, allowed 0-5), and part (`whole`, `body`, `prompt`, `question`; default `whole` for legacy records). New material generation creates separate body, question-group prompt and individual question Segments. Body/prompt segments have no question range; each question segment owns exactly one question number. Exam/section introductions use `whole`. Existing whole-material segments may still cover multiple questions.
- Question Marker: UUID, AudioUnit reference, optional Segment reference, question number and time in seconds. A marker assists segment generation; it is not the final playback unit.
- Transcript Word: integer ID, AudioUnit reference, ordering position, word text and start/end seconds.
- Edit Queue: one optional AudioUnit-owned row plus ordered items referring to existing Segment IDs. No row means the default chronological list; a saved empty row means nothing is selected. This order is independent of Segment.position and never changes original audio, question markers or transcript words.
- ASRProvider: `transcribe(audio_path) -> list[WordTimestamp]`, independent of HTTP and database concerns. The faster-whisper adapter uses the existing Muse model cache and auto GPU/CPU selection; alternate providers can implement the same contract.

SQLite foreign keys cascade owned records when an AudioUnit is deleted. Segment times must be nonnegative with end after start. Marker assignment is optional until segments are generated. v0.3 reuses imported Muse words or records provider words only for units with no transcript.

All AudioUnit types share playback, optional ASR, silence candidate detection, manual Seg editing and non-destructive audio editing. Upload accepts an optional multipart `material_type` (default `general`); `PATCH /api/audio-units/{id}` can update name and/or type. Muse remains an optional spoken-question detector. The transcript-based exam adapter is explicitly selected by `material_type`: CET-4 recognizes numbered news reports, conversations and passages; CET-6 recognizes numbered long conversations, listening passages, recordings, lectures, talks, speeches and reports. It runs only after the user requests a preview and only with matching prompts and question markers. Other types return a validation error rather than guessing exam boundaries. TED, Gaokao and practice use the shared generic tools; type-specific algorithms for them remain future work.

## Module boundaries

- `app/database.py`: schema, connections, foreign keys and transactions.
- `app/main.py`: local file storage and AudioUnit HTTP endpoints.
- `app/providers.py`: ASR contract and optional faster-whisper implementation; model dependencies load only during transcription.
- `app/segments.py`: validated segment/marker contracts, transactional segment operations, FFmpeg/ffprobe adapter and silence detection.
- `app/edits.py`: validated edit-queue persistence and FFmpeg concatenation of selected segments.
- `app/materials.py`: reviewable material grouping from explicit transcript titles and question-range prompts.
- `app/cet_slicer.py`: byte-for-byte copy of the supplied Muse CLI; algorithms remain unchanged.
- `app/muse.py`: subprocess jobs, original-output validation and transactional marker/transcript import.
- `app/muse_runner.py`: GPU runtime loading, cached model resolution and progress telemetry around the unchanged CLI.
- `app/model_store.py`: validates model ZIP entries and hashes, then atomically installs a model under the persistent data directory.
- `desktop.py`: frozen worker dispatch, loopback service and WebView2 window; uses `%LOCALAPPDATA%\HelixPlayer` for user data.
- `static/`: presentation, interactions and native browser audio playback.
- `static/segments.js`: segment list, editor, candidate review, import/export and bounded playback.
- `static/edits.js`: drag/keyboard reorder, queue selection, save and concatenated WAV download.
- `static/muse.js`: tasks, results, native report import, question markers and transcript rendering.
- `tests/`: isolated backend integration tests.

The backend stores files under UUID names, streams uploads in chunks and removes partial files after failed uploads. Browser seeking uses HTTP byte ranges. The server serves static frontend assets from the same origin for local operation, while API and presentation remain separate. No frontend build step or external CDN is required.

v0.3 renders each stored word as a seek button. Playback tracks the current word with binary search over ordered timestamps and keeps it visible inside the transcript pane. `POST /api/audio-units/{id}/transcript/transcribe` returns existing words without rerunning ASR; otherwise it calls the provider, validates finite ordered timestamps and saves words atomically while leaving segments and question markers intact. The local provider defaults to tiny.en, beam 1 and automatic GPU/CPU selection. Transcription is a synchronous request and can take time on uncached models; Muse remains the background processing path for full exam analysis.

v0.4.1 groups the same word buttons into sentence-length paragraphs, also breaking at substantial pauses or after long unpunctuated runs. It keeps a parallel button array for timestamp highlighting and seeking; line layout does not modify persisted words. The transcript uses a constrained English reading measure and a serif font on desktop and mobile.

v0.4 keeps edit order separate from timeline order. `PUT /api/audio-units/{id}/segments/edit-queue` accepts up to 200 unique, owned Segment IDs in export order, including an empty list. Queue saves are transactional; deleting a Segment cascades its queued item, and replacing all Segments resets the queue to the new chronological default. `GET /api/audio-units/{id}/segments/edit-queue/audio` uses FFmpeg `atrim`, `asetpts` and `concat` on the original source and returns a temporary mono 16-kHz PCM WAV, removed after delivery. The export uses each segment's effective playback start (including its configured lead-in), so adjacent segments may repeat that lead-in at their join. Exports are limited to 200 segments and one hour of output. Neither queue save nor export rewrites source audio or learning data.

## Muse integration constraint

The original `cet_slicer (1).py` was supplied on 2026-10-15 and copied without modification to `app/cet_slicer.py`. Both SHA256 hashes are `A72B55DB915A7A43758AEE7F2A15983570453AB148CAB4593448E7D25CF4ED9E`. Existing word timestamps, number normalization, candidate scoring, sequence constraints, silence snapping and exports remain unchanged.

Muse's report contains `duration_seconds`, `expected_questions`, `located_questions`, `missing_questions`, `cuts`, `slices` and diagnostics. Each cut has `number`, `marker_time`, `cut_time`, confidence/source/phrase. Its transcript contains audio/model/metadata and words with word/start/end/probability. The adapter imports `marker_time` as the question marker time; `cut_time` remains a snapped clip boundary in the original report. Raw question clips never become material Segments automatically.

## Muse task contract

MuseOptions contains a tiny/base/small/medium model (optionally `.en`), expected question count 1-100, device (`auto`, `cpu`, `cuda`) and beam size (1 or 5). Defaults are tiny.en, auto device and beam 1 for fast analysis, with an explicit accuracy tradeoff. Auto selects CUDA when the GPU and required libraries are available, otherwise CPU. CUDA uses float16, CPU uses int8. Optional dependencies are in `requirements-muse.txt`; project-local Windows GPU libraries are in `requirements-muse-gpu.txt`. Models are cached under `data/muse/models`. PyAV is constrained below 17 because faster-whisper 1.2.1's `av.open(metadata_errors=...)` failed with installed PyAV 19 in real testing.

The runner resolves complete cached models locally before contacting the Hub, then passes a local path to the original CLI to avoid redundant online checks. Missing models download before inference. The subprocess disables Xet transfers and uses the standard Hub HTTP download path. Windows NVIDIA DLL directories are added only inside the runner. Progress JSON records initialization, download, loading, transcription, question detection, export, completion/failure, selected device and elapsed time. The API reports elapsed time for active tasks without estimating percentages. Progress-write failures do not abort inference.

The `muse_jobs` table stores UUID, AudioUnit ownership, queued/running/succeeded/partial/failed status, serialized options, error and UTC creation time. One worker launches the unchanged CLI as a subprocess with a 60-minute timeout. Native exports and logs live under `data/muse/{job_id}/`. Exit 1 with valid reports is partial success (missing questions); unexpected exit, invalid output or timeout fails the job. Startup marks interrupted jobs failed. Run one uvicorn worker; this local release has no distributed scheduler or cancellation endpoint.

Task outputs are reviewed before applying. Applying atomically replaces only markers and transcript words, preserving existing material segments and reassociating markers by original timestamps. Conflicting segment ranges roll back the import. External report/transcript pairs can also be imported: duration and timestamps are validated, but equal duration alone cannot prove recording identity. Use reports from the matching original audio.

The provided CLI identifies question introductions but does not emit listening-material start boundaries. A separate material adapter now matches explicit `News report N`, `Conversation N` and `Passage N` transcript titles to a unique following question-range prompt of the same material kind. It reuses Muse's lexical/number parser without changing its recognition algorithms. Supported prompts include `Questions 1 and 2 ... based on ...`, `Questions 5 to 7 ...`, and hyphenated/singular ASR variants. Non-adjacent `and` endpoints are not treated as inclusive ranges.

`POST /api/audio-units/{id}/segments/materials` returns `{document, materials}`: a standard SegmentDocument and title/group-prompt evidence for each candidate. Each material begins at its spoken title, which remains inside the body segment. The body ends at the question-group prompt; the prompt ends at the first individual question marker. Every question becomes its own segment, ending at the next question or the next material title, section/directions header, or audio end. This retains the post-question answering pause. The initial exam announcement and section directions remain separate named segments. All question markers in each group must exactly match its announced range and occur after the group prompt; missing, ambiguous or conflicting evidence rejects the preview without changes. No question timestamps are fabricated. CET-6 lecture/talk/speech/report headings can match a prompt referring to a `recording`, reflecting the official [CET-6 listening categories](https://cet.neea.edu.cn/xhtml1/folder/16113/1586-1.htm). No fixed question-group size is hardcoded.

The frontend's **按题型细分** command previews candidates and states how many existing segments will be replaced. Cancel makes no changes. Saving uses the existing atomic SegmentDocument replacement, reassigns markers and keeps transcript words. Applying Muse results itself still preserves the current segmentation. Acoustic silence chunks and transcript-based parts are separate choices; no fixed CET question grouping is hardcoded.

Muse routes:

- `GET /api/muse/status`: dependency readiness.
- `GET/POST /api/audio-units/{id}/muse/jobs`: list/start tasks; POST returns 202.
- `GET /api/audio-units/{id}/muse/jobs/{job_id}`: status and completed summary.
- `POST /api/audio-units/{id}/muse/jobs/{job_id}/apply`: import stored outputs.
- `GET /api/audio-units/{id}/muse/jobs/{job_id}/files/{filename}`: owned logs, reports or generated question WAVs only.
- `POST /api/audio-units/{id}/muse/import`: native `{report, transcript}` pair.

Only one task may be active (409 otherwise). Materials undergoing analysis cannot be deleted. Deletion removes owned job records/outputs while retaining the shared model cache. Browser polling is scoped to material selection. Result application never runs automatically.

## v0.2 data and behavior

SegmentSpec contains `start_time`, `end_time`, optional `question_start` / `question_end`, title, kind, `lead_in_seconds` and `part`. Persisted segments also have UUID, AudioUnit ownership and chronological zero-based position. Logical intervals may have gaps but must not overlap or exceed the measured duration. Annotated question ranges increase without overlap. Introduction types reject question ranges and material parts. Body/prompt parts reject question ranges; question parts require a single number. Legacy `whole` segments retain optional ranges for backward compatibility.

The API derives `playback_start_time = max(0, start_time - lead_in_seconds)`. Browser segment playback, progress markers, displayed clip start times and FFmpeg WAV exports use this effective start. Logical intervals and marker assignment remain unchanged, so one-second playback overlap never duplicates or shifts question ownership. Highlighting follows the actively played segment during its lead-in. Repeated edits/imports cannot accumulate padding because the original start and lead-in remain separate fields. The editor exposes title, type, original start and configurable lead-in. JSON export preserves the new fields while older JSON defaults to material type and one-second lead-in.

SegmentDocument contains 1-1000 SegmentSpecs and optional `question_markers` (`question_number`, `time`). Imported markers have strictly increasing numbers and times, and must be within the audio. Assignment uses half-open segment intervals `[start, end)` only for material `whole` or `question` parts; markers in gaps or body/prompt/introduction segments remain unassigned. A marker conflicting with an annotated range rejects the operation. Segment changes reassign markers transactionally. Import replaces segments and markers together only after validation; failed operations roll back.

Segment labels show part/type names for bodies, prompts and introductions, and the explicitly annotated question number for individual questions. Legacy whole-material segments show an annotated range or derive it from assigned markers; consecutive numbers are compressed (Q1-Q3), while gaps remain explicit (Q1, Q3). Derived labels are not written into manual range fields. The editor's single-question type accepts one question number and mirrors its end field. Names, parts and lead-in settings survive editing and JSON exchange.

Automatic fallback uses FFmpeg `silencedetect` (-35 dB, at least 1 second of silence). Internal silence midpoints become candidate boundaries when both neighboring pieces are at least 5 seconds long. Leading/trailing silence is not split. This produces acoustic candidates, not CET material/question recognition; no question numbers are inferred. No suitable internal silence yields one full-length candidate. Detection returns a preview without changing saved data. The user reviews and saves it explicitly, then can adjust boundaries and question ranges.

Playback seeks within the original audio; selecting a segment pauses at its end using browser timeupdate events. This is listening-oriented, not sample-accurate editing. Manual seeking leaves bounded playback. Progress markers and current-segment highlighting follow the original audio timeline. WAV clips are generated on request by FFmpeg and cleaned after delivery; originals remain untouched. JSON export round-trips the application's own SegmentDocument.

Segment routes under `/api/audio-units/{id}`:

- `POST /segments`: add a SegmentSpec.
- `PATCH /segments/{segment_id}`: replace a segment's timing/question fields, retaining its ID.
- `DELETE /segments/{segment_id}`: delete a segment and reassign markers.
- `PUT /segments`: atomically replace segments and markers with SegmentDocument.
- `POST /segments/detect`: return silence-based candidates without persisting them.
- `POST /segments/materials`: return body, prompt, single-question and introduction candidates using already-applied transcript and markers.
- `GET /segments/{segment_id}/audio`: download the segment as WAV.

FFmpeg/ffprobe absence returns 503, invalid audio/ranges return 422, and processing timeout returns 504. Processing uses worker threads and subprocess argument arrays with no shell. Default timeout is 20 seconds for probing and 180 seconds for detection/clip generation. Database initialization additively migrates old segment tables with title, kind, lead-in and part columns, preserving existing IDs, original times, marker ownership and question ranges. Existing records default to `part=whole`; only an explicit reviewed replacement generates fine-grained parts.

## Roadmap

1. v0.1: FastAPI, audio upload, AudioUnit management, HTML playback. Implemented.
2. v0.2: Segment CRUD, JSON exchange, silence candidates, SegList, WAV clips, original Muse integration and reviewed material grouping from explicit transcript evidence implemented. Recordings without reliable material titles/prompts still require manual boundaries.
3. v0.3: Replaceable faster-whisper provider, word timestamps, word click seeking and playback highlighting. Implemented.
4. v0.4: Non-destructive segment selection/reordering, concatenation and WAV export using FFmpeg. Implemented.
5. v0.5: NLP, connected-speech analysis and learning suggestions.

The five UI areas are playback progress, AudioUnit list, SegList, SegEdit, and transcript. v0.2 adds the responsive segment sidebar, editor, candidate review, Muse task controls/results, separate marker navigation and transcript display. v0.3 adds word seeking/highlighting. v0.4 adds the audio-edit queue with drag and arrow controls, selection, persistence, and concatenated WAV export.

## Development rules

Preserve Muse algorithms. Keep modules independent. Design new data structures before implementing features. Test generated code. Update this document for important architecture changes. Product decisions belong to the human owner; Codex implements, refactors and tests.
