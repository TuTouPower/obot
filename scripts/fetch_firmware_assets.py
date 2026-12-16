#!/usr/bin/env python3
"""拉取并校验锁定版本的预编译 ESP32-S3 双板型固件资产（公开仓无固件源码编译入口）。"""

from __future__ import annotations

import argparse
import hashlib
import http.client
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import sync_firmware_asset as sfa

ROOT = SCRIPTS_DIR.parent
DEFAULT_LOCK_FILE = ROOT / "config" / "firmware_lock.json"
DEFAULT_OUTPUT = sfa.DEFAULT_OUTPUT
DEFAULT_CACHE = ROOT / "local" / "firmware"
DEFAULT_BASE_URL = "https://dl.kkkkyyyy.cn"

_SAFE_OBJECT_KEY_RE = re.compile(r"^[0-9A-Za-z._/-]+$")
_STREAM_CHUNK_BYTES = 64 * 1024


class FirmwareFetchError(ValueError):
    """固件锁定文件无效或固件资产下载、校验失败。"""


def _validate_sha256(raw: object, label: str) -> str:
    if not isinstance(raw, str) or not sfa.SHA256_PATTERN.fullmatch(raw.lower()):
        raise FirmwareFetchError(f"{label} SHA-256 格式非法：{raw!r}")
    return raw.lower()


def _validate_positive_int(raw: object, label: str) -> int:
    if isinstance(raw, bool) or not isinstance(raw, int) or raw <= 0:
        raise FirmwareFetchError(f"{label} sizeBytes 必须为正整数：{raw!r}")
    return raw


def _validate_object_key(raw: object, label: str) -> str:
    if not isinstance(raw, str) or not raw or raw.startswith("/") or ".." in raw or not _SAFE_OBJECT_KEY_RE.fullmatch(raw):
        raise FirmwareFetchError(f"{label} objectKey 非法：{raw!r}")
    return raw


def _validate_safe_filename(raw: object, label: str) -> str:
    if not isinstance(raw, str) or not raw or raw in {".", ".."} or "/" in raw or "\\" in raw:
        raise FirmwareFetchError(f"{label} fileName 非法：{raw!r}")
    return raw


def _validate_entry(entry: object, label: str) -> dict:
    if not isinstance(entry, dict):
        raise FirmwareFetchError(f"固件锁定条目 {label} 必须为 JSON 对象")
    return {
        **entry,
        "fileName": _validate_safe_filename(entry.get("fileName"), label),
        "objectKey": _validate_object_key(entry.get("objectKey"), label),
        "sizeBytes": _validate_positive_int(entry.get("sizeBytes"), label),
        "sha256": _validate_sha256(entry.get("sha256"), label),
    }


def _validate_lock_header(raw: object) -> str:
    if not isinstance(raw, dict) or raw.get("schema") != sfa.MANIFEST_SCHEMA:
        actual = raw.get("schema") if isinstance(raw, dict) else type(raw).__name__
        raise FirmwareFetchError(f"固件锁定文件 schema 不受支持：{actual}")
    version = raw.get("version")
    if not isinstance(version, str) or not sfa.SEMANTIC_VERSION.fullmatch(version):
        raise FirmwareFetchError(f"固件锁定文件 version 非法：{version!r}")
    if raw.get("chip") != sfa.CHIP_NAME or raw.get("chipId") != sfa.CHIP_ID:
        raise FirmwareFetchError("固件锁定文件目标芯片必须为 ESP32-S3")
    return version


def _validate_profile_entry(entry: object, profile: str, expected_version: str) -> dict:
    label = f"profiles.{profile}"
    validated = _validate_entry(entry, label)
    _, expected_file, expected_max = sfa.PROFILE_SOURCES[profile]
    if validated["fileName"] != expected_file:
        raise FirmwareFetchError(f"{label} fileName 必须为 {expected_file!r}")
    if validated.get("boardProfile") != profile:
        raise FirmwareFetchError(f"{label} boardProfile 与板型 {profile} 不符")
    if validated.get("version") != expected_version:
        raise FirmwareFetchError(f"{label} version 必须与顶层 version ({expected_version}) 一致")
    if validated.get("chip") != sfa.CHIP_NAME or validated.get("chipId") != sfa.CHIP_ID:
        raise FirmwareFetchError(f"{label} 目标芯片必须为 ESP32-S3")
    if validated.get("maxBytes") != expected_max:
        raise FirmwareFetchError(f"{label} maxBytes 必须为 {expected_max}")
    return validated


