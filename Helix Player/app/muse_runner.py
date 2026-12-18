"""Runtime selection and progress reporting around the unchanged Muse CLI."""

import argparse
import ctypes
import json
import logging
import os
import site
import sys
import time
from pathlib import Path

from app import cet_slicer


def prepare_cuda_runtime():
    handles = []
    if os.name == "nt":
        directories = [directory for root in site.getsitepackages()
                       for directory in (Path(root) / "nvidia").glob("*/bin")]
        os.environ["PATH"] = os.pathsep.join([*(str(directory) for directory in directories), os.environ.get("PATH", "")])
        handles.extend(os.add_dll_directory(str(directory)) for directory in directories)
    return handles


def select_device(requested: str) -> str:
    if requested == "cpu":
        return "cpu"
    try:
        import ctranslate2
        if not ctranslate2.get_cuda_device_count():
            raise RuntimeError("No CUDA device available")
        if os.name == "nt":
            ctypes.WinDLL("cublas64_12.dll")
            ctypes.WinDLL("cudnn64_9.dll")
        return "cuda"
    except (ImportError, OSError, RuntimeError):
        if requested == "cuda":
            raise RuntimeError("CUDA runtime is unavailable; choose Auto or CPU") from None
        return "cpu"


class Progress:
    def __init__(self, path: Path):
        self.path = path
        self.started = time.monotonic()
        self.values = {}

    def update(self, **values):
        self.values.update(values)
        payload = self.values | {"elapsed_seconds": round(time.monotonic() - self.started, 1)}
        temporary = self.path.with_suffix(".tmp")
        try:
            temporary.write_text(json.dumps(payload), encoding="utf-8")
            temporary.replace(self.path)
        except OSError:
            # Telemetry must not interrupt inference if a reader holds the file.
            pass


class TranscriptionProgress(logging.Handler):
    def __init__(self, progress: Progress):
        super().__init__()
        self.progress = progress

    def emit(self, record):
        message = record.getMessage()
        if message.startswith("Processing audio with duration"):
            self.progress.update(stage="transcribing")


class OutputProgress:
    def __init__(self, stream, progress: Progress):
        self.stream = stream
        self.progress = progress

    def write(self, text):
        if text.startswith("[2/4]"):
            self.progress.update(stage="detecting")
        elif text.startswith("[3/4]"):
            self.progress.update(stage="exporting")
        return self.stream.write(text)

    def flush(self):
        self.stream.flush()


def main(argv=None):
    parser = argparse.ArgumentParser(allow_abbrev=False)
    parser.add_argument("--progress-file", required=True, type=Path)
    runtime, remaining = parser.parse_known_args(argv)
    args = cet_slicer.build_parser().parse_args(remaining)
    progress = Progress(runtime.progress_file)
    progress.update(stage="initializing")
    dll_handles = prepare_cuda_runtime()
    try:
        from faster_whisper.utils import download_model
        device = select_device(args.device)
        progress.update(device=device, model=args.model)
        cache = os.environ.get("HF_HUB_CACHE")
        model_path = os.environ.get("HELIX_SELECTED_MODEL_PATH")
        if model_path and not (Path(model_path) / "model.bin").is_file():
            raise FileNotFoundError("Imported model is missing model.bin")
        if not model_path:
            if os.environ.get("HELIX_MODEL_IMPORT_ONLY") == "1":
                raise FileNotFoundError(f"Please import the {args.model} model ZIP")
            try:
                model_path = download_model(args.model, cache_dir=cache, local_files_only=True)
                if not (Path(model_path) / "model.bin").is_file():
                    raise FileNotFoundError("Incomplete model cache")
            except Exception:
                progress.update(stage="downloading")
                model_path = download_model(args.model, cache_dir=cache)
        progress.update(stage="loading")
        print(f"Helix runtime: {device}, beam_size={args.beam_size}", flush=True)
        logger = logging.getLogger("faster_whisper")
        logger.setLevel(logging.INFO)
        handler = TranscriptionProgress(progress)
        logger.addHandler(handler)
        original_stdout = sys.stdout
        try:
            sys.stdout = OutputProgress(original_stdout, progress)
            result = cet_slicer.main([*remaining, "--model", str(model_path), "--device", device,
                                     "--compute-type", "float16" if device == "cuda" else "int8"])
            progress.update(stage="completed")
            return result
        finally:
            sys.stdout = original_stdout
            logger.removeHandler(handler)
    except BaseException:
        progress.update(stage="failed")
        raise
    finally:
        for handle in dll_handles:
            handle.close()


if __name__ == "__main__":
    raise SystemExit(main())
