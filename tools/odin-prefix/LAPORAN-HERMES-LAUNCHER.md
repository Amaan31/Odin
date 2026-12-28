# Laporan Launcher Odin-Prefix

Tanggal: 2026-12-28
File: `tools/odin-prefix/odin_launcher.py`

## Ringkasan isi launcher

- CLI: `--home DIR --port N --token-file FILE [--tmp DIR]`.
- Token dibaca dari `--token-file` (ditolak bila kosong atau tidak terbaca), tidak pernah diambil dari argv dan tidak pernah dicetak ke stdout/stderr.
- Membuat `HERMES_HOME`, `HERMES_HOME/workspace`, serta `TMPDIR` (bila `--tmp` diberikan).
- Menulis `config.yaml` minimal (mode `0600`, atomik via file temp + `os.replace`) hanya jika belum ada; file yang sudah ada tidak ditimpa. Model default dibiarkan kosong tanpa API key/kredensial.
- Menyetel `HERMES_HOME`, `HOME`, `HERMES_DASHBOARD_SESSION_TOKEN`, dan `TMPDIR`/`TEMP`/`TMP` (bila `--tmp`) **sebelum** mengimpor `hermes_cli.web_server`.
- Menyetel `web_server._SESSION_TOKEN`, `app.state.bound_host = "127.0.0.1"`, `app.state.auth_required = False`, `app.state.initial_profile = ""`.
- Membungkus `web_server.app` dengan `MobileHermesAsgiApp` dari `ares_local_runtime.mobile_asgi` (`session_token`, `runtime_ready_fn=lambda: True`, `model_ready_fn=lambda: True`).
- Bind socket loopback `127.0.0.1:<port>` sendiri (mengikuti pola `runtime_service.py` — `SO_REUSEADDR`, `listen(32)`, lalu `uvicorn.Server.serve(sockets=[sock])` dengan `ws="websockets"`, `http="h11"`, `log_level="warning"`).
- Mencetak tepat satu baris `ODIN_PREFIX_READY port=<port>` dengan `flush=True` setelah `server.startup` selesai (socket benar-benar listening).
- Menangani `SIGTERM` dan `SIGINT` dengan menyetel `server.should_exit = True` lalu menunggu thread uvicorn selesai secara bersih (exit code `0`).

## Hasil tes persis

1. Syntax compile:
   - Command: `python3 -m py_compile tools/odin-prefix/odin_launcher.py`
   - Output: `COMPILE_OK` (exit `0`).
2. Verifikasi signature `MobileHermesAsgiApp` dari repo:
   - Command: `PYTHONPATH=android/local-runtime-android/src/main/python python3 -c "..."`
   - Output: `MOBILE_ASGI_SIGNATURE_OK ['inner', 'session_token', 'model_ready_fn', 'runtime_ready_fn', 'active_work_fn', 'ticket_ttl_seconds']` (exit `0`).
3. Unit check helper (`_read_token`, `_write_minimal_config` mode `0600`, tidak menimpa file yang sudah ada):
   - Output: `HELPER_OK 600` (exit `0`).
4. Smoke test end-to-end dengan stub `uvicorn` + `hermes_cli.web_server` dan `MobileHermesAsgiApp` asli dari repo (`--port 0`, `--tmp`, `SIGTERM`):
   - Output: `STDOUT: 'ODIN_PREFIX_READY port=45455'`, `RC: 0 STDERR: ''`, `SMOKE_PASS` (exit `0`), token tidak muncul di stdout/stderr.
   - Verifikasi direktori: `workspace/`, `config.yaml`, dan direktori `--tmp` terbuat.

## Hambatan / catatan lingkungan

- Di lingkungan build ini tidak ada `fastapi`, `uvicorn`, `starlette`, atau `pyyaml` terpasang (`ModuleNotFoundError`), termasuk di Python Hermes maupun `wheel-builder-venv`, sehingga pengujian runtime penuh dengan `hermes_cli.web_server` dan `uvicorn` asli belum dijalankan di host ini. Validasi dilakukan dengan `py_compile`, import `MobileHermesAsgiApp` asli, dan smoke test dengan stub `uvicorn`/`web_server`.
- Tidak ada APK yang dibuild, tidak ada commit/push/publish/login, dan tidak ada kredensial yang dimasukkan.
