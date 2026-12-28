# Odin prefix — Hermes asli di dalam APK

Keputusan Amaan 29 Des 2026: built-in Odin memakai prefix kita
(Termux-style, pola Yhoanes), bukan arsip local-runtime Ares/Chaquopy
yang tidak ada di repo.

## Cara kerja

- Build dengan `ODIN_PREFIX=true` (environment + `--dart-define=ODIN_PREFIX=true`).
- applicationId menjadi `odin.agent` (10 byte, sama panjang dengan
  `com.termux`) dan targetSdk 28, supaya path prefix hasil patch byte
  `com.termux -> odin.agent` valid dan Android mengizinkan exec dari
  `files/usr`. Konsekuensi: distribusi APK langsung/GitHub/F-Droid,
  bukan Play Store.
- Aset tertanam di `android/app/src/main/assets/odin-prefix/`:
  `odin-bootstrap.zip` (bash/coreutils), `odin-hermes.zip`
  (Hermes Agent self-contained: app, venv, Python/Node/ffmpeg/uv,
  runtime-libs), `odin_launcher.py`, `ares_local_runtime/mobile_asgi.py`.
  Zip dibuat `build_prefix_assets.py` dan tidak di-commit (besar).
- `PrefixRuntimeBridge` mengekstrak aset ke `files/usr` sekali, lalu
  menjalankan launcher dengan Python prefix. Launcher menyalakan
  `hermes_cli.web_server` di 127.0.0.1 dengan token sesi, dibungkus
  `MobileHermesAsgiApp` yang sama seperti local-runtime Ares, jadi UI
  Odin (Ngobrol/Tugas/Jadwal/Kemampuan/Atur) tersambung seperti biasa.
- Model/provider: login Nous atau endpoint sendiri lewat onboarding
  sesudah masuk. Tidak ada unduhan model lokal.

## Build

```sh
python3 tools/odin-prefix/build_prefix_assets.py \
  --bootstrap path/ke/bootstrap.zip \
  --hermes-deb path/ke/hermes-agent_1.1.1-1_aarch64.deb
ODIN_PREFIX=true flutter build apk --debug \
  --target-platform android-arm64 --dart-define=ODIN_PREFIX=true
```

Bootstrap adalah bootstrap Termux aarch64 yang sudah terpatch
`com.ha.ide`; skrip mempatch ulang ke `odin.agent`. Paket Hermes dari
APT Amaan31 (hermesagent-android), self-contained.
