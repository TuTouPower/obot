#!/usr/bin/env python3
"""拉取并校验 t0119 内置离线 Paraformer 模型与 sherpa-onnx Android 运行库。

模型与 JNI 二进制不进入 Git；脚本按固定 URL + SHA-256 拉取到 local/ 缓存，
再复制到 main 源集的 assets/ 与 jniLibs/ 目录。`--check` 只校验目标文件。
自 t0176 起模型本体备齐到 main/modelsrc（不随 APK 打包，仅作 Release 上传源与本地备料），运行时按固定 URL+SHA 动态下载；tokens 仍备齐到 assets 随包。
"""
from __future__ import annotations

import argparse
import hashlib
import shutil
import sys
import tarfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_CACHE = ROOT / "local" / "sherpa"

MODEL_NAME = "sherpa-onnx-paraformer-zh-small-2024-03-09"
MODEL_URL = (
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
    f"{MODEL_NAME}.tar.bz2"
)
MODEL_TAR_SHA256 = "da92b3db5218c5be53aad53e57d1b6e63e7fc98a0e054fbdd6dbe18e9c6b1450"
MODEL_FILE_SHA256 = "3ef6c19369b912f7caf3cef8e545c5ccd1a33d9d7ec792a46668dc41c4b229ec"
TOKENS_FILE_SHA256 = "4b2d964e18b9cf139b473003b6698fb2ed9a2a5ec55b93daa677b28f578897aa"

ANDROID_NAME = "sherpa-onnx-v2.0.3-android"
ANDROID_URL = (
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/"
    f"{ANDROID_NAME}.tar.bz2"
)
ANDROID_TAR_SHA256 = "2a30b222abae6d5cf544df4a1c27944279449c25dbb9c755097189cb45db1df0"
ANDROID_SO_FILES = (
    "libonnxruntime.so",
    "libsherpa-onnx-jni.so",
)
OBSOLETE_SO_FILES = (
    "libsherpa-onnx-c-api.so",
    "libsherpa-onnx-cxx-api.so",
)

ASSETS_DIR = ROOT / "src" / "app" / "src" / "main" / "assets" / "asr"
# t0176：模型本体只作 Release 上传源与本地备料，不再打进 APK（运行时动态下载）；tokens 仍随包。
MODEL_DEST = ROOT / "src" / "app" / "src" / "main" / "modelsrc" / "asr" / "model.int8.onnx"
JNI_DIR = ROOT / "src" / "app" / "src" / "main" / "jniLibs" / "arm64-v8a"


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_sha256(path: Path, expected: str, label: str) -> None:
    if not path.is_file():
        raise FileNotFoundError(f"缺少{label}: {path}")
    actual = sha256_file(path)
    if actual.lower() != expected.lower():
        raise ValueError(f"{label} SHA-256 不匹配: {path} ({actual})")


def download(url: str, target: Path, expected_sha256: str, force: bool = False) -> Path:
    if target.is_file() and not force:
        try:
            verify_sha256(target, expected_sha256, target.name)
            print(f"缓存命中: {target}")
            return target
        except ValueError:
            print(f"缓存校验失败，重新下载: {target}")
    target.parent.mkdir(parents=True, exist_ok=True)
    part = target.with_suffix(target.suffix + ".part")
    print(f"下载: {url}")
    with urllib.request.urlopen(url, timeout=120) as response, part.open("wb") as output:
        shutil.copyfileobj(response, output, 1024 * 1024)
    verify_sha256(part, expected_sha256, target.name)
    part.replace(target)
    return target


def _extract_member(archive: tarfile.TarFile, predicate, target: Path) -> None:
    member = next((item for item in archive.getmembers() if item.isfile() and predicate(item.name)), None)
    if member is None:
        raise ValueError(f"归档缺少必需文件: {predicate}")
    source = archive.extractfile(member)
    if source is None:
        raise ValueError(f"无法读取归档成员: {member.name}")
    target.parent.mkdir(parents=True, exist_ok=True)
    part = target.with_suffix(target.suffix + ".part")
    with source, part.open("wb") as output:
        shutil.copyfileobj(source, output, 1024 * 1024)
    part.replace(target)


def install_model(model_tar: Path) -> None:
    with tarfile.open(model_tar, "r:bz2") as archive:
        _extract_member(
            archive,
            lambda name: name.endswith("/model.int8.onnx"),
            MODEL_DEST,
        )
        _extract_member(
            archive,
            lambda name: name.endswith("/tokens.txt"),
            ASSETS_DIR / "tokens.txt",
        )
    verify_sha256(MODEL_DEST, MODEL_FILE_SHA256, "离线模型")
    verify_sha256(ASSETS_DIR / "tokens.txt", TOKENS_FILE_SHA256, "tokens.txt")


def install_android_libs(android_tar: Path) -> None:
    with tarfile.open(android_tar, "r:bz2") as archive:
        for name in ANDROID_SO_FILES:
            _extract_member(
                archive,
                lambda member_name, wanted=name: member_name.endswith(f"jniLibs/arm64-v8a/{wanted}"),
                JNI_DIR / name,
            )
    for name in ANDROID_SO_FILES:
        if not (JNI_DIR / name).is_file():
            raise FileNotFoundError(f"缺少 sherpa-onnx JNI 库: {JNI_DIR / name}")
    for name in OBSOLETE_SO_FILES:
        (JNI_DIR / name).unlink(missing_ok=True)


def check_destination() -> int:
    try:
        verify_sha256(MODEL_DEST, MODEL_FILE_SHA256, "离线模型")
        verify_sha256(ASSETS_DIR / "tokens.txt", TOKENS_FILE_SHA256, "tokens.txt")
        for name in ANDROID_SO_FILES:
            if not (JNI_DIR / name).is_file():
                raise FileNotFoundError(f"缺少 sherpa-onnx JNI 库: {JNI_DIR / name}")
    except (FileNotFoundError, ValueError) as error:
        print(f"检查失败: {error}", file=sys.stderr)
        return 2
    print("离线语音资产已就绪")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="只校验目标文件，不下载")
    parser.add_argument("--force", action="store_true", help="忽略缓存重新下载")
    parser.add_argument("--cache-dir", type=Path, default=DEFAULT_CACHE, help="下载缓存目录")
    args = parser.parse_args()

    if args.check:
        return check_destination()

    try:
        model_tar = download(
            MODEL_URL,
            args.cache_dir / f"{MODEL_NAME}.tar.bz2",
            MODEL_TAR_SHA256,
            force=args.force,
        )
        android_tar = download(
            ANDROID_URL,
            args.cache_dir / f"{ANDROID_NAME}.tar.bz2",
            ANDROID_TAR_SHA256,
            force=args.force,
        )
        install_model(model_tar)
        install_android_libs(android_tar)
    except (OSError, ValueError, tarfile.TarError) as error:
        print(f"拉取失败: {error}", file=sys.stderr)
        return 1
    return check_destination()


if __name__ == "__main__":
    raise SystemExit(main())
