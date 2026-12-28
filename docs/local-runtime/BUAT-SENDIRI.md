# Runtime lokal Odin — buat sendiri dari Hermes kita

Arsip runtime Odin dibuat sendiri dari Hermes kita (commit
`4f19896848cf7d09d934ec99c12f1c2e6c7de6ec`, label cabang
`odin-hermes-kita`), bukan dari arsip fork yang belum diterbitkan.
Biner hasil build (arsip `.tgz`, wheel native, `libares_llama.so`, APK)
tidak masuk repo; yang masuk repo hanya pin SHA-256/ukuran di
`android/local-runtime/runtime-artifacts.lock.json` dan
`android/local-runtime/requirements-hermes-mobile-android-314.lock`.

## Bahan

- Checkout Hermes kita pada commit di atas.
- Python 3.14 di mesin build, Rust + target `aarch64-linux-android`,
  Android SDK/NDK, Flutter.
- Cache runtime, misalnya `/data/home/odin-runtime-build/cache/`:
  `wheels/*.whl`, `llama-jni/arm64-v8a/libares_llama.so`,
  `assets/local-runtime/hermes-mobile-runtime.tgz`.

## Langkah

1. Arsip Hermes:
   `python3.14 -m tools.local_runtime.runtime_archive --fork-repo <hermes> --commit 4f19896848cf7d09d934ec99c12f1c2e6c7de6ec --branch odin-hermes-kita --output-dir <out>/archive --update-pins`
   Filter bundle harus memuat paket Hermes baru `hermes_sdk` dan
   `hermes_secret_port` (sudah ditambah di `tools/local_runtime/probe_lock.py`).
2. Wheel native Android cp314 arm64 (psutil, jiter, pydantic-core, cffi,
   cryptography, rpds-py) dengan `tools.local_runtime.android_wheels`.
   cryptography butuh `cffi` host di venv builder.
3. `libares_llama.so` dari llama.cpp commit yang dipin di lock.
4. Salin hasil ke cache, perbarui pin bytes/SHA-256 wheel + llama di lock
   dan hash wheel di requirements lock.
5. Build APK built-in:
   `ARES_LOCAL_RUNTIME=true ARES_LOCAL_RUNTIME_CACHE=<cache> ARES_LOCAL_RUNTIME_PYTHON=<python3.14> flutter build apk --debug --target-platform android-arm64 --dart-define=ARES_LOCAL_RUNTIME=true`

## Penyesuaian harness untuk Hermes stok

Hermes stok tidak punya seam mobile fork lama. Tiga penyesuaian di harness
Odin, tanpa patch Hermes:

- `dashboard.sessions: legacy` di config terkelola, supaya chat jalan
  in-process tanpa daemon gateway terpisah.
- `SHELL=/system/bin/sh` di environment (sudah ada).
- Inisialisasi `state.db` profil baru di `runtime_service.py` lewat
  `open_persistence(profile_scope(home=home), eager=True)` sebelum serve,
  karena Hermes stok mengandalkan daemon gateway untuk membuatnya.

## Bukti uji Mi 9 SE (29 Des 2026)

APK debug built-in terpasang dan runtime Hermes tertanam jalan: layar
Local Hermes menampilkan provenance `4f198968 (odin-hermes-kita)`,
`state.db` profil baru terinisialisasi, daftar cloud provider termuat dari
Hermes tertanam, dan giliran chat mulai (environment provider termuat).
Balasan chat penuh belum terbukti di Mi 9 SE: proses worker/app berulang
dibunuh low-memory killer (RAM tersedia hanya ~170–520 MB saat uji, ada
aplikasi Odin prefix paralel yang ikut jalan). Model lokal GGUF belum
diunduh/diuji; terminal toybox, gateway latar, dan MCP belum terbukti.
