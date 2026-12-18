import contextlib
import io
import importlib.util
import json
import subprocess
import unittest
from pathlib import Path
from unittest.mock import patch

from fastapi import HTTPException

from app import cet_slicer
from app.database import Database
from app.muse import MuseOptions, MuseService, parse_outputs
from app.muse_runner import Progress, select_device
import test_segments


def output_fixture():
    words = [
        {"word": "Question", "start": 5, "end": 5.5, "probability": 0.95},
        {"word": "one.", "start": 5.5, "end": 6, "probability": 0.95},
        {"word": "Question", "start": 12, "end": 12.5, "probability": 0.95},
        {"word": "two.", "start": 12.5, "end": 13, "probability": 0.95},
    ]
    report = {"duration_seconds": 30, "expected_questions": 3, "located_questions": 2, "missing_questions": [3],
              "cuts": [{"number": 1, "marker_time": 5, "cut_time": 4.8}, {"number": 2, "marker_time": 12, "cut_time": 11.8}], "slices": []}
    return report, {"words": words}


@unittest.skipUnless(importlib.util.find_spec('faster_whisper') and importlib.util.find_spec('pydub'), 'Muse optional dependencies required')
class MuseTests(unittest.TestCase):
    setUp = test_segments.SegmentTests.setUp
    tearDown = test_segments.SegmentTests.tearDown
    add = test_segments.SegmentTests.add

    def test_import_preserves_material_segment_and_uses_marker_not_cut_time(self):
        segment_id = self.add(0, 30, question_start=1, question_end=2).json()["segments"][0]["id"]
        report, transcript = output_fixture()
        response = self.client.post(f"{self.route}/muse/import", json={"report": report, "transcript": transcript})
        self.assertEqual(response.status_code, 200)
        unit = response.json()
        self.assertEqual(len(unit["segments"]), 1)
        self.assertEqual(unit["segments"][0]["id"], segment_id)
        self.assertEqual([marker["time"] for marker in unit["question_markers"]], [5, 12])
        self.assertTrue(all(marker["segment_id"] == segment_id for marker in unit["question_markers"]))
        self.assertEqual(len(unit["words"]), 4)
        self.assertEqual(self.client.get(self.route).json()["words"], unit["words"])

    def test_invalid_report_and_conflicting_groups_roll_back(self):
        report, transcript = output_fixture()
        original = self.client.post(f"{self.route}/muse/import", json={"report": report, "transcript": transcript}).json()
        transcript["words"][1]["end"] = 99
        self.assertEqual(self.client.post(f"{self.route}/muse/import", json={"report": report, "transcript": transcript}).status_code, 422)
        self.assertEqual(self.client.get(self.route).json(), original)
        report, transcript = output_fixture()
        report["duration_seconds"] = 100
        self.assertEqual(self.client.post(f"{self.route}/muse/import", json={"report": report, "transcript": transcript}).status_code, 422)
        self.assertEqual(self.client.get(self.route).json(), original)
        self.add(0, 30, question_start=1, question_end=2)
        report, transcript = output_fixture()
        report["cuts"][1]["number"] = 3
        before = self.client.get(self.route).json()
        self.assertEqual(self.client.post(f"{self.route}/muse/import", json={"report": report, "transcript": transcript}).status_code, 422)
        self.assertEqual(self.client.get(self.route).json(), before)

    def test_nonfinite_and_nonmonotonic_markers_rejected(self):
        for value in [float("nan"), float("inf"), -1]:
            report, transcript = output_fixture()
            report["cuts"][0]["marker_time"] = value
            with self.assertRaises(HTTPException):
                parse_outputs(report, transcript, 30)
        report, transcript = output_fixture()
        report["cuts"][1]["number"] = 1
        with self.assertRaises(HTTPException):
            parse_outputs(report, transcript, 30)

    def test_start_status_busy_delete_and_ownership(self):
        with patch("app.muse.MuseService.dependencies", return_value={"ready": False}):
            self.assertEqual(self.client.post(f"{self.route}/muse/jobs", json={}).status_code, 503)
        with patch("app.muse.MuseService.dependencies", return_value={"ready": True}), patch("app.muse.ThreadPoolExecutor.submit"):
            response = self.client.post(f"{self.route}/muse/jobs", json={"model": "tiny.en", "expected": 2})
            self.assertEqual(response.status_code, 202)
            job = response.json()
            self.assertEqual(job["status"], "queued")
            self.assertEqual(self.client.get(f"{self.route}/muse/jobs/{job['id']}").status_code, 200)
            self.assertEqual(self.client.post(f"{self.route}/muse/jobs", json={}).status_code, 409)
            self.assertEqual(self.client.delete(self.route).status_code, 409)
            self.assertEqual(self.client.post(f"{self.route}/muse/jobs/{job['id']}/apply").status_code, 409)
            self.assertEqual(self.client.get(f"{self.route}/muse/jobs/missing").status_code, 404)
        self.assertEqual(self.client.post(f"{self.route}/muse/jobs", json={"model": "../../bad"}).status_code, 422)

    def test_worker_partial_timeout_and_startup_recovery(self):
        database = Database(self.directory / "helix.sqlite3")
        service = MuseService(database, self.directory)
        options = MuseOptions(model="tiny.en", expected=3)
        with patch.object(service, "dependencies", return_value={"ready": True}), patch.object(service.pool, "submit"):
            job = service.start(self.unit["id"], Path("input.wav"), options)
        report, transcript = output_fixture()
        with patch("app.muse.subprocess.run", return_value=subprocess.CompletedProcess([], 1)), patch.object(service, "outputs", return_value=(report, transcript)):
            service.run(self.unit["id"], job["id"], Path("input.wav"), options)
        self.assertEqual(service.get(self.unit["id"], job["id"])["status"], "partial")
        service.update(job["id"], "running")
        with patch("app.muse.subprocess.run", side_effect=subprocess.TimeoutExpired("muse", 3600)):
            service.run(self.unit["id"], job["id"], Path("input.wav"), options)
        self.assertEqual(service.get(self.unit["id"], job["id"])["status"], "failed")
        service.update(job["id"], "running")
        recovered = MuseService(database, self.directory)
        self.assertEqual(recovered.get(self.unit["id"], job["id"])["status"], "failed")
        service.pool.shutdown(); recovered.pool.shutdown()

    def test_original_muse_cli_exports_real_report_and_wav(self):
        source = next((self.directory / "uploads").iterdir())
        output = self.directory / "original-cli"
        _, transcript = output_fixture()
        with patch.object(cet_slicer, "transcribe_audio", return_value=(transcript["words"], {"language": "en"})), contextlib.redirect_stdout(io.StringIO()):
            code = cet_slicer.main([str(source), "--out", str(output), "--expected", "3", "--format", "wav"])
        self.assertEqual(code, 1)
        report = json.loads((output / "slice_report.json").read_text(encoding="utf-8"))
        self.assertEqual(report["missing_questions"], [3])
        self.assertEqual(len(report["slices"]), 2)
        self.assertTrue((output / "question_01.wav").is_file())
        imported = self.client.post(f"{self.route}/muse/import", json={"report": report, "transcript": json.loads((output / "transcript_words.json").read_text(encoding="utf-8"))})
        self.assertEqual(imported.status_code, 200)
        self.assertEqual(imported.json()["segments"], [])
        self.assertEqual(len(imported.json()["question_markers"]), 2)

    def test_original_number_normalization_and_range_headers(self):
        for text, number in [("one", 1), ("2", 2), ("twenty-one", 21)]:
            tokens = cet_slicer.flatten_words([{"word": text, "start": 1, "end": 2}])
            self.assertEqual(cet_slicer.parse_number(tokens, 0)[0], number)
        tokens = cet_slicer.flatten_words([{"word": word, "start": index, "end": index + 0.5} for index, word in enumerate("Questions one to three are based on Question one Question two".split())])
        candidates = cet_slicer.discover_candidates(tokens, 3)
        chosen, _ = cet_slicer.choose_ordered_candidates(candidates, 3, 1)
        self.assertEqual(chosen[1].time, 7)
        self.assertEqual(chosen[2].time, 9)

    def test_runtime_options_and_auto_cpu_fallback(self):
        defaults = MuseOptions()
        self.assertEqual((defaults.model, defaults.device, defaults.beam_size), ('tiny.en', 'auto', 1))
        with patch('ctranslate2.get_cuda_device_count', return_value=0):
            self.assertEqual(select_device('auto'), 'cpu')
            with self.assertRaises(RuntimeError):
                select_device('cuda')
        self.assertEqual(select_device('cpu'), 'cpu')
        for invalid in [{'device': 'invalid'}, {'beam_size': 2}]:
            self.assertEqual(self.client.post(f'{self.route}/muse/jobs', json=invalid).status_code, 422)

    def test_worker_passes_runtime_options_and_progress(self):
        service = MuseService(Database(self.directory / 'helix.sqlite3'), self.directory)
        options = MuseOptions(model='tiny.en', expected=3, device='cuda', beam_size=1)
        with patch.object(service, 'dependencies', return_value={'ready': True}), patch.object(service.pool, 'submit'):
            job = service.start(self.unit['id'], Path('input.wav'), options)
        report, transcript = output_fixture()
        with patch('app.muse.subprocess.run', return_value=subprocess.CompletedProcess([], 1)) as run, patch.object(service, 'outputs', return_value=(report, transcript)):
            service.run(self.unit['id'], job['id'], Path('input.wav'), options)
        arguments = run.call_args.args[0]
        self.assertIn('app.muse_runner', arguments)
        self.assertEqual(arguments[arguments.index('--device') + 1], 'cuda')
        self.assertEqual(arguments[arguments.index('--beam-size') + 1], '1')
        self.assertEqual(run.call_args.kwargs['env']['HF_HUB_DISABLE_XET'], '1')
        progress_file = service.root / job['id'] / 'progress.json'
        progress_file.write_text(json.dumps({'stage': 'transcribing', 'device': 'cuda'}), encoding='utf-8')
        service.update(job['id'], 'running')
        progress = service.progress(service.get(self.unit['id'], job['id']))
        self.assertEqual(progress['stage'], 'transcribing')
        self.assertEqual(progress['device'], 'cuda')
        self.assertGreaterEqual(progress['elapsed_seconds'], 0)
        service.pool.shutdown()

    def test_progress_file_error_does_not_stop_inference(self):
        progress = Progress(self.directory / 'progress.json')
        with patch.object(Path, 'write_text', side_effect=PermissionError('File is busy')):
            progress.update(stage='transcribing')
