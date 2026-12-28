#!/usr/bin/env python3
"""Kemas aset prefix + Hermes untuk APK Odin (applicationId odin.agent).

Input:
  --bootstrap  bootstrap-aarch64.zip resmi Termux (com.termux) atau yang
               sudah terpatch com.ha.ide; keduanya dipatch ke odin.agent
               (semua 10 byte, patch byte-per-byte tanpa relink).
  --hermes-deb hermes-agent_*_aarch64.deb dari APT hermesagent-android
               (self-contained: app, venv, Python/Node/ffmpeg/uv,
               runtime-libs). Diekstrak dengan dpkg-deb bila ada, kalau
               tidak dengan parser ar+tar bawaan.
  --out        direktori aset, biasanya
               android/app/src/main/assets/odin-prefix

Output di --out:
  odin-bootstrap.zip, odin-hermes.zip, manifest.json
  odin_launcher.py + ares_local_runtime/{__init__,mobile_asgi}.py disalin
  dari repo (tools/odin-prefix/odin_launcher.py dan
  android/local-runtime-android/src/main/python/ares_local_runtime/).

Symlink dicatat di SYMLINKS.txt format bootstrap Termux
"target←./path" dan tidak disimpan sebagai file biasa.
Tidak publish apa pun.
"""
import argparse
import hashlib
import io
import json
import os
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import zipfile
from pathlib import Path

NEW = b"odin.agent"
OLDS = (b"com.termux", b"com.ha.ide")
ARROW = "←"
USR_PREFIX = "lib/hermes-agent"
REPO = Path(__file__).resolve().parents[2]


def patch(data: bytes) -> tuple[bytes, int]:
    n = 0
    for old in OLDS:
        assert len(old) == len(NEW) == 10
        n += data.count(old)
        data = data.replace(old, NEW)
    return data, n


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def build_bootstrap(src: Path, dst: Path) -> dict:
    patches = files = patched_files = 0
    with zipfile.ZipFile(src) as zin, zipfile.ZipFile(
        dst, "w", zipfile.ZIP_DEFLATED, compresslevel=6
    ) as zout:
        for info in zin.infolist():
            data, n = patch(zin.read(info.filename))
            patches += n
            if not info.is_dir():
                files += 1
                patched_files += bool(n)
            new_info = zipfile.ZipInfo(info.filename, date_time=info.date_time)
            new_info.compress_type = zipfile.ZIP_DEFLATED
            new_info.external_attr = info.external_attr
            new_info.create_system = info.create_system
            zout.writestr(new_info, data)
    return {"files": files, "patched_files": patched_files, "byte_patches": patches}


def extract_deb(deb: Path, dest: Path) -> Path:
    """Ekstrak .deb ke dest, kembalikan pohon usr/lib/hermes-agent."""
    dest.mkdir(parents=True, exist_ok=True)
    if shutil.which("dpkg-deb"):
        subprocess.run(["dpkg-deb", "-x", str(deb), str(dest)], check=True)
    else:
        # Parser ar sederhana: cari data.tar.* lalu ekstrak dengan tarfile.
        raw = deb.read_bytes()
        assert raw[:8] == b"!<arch>\n", "bukan file .deb (ar)"
        off = 8
        data_tar = None
        while off + 60 <= len(raw):
            header = raw[off:off + 60]
            name = header[:16].decode().strip()
            size = int(header[48:58].decode().strip())
            body = raw[off + 60:off + 60 + size]
            if name.startswith("data.tar"):
                data_tar = body
                break
            off += 60 + size + (size % 2)
        assert data_tar is not None, "data.tar tidak ditemukan di .deb"
        with tarfile.open(fileobj=io.BytesIO(data_tar)) as tar:
            tar.extractall(dest, filter="data")
    hermes = dest / "data/data/com.termux/files/usr/lib/hermes-agent"
    if not hermes.is_dir():
        sys.exit(f"pohon Hermes tidak ditemukan sesudah ekstrak deb: {hermes}")
    return hermes


