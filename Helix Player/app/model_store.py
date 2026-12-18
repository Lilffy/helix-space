"""Validated, user-installed faster-whisper model archives."""

import hashlib
import json
import shutil
import tempfile
import zipfile
from pathlib import Path


MODEL_FILES = ("config.json", "model.bin", "tokenizer.json", "vocabulary.txt")
SUPPORTED_MODELS = ("tiny.en", "base.en", "small.en", "medium.en")
MAX_ARCHIVE_BYTES = 1024 * 1024 * 1024
MAX_UNPACKED_BYTES = 1536 * 1024 * 1024


class ModelArchiveError(ValueError):
    pass


class ModelStore:
    def __init__(self, cache_dir: Path):
        self.cache_dir = cache_dir
        self.imported = cache_dir / "imported"

    def installed_path(self, model: str) -> Path | None:
        if model not in SUPPORTED_MODELS:
            return None
        path = self.imported / model
        return path if all((path / filename).is_file() for filename in MODEL_FILES) else None

    def list_models(self) -> list[dict]:
        return [{"id": name, "installed": self.installed_path(name) is not None}
                for name in SUPPORTED_MODELS]

    def install_zip(self, archive: Path) -> str:
        if archive.stat().st_size > MAX_ARCHIVE_BYTES:
            raise ModelArchiveError("模型 ZIP 超过 1 GB")
        self.imported.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(archive) as source:
            entries = source.infolist()
            expected = set(MODEL_FILES) | {"helix-model.json"}
            if len(entries) != len(expected) or {entry.filename for entry in entries} != expected:
                raise ModelArchiveError("模型 ZIP 必须包含指定的四个模型文件和 helix-model.json")
            if any(entry.is_dir() or entry.file_size > MAX_UNPACKED_BYTES
                   or ((entry.external_attr >> 16) & 0o170000) == 0o120000 for entry in entries):
                raise ModelArchiveError("模型 ZIP 含无效文件")
            if sum(entry.file_size for entry in entries) > MAX_UNPACKED_BYTES:
                raise ModelArchiveError("模型 ZIP 解压后过大")
            manifest_info = source.getinfo("helix-model.json")
            if manifest_info.file_size > 4096:
                raise ModelArchiveError("模型清单过大")
            try:
                manifest = json.loads(source.read(manifest_info))
            except (ValueError, UnicodeDecodeError) as error:
                raise ModelArchiveError("模型清单格式错误") from error
            model = manifest.get("model") if isinstance(manifest, dict) else None
            hashes = manifest.get("sha256") if isinstance(manifest, dict) else None
            if model not in SUPPORTED_MODELS or not isinstance(hashes, dict) or set(hashes) != set(MODEL_FILES):
                raise ModelArchiveError("模型名称或校验清单无效")
            if self.installed_path(model):
                raise ModelArchiveError(f"{model} 已导入")
            staging = Path(tempfile.mkdtemp(prefix=".model-", dir=self.imported))
            try:
                for filename in MODEL_FILES:
                    digest = hashlib.sha256()
                    with source.open(filename) as reader, (staging / filename).open("xb") as output:
                        while chunk := reader.read(1024 * 1024):
                            digest.update(chunk)
                            output.write(chunk)
                    if digest.hexdigest() != hashes[filename]:
                        raise ModelArchiveError(f"{filename} 校验失败，ZIP 可能已损坏")
                destination = self.imported / model
                if destination.exists():
                    raise ModelArchiveError(f"{model} 已存在，请先检查资料目录")
                staging.rename(destination)
            finally:
                if staging.exists():
                    shutil.rmtree(staging)
            return model
