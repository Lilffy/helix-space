# Helix Player

Local English listening workspace. Web v0.4.4 uses FastAPI, SQLite, and plain HTML/CSS/JavaScript, with optional local Muse analysis. Basic playback requires no AI model or cloud service.

## Windows desktop package

`dist/HelixPlayer.exe` is a single-file Windows app. It includes the local backend, desktop window, faster-whisper inference runtime, FFmpeg/ffprobe and UI assets, but **not the Whisper model**. `dist/Helix-model-tiny.en.zip` is the separate offline model. Neither package contains personal audio, transcripts or the project's `data/` folder. The EXE is about 171 MiB and the model ZIP about 67 MiB.

Run `HelixPlayer.exe` directly. Playback, uploads and manual Segments work without a model. For transcription and Muse, click **语音模型**, select `Helix-model-tiny.en.zip`, and import it; keep the ZIP intact rather than extracting it. The model is SHA-256 checked and installed under `%LOCALAPPDATA%\HelixPlayer\muse\models\imported\tiny.en`; audio and SQLite data also live in `%LOCALAPPDATA%\HelixPlayer`. Replacing the EXE does not erase this directory. This is a local application, not a public website. Windows 10/11 and the Microsoft Edge WebView2 runtime are needed for the desktop window. GPU libraries are not bundled; Auto uses CPU when a suitable GPU runtime is absent.