def build_hermes(hermes_src: Path, dst: Path) -> dict:
    entries = []
    symlinks = []
    path_renames = 0

    def arcname(p: Path) -> str:
        nonlocal path_renames
        rel = p.relative_to(hermes_src).as_posix()
        path_renames += rel.count("com.termux")
        return f"{USR_PREFIX}/" + rel.replace("com.termux", "odin.agent")

    # Pangkas yang bukan runtime di HP: tes, aplikasi desktop, docs,
    # kontributor. Dashboard web (hermes_cli) dan skills tetap utuh.
    skip_prefixes = (
        "app/tests/", "app/apps/desktop/", "app/apps/docs/",
        "app/contributors/", "app/.github/",
    )
    # libicudata tiga salinan penuh identik -> satu file + symlink.
    icu_keep = "runtime-libs/lib/libicudata.so.78.3"
    icu_dupes = {"runtime-libs/lib/libicudata.so", "runtime-libs/lib/libicudata.so.78"}

    for root, dirs, names in os.walk(hermes_src):
        dirs.sort()
        root_p = Path(root)
        for d in list(dirs):
            p = root_p / d
            if p.is_symlink():
                dirs.remove(d)
                symlinks.append((os.readlink(p), arcname(p)))
        for name in sorted(names):
            p = root_p / name
            arc = arcname(p)
            rel = arc[len(USR_PREFIX) + 1:]
            if rel.startswith(skip_prefixes):
                continue
            if rel in icu_dupes:
                symlinks.append((Path(icu_keep).name, arc))
            elif p.is_symlink():
                symlinks.append((os.readlink(p), arc))
            elif p.is_file():
                entries.append((arc, p))
    entries.sort()
    symlinks.sort(key=lambda t: t[1])

    patches = patched_files = symlink_patches = 0
    lines = []
    for target, arc in symlinks:
        t, n = patch(target.encode())
        symlink_patches += n
        lines.append(f"{t.decode()}{ARROW}./{arc}")
    symlinks_txt = ("\n".join(lines) + "\n").encode()

    with zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as zout:
        info = zipfile.ZipInfo("SYMLINKS.txt", date_time=(1980, 1, 1, 0, 0, 0))
        info.compress_type = zipfile.ZIP_DEFLATED
        info.external_attr = 0o100644 << 16
        info.create_system = 3
        zout.writestr(info, symlinks_txt)
        for arc, p in entries:
            st = p.lstat()
            data, n = patch(p.read_bytes())
            patches += n
            patched_files += bool(n)
            info = zipfile.ZipInfo(arc, date_time=(1980, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = stat.S_IMODE(st.st_mode) << 16 | (0o100000 << 16)
            info.create_system = 3
            zout.writestr(info, data)
    return {
        "files": len(entries),
        "symlinks": len(symlinks),
        "patched_files": patched_files,
        "byte_patches": patches,
        "symlink_target_patches": symlink_patches,
        "path_segment_renames": path_renames,
    }


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--bootstrap", required=True, type=Path)
    ap.add_argument("--hermes-deb", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    args = ap.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)

    manifest = {"application_id": "odin.agent", "assets": {}}
    with tempfile.TemporaryDirectory(prefix="odin-prefix-deb-") as td:
        hermes_src = extract_deb(args.hermes_deb, Path(td) / "x")
        jobs = (
            ("odin-bootstrap.zip", lambda dst: build_bootstrap(args.bootstrap, dst)),
            ("odin-hermes.zip", lambda dst: build_hermes(hermes_src, dst)),
        )
        for name, builder in jobs:
            dst = args.out / name
            tmp = args.out / (name + ".tmp")
            stats = builder(tmp)
            tmp.replace(dst)
            manifest["assets"][name] = {
                "size_bytes": dst.stat().st_size,
                "sha256": sha256(dst),
                **stats,
            }
            print(name, manifest["assets"][name])

    # Launcher + ASGI wrapper dari repo, disalin apa adanya.
    copies = (
        (REPO / "tools/odin-prefix/odin_launcher.py", args.out / "odin_launcher.py"),
        (
            REPO / "android/local-runtime-android/src/main/python/ares_local_runtime/__init__.py",
            args.out / "ares_local_runtime/__init__.py",
        ),
        (
            REPO / "android/local-runtime-android/src/main/python/ares_local_runtime/mobile_asgi.py",
            args.out / "ares_local_runtime/mobile_asgi.py",
        ),
    )
    for src, dst in copies:
        if not src.is_file():
            sys.exit(f"file repo tidak ada: {src}")
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(src, dst)
        print("salin", dst.relative_to(args.out))

    (args.out / "manifest.json").write_text(
        json.dumps(manifest, indent=2) + "\n", encoding="utf-8"
    )
    print("manifest.json ditulis ke", args.out)


if __name__ == "__main__":
    main()
