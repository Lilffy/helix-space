from dataclasses import dataclass
from pathlib import Path
from typing import Protocol

from app.model_store import ModelStore


@dataclass(frozen=True)
class WordTimestamp:
    word: str
    start: float
    end: float


class ASRProvider(Protocol):
    def transcribe(self, audio_path: Path) -> list[WordTimestamp]: ...


class FasterWhisperProvider:
    def __init__(self, cache_dir: Path, model: str = "tiny.en", device: str = "auto", beam_size: int = 1,
                 import_only: bool = False):
        self.cache_dir = cache_dir
        self.model = model
        self.device = device
        self.beam_size = beam_size
        self.import_only = import_only

    def transcribe(self, audio_path: Path) -> list[WordTimestamp]:
        from faster_whisper import WhisperModel
        from faster_whisper.utils import download_model

        from app.muse_runner import prepare_cuda_runtime, select_device

        self.cache_dir.mkdir(parents=True, exist_ok=True)
        runtime = prepare_cuda_runtime()
        try:
            device = select_device(self.device)
            model_path = ModelStore(self.cache_dir).installed_path(self.model)
            if model_path is None:
                if self.import_only:
                    raise FileNotFoundError(f"请先导入 {self.model} 模型 ZIP")
                try:
                    model_path = download_model(self.model, cache_dir=str(self.cache_dir), local_files_only=True)
                    if not (Path(model_path) / "model.bin").is_file():
                        raise FileNotFoundError("Incomplete model cache")
                except Exception:
                    model_path = download_model(self.model, cache_dir=str(self.cache_dir))
            model = WhisperModel(str(model_path), device=device, compute_type="float16" if device == "cuda" else "int8")
            segments, _ = model.transcribe(str(audio_path), language="en", beam_size=self.beam_size,
                                            word_timestamps=True)
            return [WordTimestamp(word.word, word.start, word.end)
                    for segment in segments for word in (segment.words or ())]
        finally:
            for handle in runtime:
                handle.close()