def _validate_merged_section(merged_raw: object, expected_version: str) -> dict[str, dict]:
    if not isinstance(merged_raw, dict) or "generic_4m" not in merged_raw:
        raise FirmwareFetchError("固件锁定文件缺少 merged.generic_4m 条目")
    entry = _validate_entry(merged_raw["generic_4m"], "merged.generic_4m")
    if entry.get("boardProfile") != "generic_4m":
        raise FirmwareFetchError("merged.generic_4m boardProfile 必须为 'generic_4m'")
    if entry.get("version") != expected_version:
        raise FirmwareFetchError(f"merged.generic_4m version 必须与顶层 version ({expected_version}) 一致")
    return {"generic_4m": entry}


def load_lock(lock_path: Path) -> dict:
    """读取并校验 config/firmware_lock.json 锁定清单。"""
    if not lock_path.is_file():
        raise FirmwareFetchError(f"缺少固件锁定文件：{lock_path}")
    try:
        raw = json.loads(lock_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise FirmwareFetchError(f"固件锁定文件无法解析（{lock_path}）：{exc}") from exc

    version = _validate_lock_header(raw)
    profiles_raw = raw.get("profiles")
    if not isinstance(profiles_raw, dict) or set(profiles_raw) != set(sfa.PROFILE_SOURCES):
        raise FirmwareFetchError(f"固件锁定文件必须包含全部板型画像：{sorted(sfa.PROFILE_SOURCES)}")

    profiles = {
        profile: _validate_profile_entry(profiles_raw[profile], profile, version)
        for profile in sfa.BOARD_PROFILES
    }
    manifest = _validate_entry(raw.get("manifest"), "manifest")
    merged = _validate_merged_section(raw.get("merged"), version)
    return {**raw, "manifest": manifest, "profiles": profiles, "merged": merged}


def verify_bytes(data: bytes, expected_sha256: str, expected_size: int, label: str) -> None:
    if len(data) != expected_size:
        raise FirmwareFetchError(f"{label} 大小不匹配：期望 {expected_size} 字节，实际 {len(data)} 字节")
    actual_sha = sfa.sha256_bytes(data)
    if actual_sha != expected_sha256.lower():
        raise FirmwareFetchError(f"{label} SHA-256 不匹配：期望 {expected_sha256}，实际 {actual_sha}")


def _is_valid_http_base_url(base_url: str) -> bool:
    if not isinstance(base_url, str) or not base_url or not base_url.isascii():
        return False
    if any(ord(ch) <= 0x20 or ord(ch) == 0x7F for ch in base_url):
        return False
    try:
        parsed = urllib.parse.urlsplit(base_url)
        _ = parsed.port
    except ValueError:
        return False
    return parsed.scheme in {"http", "https"} and bool(parsed.hostname)


def _download_verified(url: str, target: Path, expected_sha256: str, expected_size: int, label: str) -> bytes:
    """带字节上限与流式哈希校验的下载，任何异常均清理 .part 临时文件。"""
    target.parent.mkdir(parents=True, exist_ok=True)
    part = target.with_suffix(target.suffix + ".part")
    hasher = hashlib.sha256()
    total = 0
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "ObotFirmwareFetch/1.0"})
        with urllib.request.urlopen(req, timeout=120) as resp, part.open("wb") as handle:
            status = getattr(resp, "status", 200)
            if status != 200:
                raise FirmwareFetchError(f"下载 {label} 失败（{url}）：HTTP {status}")
            while True:
                chunk = resp.read(_STREAM_CHUNK_BYTES)
                if not chunk:
                    break
                total += len(chunk)
                if total > expected_size:
                    raise FirmwareFetchError(f"{label} 下载大小超过预期 {expected_size} 字节")
                handle.write(chunk)
                hasher.update(chunk)
    except FirmwareFetchError:
        part.unlink(missing_ok=True)
        raise
    except (OSError, urllib.error.URLError, http.client.HTTPException, UnicodeError, ValueError) as exc:
        part.unlink(missing_ok=True)
        raise FirmwareFetchError(f"下载 {label} 失败（{url}）：{exc}") from exc

    if total != expected_size:
        part.unlink(missing_ok=True)
        raise FirmwareFetchError(f"{label} 大小不匹配：期望 {expected_size} 字节，实际 {total} 字节")
    actual_sha = hasher.hexdigest()
    if actual_sha != expected_sha256.lower():
        part.unlink(missing_ok=True)
        raise FirmwareFetchError(f"{label} SHA-256 不匹配：期望 {expected_sha256}，实际 {actual_sha}")
    part.replace(target)
    return target.read_bytes()