To rebuild on Windows with Python 3.12, install `requirements-desktop.txt` into `.venv`, provide `ffmpeg.exe` and `ffprobe.exe` at `D:\ffmpeg\bin`, then run `scripts/build-desktop.ps1`. To recreate the model ZIP from the complete local cache, run `python -m scripts.export_model`. `HelixPlayer.exe --self-test` checks bundled dependencies without opening a window. The ZIP manifest lists hashes and its model source, [Systran/faster-whisper-tiny.en](https://huggingface.co/Systran/faster-whisper-tiny.en).

The bundled Gyan FFmpeg build identifies itself as GPLv3. Its license and build README are copied beside the EXE by the build script; the README records the corresponding FFmpeg source commit. **Before public redistribution, review the license obligations and make the corresponding source available with the release.** This local test package is not a completed public release.

## Run on Windows

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
.\.venv\Scripts\python.exe -m uvicorn app.main:app --host 127.0.0.1 --port 8765
```

Open http://127.0.0.1:8765. Stop the server with Ctrl+C. If your Python installation cannot bootstrap pip in the virtual environment, install with `python -m pip --python .venv\Scripts\python.exe install -r requirements.txt`.

## Available features

- Upload multiple audio files or drag files into the workspace.
- Classify imports as general audio, CET-4, CET-6, Gaokao, assembled practice, or talks/TED; edit the type later and filter the library by type.
- List, search, select, rename, and delete AudioUnits.
- Play/pause, seek, independently customize backward/forward jumps (1-600 whole seconds, default 10, remembered in this browser), change speed, adjust volume, and mute.
- SQLite metadata and original files persist under `data/`.
- Audio responses support byte ranges for browser seeking.
- OpenAPI documentation is available at `/docs`.
- Create, edit and delete chronological segments, with optional multi-question ranges.
- Select a segment to play its interval and stop at the end; timeline markers and current-segment highlighting are available.
- Detect silence-based segment candidates, review before saving, and adjust boundaries manually.
- Import/export Helix segment JSON and download individual WAV clips.
- Run the original Muse CLI in the background, inspect missing questions, download question clips/reports, and apply markers and transcripts.
- Import original `slice_report.json` and `transcript_words.json` as a pair.
- Click transcript words to seek, and follow the highlighted word during playback. Existing Muse word timestamps are reused without another ASR run.
- Read transcripts in sentence-length lines with a narrower measure and English reading font; long pauses also create a new line without altering word timestamps.
- Transcribe audio with the optional faster-whisper provider when a material has no transcript. The default is cached tiny.en, automatic GPU/CPU selection and fast decoding; segments and question markers remain intact.
- Split CET-4 news/conversations/passages and CET-6 long conversations/passages/recordings into separate body, question-group prompt and individual question segments, with preview before replacing existing intervals. CET-6 numbered lecture/talk/speech/report headings are supported when their question prompts match.
- Open 音频编辑 to select Segments, drag or use arrow controls to reorder them, save the queue, and concatenate/export a WAV without changing original audio or question bindings.

Supported upload extensions: MP3, WAV, M4A, OGG, FLAC, AAC, WEBM, OPUS. Maximum size: 200 MiB per file. Browser codec support determines playback; uploading does not validate or convert the audio contents. MP3 and WAV are recommended for compatibility. Timeline ticks are a position guide, not an analyzed waveform.

FFmpeg and ffprobe must be on PATH for segment operations. Silence candidates use -35 dB / 1-second silence and a 5-second minimum piece; they are acoustic boundaries and do not identify CET listening materials or question numbers. Files with no suitable silence get one full-length candidate. NLP remains future work. No sample audio or generated transcript is included in the library.

Every material type uses the same player, word-level transcription, silence preview and manual Seg editor. Choosing a type never starts analysis automatically. Muse question detection remains optional and expects sequential spoken question numbers. **按题型细分** is available only when the material is marked CET-4 or CET-6 and has an applied transcript and question markers; it requires explicit numbered headings and matching question prompts. TED, Gaokao, practice and general materials keep the generic silence/manual workflow without guessed exam boundaries. Existing library records migrate as general audio without changing their files, Segments or transcripts; change their type to CET-4 or CET-6 if they really follow that format.

The edit queue is separate from chronological Segments: remove or add clips, reorder them, then save or use 拼接并导出 WAV (which saves first). The output includes each clip's configured lead-in; neighboring clips can therefore repeat a short interval. Exports are limited to 200 clips and one hour of audio. Replacing all Segments resets the queue; deleting one removes it from the saved queue. The original file and transcript are unchanged.

## Muse analysis

Install optional dependencies using Python 3.12:

```powershell
python -m pip --python .venv\Scripts\python.exe install -r requirements-muse.txt
```

Select audio and click **Muse 题号识别** when it contains sequential spoken question numbers. Defaults are tiny.en, automatic device selection and fast decoding (beam 1). Tiny/fast settings trade accuracy for speed; choose a larger model or fine decoding (beam 5) when needed. Auto uses CUDA/float16 when GPU runtime is available, otherwise CPU/int8. The first use of an uncached model downloads it; complete cached models load locally. The task display shows the actual stage, elapsed time and device, and survives refresh. Open a completed or partial result to review missing questions, download question WAVs/native reports, then apply markers and transcript. Failed tasks expose a diagnostic log. Only one task runs at a time; tasks time out after 60 minutes and interrupted jobs are marked failed on restart. Use one uvicorn worker.

For NVIDIA GPU inference on Windows, install project-local CUDA/cuDNN libraries with `python -m pip --python .venv\Scripts\python.exe install -r requirements-muse-gpu.txt`. The runner adds their DLL directories within its own process; system PATH is not modified. GPU hardware and a compatible NVIDIA driver are required. Explicit GPU mode fails with a diagnostic if the runtime is unavailable; Auto falls back to CPU when GPU/runtime detection fails. Cached-model loading and standard HTTP downloads are handled by a separate runner, leaving the Muse source unchanged.

Applying results preserves existing material Segments. Muse emits question introductions, not material start boundaries, so its question clips stay separate. Create material intervals in the editor and associate multi-question ranges; markers outside those intervals stay unassigned. The original source is preserved byte-for-byte at `app/cet_slicer.py`.

After applying Muse results, click **按题型细分** to match CET-4 news/conversation/passage or CET-6 conversation/passage/recording titles with their spoken question ranges. CET-6 also recognizes numbered lecture/talk/speech/report titles; their prompt may refer to a recording. Each material becomes a body segment (including its spoken title), a short question-group prompt segment, and one segment per question. Each question includes the answering pause until the next question or the next material/section boundary. Only question segments own question markers; bodies and prompts are named rather than shown as unassociated. Exam and section introductions remain separate. Review, then save to replace the existing intervals; cancel keeps them unchanged. Missing questions or ambiguous/conflicting evidence rejects the preview without guessing timestamps. No additional ASR run is needed.

Exam announcements and Section A/B/C directions now appear as separate, named segments alongside the learning materials. These introduction segments are intentionally not assigned question numbers. Each segment starts playback and export up to one second before its original boundary, clamped at the beginning of the audio. The editor's **前置（秒）** field can set this margin from 0 to 5 seconds. Original boundaries still govern question ownership, preventing the playback overlap from changing bindings. Names, types and lead-in settings persist and are included in segment JSON exports. Existing segment records are migrated automatically without shifting their original times.

The folder-import icon accepts native report/transcript pairs. Import validates timestamps and audio duration, replacing only markers and words atomically. Choose reports for the corresponding original audio. If detected markers conflict with existing segment question ranges, adjust those ranges before applying again.

Output is under `data/muse/{job_id}/`, models under `data/muse/models/`. Deleting a material removes its jobs and owned output while shared models remain cached. Processing materials cannot be deleted. The PyAV constraint in `requirements-muse.txt` preserves compatibility with the tested faster-whisper decoder.

## Segment JSON

The segment import button accepts the following Helix format; saving replaces segments and markers after a preview. Times are seconds in the original audio. Question fields must be provided together. Native Muse report import is a separate command.

```json
{
  "segments": [
    {"start_time": 0, "end_time": 30, "question_start": 1, "question_end": 3},
    {"start_time": 30, "end_time": 60, "question_start": 4, "question_end": 5}
  ],
  "question_markers": [
    {"question_number": 1, "time": 20},
    {"question_number": 4, "time": 40}
  ]
}
```

Segments must not overlap or extend beyond the audio. Marker numbers/times must increase. A marker in a segment must agree with that segment's annotated question range. Invalid imports do not change stored data. WAV clips are generated on demand; temporary clips are deleted after delivery. Imported data is not checked against audio content, so import reports only for the corresponding original audio.

## Data and API

Set `HELIX_DATA_DIR` to change the local data directory. Back up the entire directory while the server is stopped. Deleting a material removes its record and original audio file. Bind to loopback: this release is a single-user local application without authentication.

API prefix: `/api/audio-units`. `GET` lists units, `POST` uploads a multipart `file` with optional `material_type`. `GET /{id}` returns metadata and segment/marker/word lists, `PATCH /{id}` accepts `name` and/or `material_type`, `DELETE /{id}` removes a unit, and `GET /{id}/audio` streams its file.

## Verify

```powershell
.\.venv\Scripts\python.exe -m unittest discover -s tests -v
node --check static/app.js
```

Tests use temporary data directories and do not touch the local library.

An optional Playwright smoke test is available in `tests/browser.cjs`. With Playwright installed and the server running, run `node tests/browser.cjs`. It defaults to installed Microsoft Edge; set `HELIX_BROWSER_CHANNEL` to `chrome` for Chrome, and `HELIX_PLAYWRIGHT` to an absolute package path if Playwright is outside normal Node module resolution. The test imports a temporary silent WAV, exercises library actions, custom jumps, segment CRUD, bounded playback, JSON round-trip and silence preview, saves desktop/tablet/mobile screenshots under `test-results/`, and deletes its imported material. FFmpeg integration tests skip when FFmpeg/ffprobe are unavailable.

See [architecture](docs/architecture.md) for the data model and roadmap. Lucide icons are vendored for offline use under the ISC license; see [license](static/lucide.LICENSE).

For the optional real-ASR browser test, generate original speech with `powershell -NoProfile -File tests/make_speech_fixture.ps1`, install Muse dependencies and Playwright, start the server, then run `node tests/muse_browser.cjs`. It uses tiny.en, verifies question detection/clips and preservation of material grouping, and cleans its imported material afterward. The first run downloads tiny.en.

`node tests/materials_browser.cjs` verifies CET-4 fine-grained segmentation with a temporary audio/transcript fixture: native report import, preview/cancel safety, independent question ownership, pre-roll and bounded playback, part editing, JSON round-trip, transcript preservation, persistence and desktop/mobile layouts. `node tests/modes_browser.cjs` checks CET-6 grouping and TED's generic controls. They require the running server and Playwright, but no model inference.
