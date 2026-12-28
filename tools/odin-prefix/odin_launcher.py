#!/usr/bin/env python3
"""Launcher server Odin-prefix (Hermes self-contained di $PREFIX/lib/hermes-agent).

Dijalankan oleh Python prefix Odin. Pemanggil sudah menaruh
$PREFIX/lib/hermes-agent (dan app) beserta venv site-packages di PYTHONPATH,
termasuk paket ``ares_local_runtime``.

Kontrak:
  * Argumen: --home DIR --port N --token-file FILE [--tmp DIR]
  * Token dibaca dari file (tidak pernah dari argv/log).
  * Env Hermes diset SEBELUM import hermes_cli.
  * ``config.yaml`` dibuat minimal bila belum ada, tidak pernah ditimpa.
  * ``MobileHermesAsgiApp`` membungkus app Hermes (auth loopback ketat).
  * Mencetak tepat satu baris ``ODIN_PREFIX_READY port=<port>`` setelah socket
    benar-benar listening (bind sendiri, pola ``runtime_service.py``).
  * SIGTERM menghentikan server dengan bersih.
"""

from __future__ import annotations

import argparse
import asyncio
import os
import signal
import socket
import sys
import threading
from pathlib import Path

READY_PREFIX = "ODIN_PREFIX_READY"

# config minimal yang valid untuk Hermes (kunci root mengikuti DEFAULT_CONFIG;
# model default kosong, tanpa API key — kredensial tidak pernah dikarang).
MINIMAL_CONFIG = """\
# Dibuat otomatis oleh launcher Odin-prefix (tools/odin-prefix/odin_launcher.py).
# Profile nama dibuat kosong; timpa manual di dashboard/CLI.
model:
  default: ""
  provider: ""
providers: {}
cli:
  expose_on_path: false
dashboard:
  turn_isolation: false
local_runtime:
  enabled: false
"""


def _parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        prog="odin_launcher.py",
        description="Jalankan dashboard Hermes Odin-prefix di loopback dengan token session.",
    )
    parser.add_argument("--home", required=True, help="Direktori HERMES_HOME.")
    parser.add_argument("--port", required=True, type=int, help="Port loopback 127.0.0.1.")
    parser.add_argument("--token-file", required=True, help="File berisi session token (rahasia).")
    parser.add_argument("--tmp", default="", help="TMPDIR opsional untuk proses ini.")
    return parser.parse_args(argv)


def _read_token(path: Path) -> str:
    try:
        token = path.read_text(encoding="utf-8").strip()
    except OSError as exc:
        raise SystemExit(f"gagal membaca token file: {exc}") from exc
    if not token:
        raise SystemExit("token file kosong")
    return token


def _write_minimal_config(home: Path) -> None:
    cfg = home / "config.yaml"
    if cfg.exists():
        return
    home.mkdir(parents=True, exist_ok=True)
    tmp = cfg.with_name(f".config.yaml.tmp-{os.getpid()}")
    fd = os.open(str(tmp), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(MINIMAL_CONFIG)
            fh.flush()
            os.fsync(fh.fileno())
        os.chmod(str(tmp), 0o600)
        os.replace(str(tmp), str(cfg))
    except BaseException:
        try:
            os.unlink(str(tmp))
        except OSError:
            pass
        raise


def main(argv: list[str] | None = None) -> int:
    args = _parse_args(argv)
    home = Path(args.home).expanduser().resolve()
    token = _read_token(Path(args.token_file).expanduser())

    home.mkdir(parents=True, exist_ok=True)
    (home / "workspace").mkdir(parents=True, exist_ok=True)
    _write_minimal_config(home)

    # Env Hermes SEBELUM import hermes_cli (dibaca saat import).
    os.environ["HERMES_HOME"] = str(home)
    os.environ["HOME"] = str(home)
    os.environ["HERMES_DASHBOARD_SESSION_TOKEN"] = token
    if args.tmp:
        tmp_dir = Path(args.tmp).expanduser()
        tmp_dir.mkdir(parents=True, exist_ok=True)
        os.environ["TMPDIR"] = str(tmp_dir)
        os.environ["TEMP"] = str(tmp_dir)
        os.environ["TMP"] = str(tmp_dir)

    from ares_local_runtime.mobile_asgi import MobileHermesAsgiApp
    import hermes_cli.web_server as web_server
    import uvicorn

    web_server._SESSION_TOKEN = token
    web_server.app.state.bound_host = "127.0.0.1"
    web_server.app.state.auth_required = False
    web_server.app.state.initial_profile = ""

    guarded_app = MobileHermesAsgiApp(
        web_server.app,
        session_token=token,
        runtime_ready_fn=lambda: True,
        model_ready_fn=lambda: True,
    )

    # Bind sendiri (pola runtime_service.py) supaya READY hanya dicetak
    # setelah socket benar-benar mendengarkan.
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind(("127.0.0.1", int(args.port)))
        sock.listen(32)
    except OSError as exc:
        sock.close()
        raise SystemExit(f"gagal bind 127.0.0.1:{args.port}: {exc}") from exc
    bound_port = int(sock.getsockname()[1])

    config = uvicorn.Config(
        guarded_app,
        host="127.0.0.1",
        port=bound_port,
        lifespan="on",
        ws="websockets",
        http="h11",
        log_level="warning",
        log_config=None,
        access_log=False,
    )
    server = uvicorn.Server(config)

    started_evt = threading.Event()
    err_box: list[str] = []
    ready_printed = threading.Event()

    async def _serve() -> None:
        orig_startup = server.startup

        async def _wrapped_startup(sockets=None):
            await orig_startup(sockets=sockets)
            started_evt.set()

        server.startup = _wrapped_startup  # type: ignore[method-assign]
        await server.serve(sockets=[sock])

    def _runner() -> None:
        try:
            asyncio.run(_serve())
        except BaseException as exc:  # noqa: BLE001 - dilaporkan, bukan ditelan
            err_box.append(f"{type(exc).__name__}: {exc}")
            started_evt.set()
        finally:
            try:
                sock.close()
            except OSError:
                pass

    def _request_stop(_signum, _frame) -> None:
        server.should_exit = True

    signal.signal(signal.SIGTERM, _request_stop)
    signal.signal(signal.SIGINT, _request_stop)

    thread = threading.Thread(target=_runner, name="odin-prefix-uvicorn", daemon=True)
    thread.start()

    if not started_evt.wait(timeout=45.0):
        server.should_exit = True
        try:
            sock.close()
        except OSError:
            pass
        sys.stderr.write("ODIN_PREFIX_ERROR startup timeout\n")
        sys.stderr.flush()
        return 1
    if err_box:
        sys.stderr.write(f"ODIN_PREFIX_ERROR {err_box[0]}\n")
        sys.stderr.flush()
        return 1

    print(f"{READY_PREFIX} port={bound_port}", flush=True)
    ready_printed.set()

    # Tunggu sampai uvicorn selesai (SIGTERM men-set should_exit).
    try:
        while thread.is_alive():
            thread.join(timeout=1.0)
    except KeyboardInterrupt:
        server.should_exit = True
        thread.join(timeout=10.0)
    return 0 if not err_box else 1


if __name__ == "__main__":
    raise SystemExit(main())