def _obtain_asset(
    entry: dict,
    *,
    label: str,
    base_url: str,
    cache_dir: Path,
    existing_path: Path | None,
    force: bool,
) -> bytes:
    expected_sha = entry["sha256"]
    expected_size = entry["sizeBytes"]
    cache_path = cache_dir / entry["fileName"]

    if not force:
        for candidate in (existing_path, cache_path):
            if candidate is not None and candidate.is_file():
                data = candidate.read_bytes()
                try:
                    verify_bytes(data, expected_sha, expected_size, label)
                    if candidate != cache_path:
                        sfa.atomic_write(cache_path, data)
                    return data
                except FirmwareFetchError:
                    continue

    if not _is_valid_http_base_url(base_url):
        raise FirmwareFetchError(f"非法固件下载基址：{base_url!r}")
    url = f"{base_url.rstrip('/')}/{entry['objectKey']}"
    return _download_verified(url, cache_path, expected_sha, expected_size, label)


def _verify_staged_manifest_matches(manifest_bytes: bytes, built_metas: dict[str, dict]) -> None:
    """落盘前先在内存中核对 manifest.json 与各板型镜像元数据完全一致。"""
    try:
        manifest_obj = json.loads(manifest_bytes.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise FirmwareFetchError(f"manifest.json 无法解析：{exc}") from exc
    if not isinstance(manifest_obj, dict) or manifest_obj.get("schema") != sfa.MANIFEST_SCHEMA:
        raise FirmwareFetchError("manifest.json schema 非法")
    profiles = manifest_obj.get("profiles")
    if not isinstance(profiles, dict) or set(profiles) != set(sfa.PROFILE_SOURCES):
        raise FirmwareFetchError(f"manifest.json 必须包含全部板型：{sorted(sfa.PROFILE_SOURCES)}")
    for profile, built_meta in built_metas.items():
        if profiles.get(profile) != built_meta:
            raise FirmwareFetchError(f"manifest.json 中 {profile} 条目与对应固件镜像元数据不一致")


def check_destination(lock_path: Path = DEFAULT_LOCK_FILE, output: Path = DEFAULT_OUTPUT) -> dict:
    """只读核验目标目录固件资产同时匹配锁定文件 SHA-256 与 ESP32-S3 清单规范。"""
    lock_obj = load_lock(lock_path)
    manifest_entry = lock_obj["manifest"]
    manifest_path = output / manifest_entry["fileName"]
    if not manifest_path.is_file():
        raise FirmwareFetchError(f"缺少内置固件清单：{manifest_path}")
    verify_bytes(
        manifest_path.read_bytes(),
        manifest_entry["sha256"],
        manifest_entry["sizeBytes"],
        "manifest.json",
    )
    for profile in sfa.BOARD_PROFILES:
        entry = lock_obj["profiles"][profile]
        image_path = output / entry["fileName"]
        if not image_path.is_file():
            raise FirmwareFetchError(f"缺少 {profile} 固件镜像：{image_path}")
        verify_bytes(image_path.read_bytes(), entry["sha256"], entry["sizeBytes"], profile)
    try:
        return sfa.check_assets(output=output)
    except sfa.FirmwareAssetError as exc:
        raise FirmwareFetchError(str(exc)) from exc


def _stage_profiles(
    lock_obj: dict,
    *,
    output: Path,
    base_url: str,
    ver_cache: Path,
    force: bool,
) -> tuple[list[tuple[Path, bytes]], dict[str, dict]]:
    staged_files: list[tuple[Path, bytes]] = []
    built_metas: dict[str, dict] = {}
    for profile in sfa.BOARD_PROFILES:
        entry = lock_obj["profiles"][profile]
        image_bytes = _obtain_asset(
            entry,
            label=profile,
            base_url=base_url,
            cache_dir=ver_cache,
            existing_path=output / entry["fileName"],
            force=force,
        )
        try:
            built_meta = sfa.build_profile_manifest(image_bytes, profile)
        except sfa.FirmwareAssetError as exc:
            raise FirmwareFetchError(f"{profile} 镜像头校验失败：{exc}") from exc
        if built_meta["sha256"] != entry["sha256"] or built_meta["version"] != entry["version"]:
            raise FirmwareFetchError(f"{profile} 镜像元数据与固件锁定文件不一致")
        built_metas[profile] = built_meta
        staged_files.append((output / entry["fileName"], image_bytes))
    return staged_files, built_metas


def fetch_assets(
    *,
    lock_path: Path = DEFAULT_LOCK_FILE,
    output: Path = DEFAULT_OUTPUT,
    cache_dir: Path = DEFAULT_CACHE,
    base_url: str = DEFAULT_BASE_URL,
    force: bool = False,
    with_merged: bool = False,
    merged_output: Path | None = None,
) -> dict:
    """先全部校验下载到缓存，确认全部通过后再原子写入目标资产目录。"""
    lock_obj = load_lock(lock_path)
    ver_cache = cache_dir / f"v{lock_obj['version']}"

    manifest_entry = lock_obj["manifest"]
    manifest_bytes = _obtain_asset(
        manifest_entry,
        label="manifest.json",
        base_url=base_url,
        cache_dir=ver_cache,
        existing_path=output / manifest_entry["fileName"],
        force=force,
    )
    profile_files, built_metas = _stage_profiles(
        lock_obj, output=output, base_url=base_url, ver_cache=ver_cache, force=force,
    )
    _verify_staged_manifest_matches(manifest_bytes, built_metas)
    staged_files = [(output / manifest_entry["fileName"], manifest_bytes), *profile_files]

    merged_bytes: bytes | None = None
    merged_dest: Path | None = None
    merged_cache_path: Path | None = None
    if with_merged:
        merged_entry = lock_obj["merged"]["generic_4m"]
        merged_cache_path = ver_cache / merged_entry["fileName"]
        merged_dest = merged_output or merged_cache_path
        merged_bytes = _obtain_asset(
            merged_entry,
            label="generic_4m_merged",
            base_url=base_url,
            cache_dir=ver_cache,
            existing_path=merged_dest if merged_dest != merged_cache_path else None,
            force=force,
        )

    for dest, data in staged_files:
        sfa.atomic_write(dest, data)
    if merged_bytes is not None and merged_dest is not None and merged_dest != merged_cache_path:
        sfa.atomic_write(merged_dest, merged_bytes)
    manifest = check_destination(lock_path=lock_path, output=output)
    return {**manifest, "mergedPath": str(merged_dest)} if merged_dest is not None else manifest


def main(argv: list[str] | None = None) -> int:
    default_base = (os.environ.get("OBOT_APK_PUBLIC_BASE_URL") or "").strip() or DEFAULT_BASE_URL
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="只读校验本地目标目录固件资产")
    parser.add_argument("--force", action="store_true", help="忽略本地缓存重新下载")
    parser.add_argument("--lock-file", type=Path, default=DEFAULT_LOCK_FILE, help="固件锁定文件")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT, help="内置固件输出目录")
    parser.add_argument("--cache-dir", type=Path, default=DEFAULT_CACHE, help="本地缓存目录")
    parser.add_argument("--base-url", default=default_base, help="固件下载基址")
    parser.add_argument("--with-merged", action="store_true", help="同时拉取 DIY 4MB 整片刷机镜像")
    parser.add_argument("--merged-output", type=Path, default=None, help="4MB 整片镜像保存路径")
    args = parser.parse_args(argv)

    try:
        if args.check:
            result = check_destination(lock_path=args.lock_file, output=args.output)
        else:
            result = fetch_assets(
                lock_path=args.lock_file,
                output=args.output,
                cache_dir=args.cache_dir,
                base_url=args.base_url,
                force=args.force,
                with_merged=args.with_merged,
                merged_output=args.merged_output,
            )
    except (OSError, FirmwareFetchError) as exc:
        print(f"固件资产检查/拉取失败：{exc}", file=sys.stderr)
        return 2

    action = "校验通过" if args.check else "已就绪"
    summary = "；".join(
        f"{profile} v{entry['version']} ({entry['sizeBytes']} B)"
        for profile, entry in sorted(result["profiles"].items())
    )
    if result.get("mergedPath"):
        summary += f"；DIY 整片镜像：{result['mergedPath']}"
    print(f"预编译固件资产{action}：{summary}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
