"""Windows desktop entry point; the frozen executable also runs Muse workers."""

import multiprocessing
import os
import socket
import sys
import tempfile
import threading
import time
from pathlib import Path


def configure_runtime():
    root = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))
    tools = root / "ffmpeg"
    if tools.is_dir():
        os.environ["PATH"] = str(tools) + os.pathsep + os.environ.get("PATH", "")
    if getattr(sys, "frozen", False):
        base = Path(os.environ.get("LOCALAPPDATA", Path.home() / "AppData" / "Local"))
        os.environ.setdefault("HELIX_DATA_DIR", str(base / "HelixPlayer"))
        os.environ["HELIX_MODEL_IMPORT_ONLY"] = "1"


def free_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def self_test() -> int:
    import shutil
    from app.main import create_app
    from app.model_store import ModelStore

    with tempfile.TemporaryDirectory() as temporary:
        application = create_app(Path(temporary))
        routes = {route.path for route in application.routes}
        assert "/api/models/import" in routes
        assert not ModelStore(Path(temporary) / "muse" / "models").installed_path("tiny.en")
        assert shutil.which("ffmpeg") and shutil.which("ffprobe")
    print("Helix desktop self-test OK", flush=True)
    return 0


def main() -> int:
    multiprocessing.freeze_support()
    configure_runtime()
    if len(sys.argv) > 1 and sys.argv[1] == "--muse-runner":
        from app.muse_runner import main as muse_main
        return muse_main(sys.argv[2:])
    if len(sys.argv) > 1 and sys.argv[1] == "--self-test":
        return self_test()

    import uvicorn
    import webview
    from app.main import create_app

    port = free_port()
    server = uvicorn.Server(uvicorn.Config(create_app(), host="127.0.0.1", port=port, log_level="warning"))
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    for _ in range(100):
        if server.started:
            break
        if not thread.is_alive():
            raise RuntimeError("Local server could not start")
        time.sleep(0.1)
    else:
        raise RuntimeError("Local server startup timed out")
    try:
        webview.create_window("Helix Player", f"http://127.0.0.1:{port}/", width=1300, height=850,
                              min_size=(850, 650))
        webview.start(gui="edgechromium")
    finally:
        server.should_exit = True
        thread.join(timeout=10)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
