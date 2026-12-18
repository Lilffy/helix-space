"""Export a cached faster-whisper model to a verifiable Helix model ZIP."""

import argparse
import hashlib
import json
import zipfile
from pathlib import Path

from faster_whisper.utils import download_model

from app.model_store import MODEL_FILES, SUPPORTED_MODELS


def export_model(model: str, cache: Path, output: Path):
    if model not in SUPPORTED_MODELS:
        raise ValueError("Unsupported model")
    source = Path(download_model(model, cache_dir=str(cache), local_files_only=True))
    if not all((source / name).is_file() for name in MODEL_FILES):
        raise FileNotFoundError("Cached model is incomplete")
    hashes = {}
    for name in MODEL_FILES:
        digest = hashlib.sha256()
        with (source / name).open("rb") as stream:
            while chunk := stream.read(1024 * 1024):
                digest.update(chunk)
        hashes[name] = digest.hexdigest()
    manifest = {"format": 1, "model": model, "source": f"Systran/faster-whisper-{model}",
                "sha256": hashes}
    output.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
        for name in MODEL_FILES:
            archive.write(source / name, name)
        archive.writestr("helix-model.json", json.dumps(manifest, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", default="tiny.en", choices=SUPPORTED_MODELS)
    parser.add_argument("--cache", type=Path, default=Path("data/muse/models"))
    parser.add_argument("--output", type=Path, default=Path("dist/Helix-model-tiny.en.zip"))
    args = parser.parse_args()
    export_model(args.model, args.cache, args.output)
    print(args.output.resolve())
