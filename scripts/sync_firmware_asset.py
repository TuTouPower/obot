#!/usr/bin/env python3
"""同步 ESP32-S3 双板型合一固件应用镜像到 APK 内置资产并生成版本/SHA-256 清单。

`./src/firmware/build.sh`（16MB 带麦）与 `./src/firmware/build.sh --generic-4m`
（4MB 无麦）产出的 `hid_bridge.ino.bin` 是可直接写入 `app0`/`app1` 的应用镜像。
脚本按镜像内嵌 `OBOT_FW_META` 的 `profile=` 字段识别板型画像，校验 ESP32-S3
镜像头与单槽上限后复制为 `assets/firmware/firmware_<profile>.bin` 并写入
schema 2 清单（`manifest.json`，含 `generic_4m` 与 `voice_16m` 两档）。出厂免口令
构建（无 `secrets.h` 或 `HID_TOKEN=""`）可直接同步，不再要求非空口令烘焙
（t0196）。`--check` 供 Gradle 打包门禁复核内置资产，缺失、篡改、板型不符或
清单不符时以非零退出码阻断 APK 产出。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import struct
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_OUTPUT = ROOT / "src" / "app" / "src" / "main" / "assets" / "firmware"

MANIFEST_SCHEMA = 2
MANIFEST_FILE = "manifest.json"
CHIP_NAME = "esp32-s3"
CHIP_ID = 0x0009
MIN_IMAGE_BYTES = 288
MAX_IMAGE_BYTES = 3 * 1024 * 1024
ESP_IMAGE_MAGIC = 0xE9
ESP_APP_DESC_OFFSET = 32
ESP_APP_DESC_MAGIC = 0xABCD5432
VERSION_PATTERN = re.compile(r"OBOT_FW_META:ver=([0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?);")
PROFILE_PATTERN = re.compile(r"OBOT_FW_META:ver=[^;]+;profile=([a-z0-9_]+);")
SEMANTIC_VERSION = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?$")
SHA256_PATTERN = re.compile(r"^[0-9a-f]{64}$")
BUILD_GUIDANCE = (
    "请先运行 ./src/firmware/build.sh 与 ./src/firmware/build.sh --generic-4m "
    "编译双板型固件，再运行 python3 scripts/sync_firmware_asset.py 生成内置资产"
)
FETCH_GUIDANCE = "请先运行 python3 scripts/fetch_firmware_assets.py 拉取并校验预编译固件资产"


def build_guidance(root: Path | None = None) -> str:
    """无固件源码目录（公开仓）时引导走锁定资产拉取，有源码目录时保留本地构建引导。"""
    base = root if root is not None else ROOT
    return BUILD_GUIDANCE if (base / "src" / "firmware").is_dir() else FETCH_GUIDANCE

# 板型画像 ->（默认构建镜像路径、内置资产文件名、单槽上限字节）。
# generic_4m 为 partitions_4m.csv 双槽（app 各 0x1F0000），voice_16m 为 16M 分区表（3 MiB）。
PROFILE_SOURCES: dict[str, tuple[Path, str, int]] = {
    "generic_4m": (
        ROOT / "src" / "firmware" / "hid_bridge" / "build" / "unified_4m" / "hid_bridge.ino.bin",
        "firmware_generic_4m.bin",
        0x1F0000,
    ),
    "voice_16m": (
        ROOT / "src" / "firmware" / "hid_bridge" / "build" / "unified" / "hid_bridge.ino.bin",
        "firmware_voice_16m.bin",
        MAX_IMAGE_BYTES,
    ),
}
BOARD_PROFILES = tuple(sorted(PROFILE_SOURCES))


class FirmwareAssetError(ValueError):
    """内置固件资产缺失、损坏或与清单不一致。"""


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def validate_app_image(
    data: bytes, label: str = "固件应用镜像", max_image_bytes: int = MAX_IMAGE_BYTES
) -> None:
    if len(data) < MIN_IMAGE_BYTES:
        raise FirmwareAssetError(f"{label}体积过小（{len(data)} 字节），不是合法 ESP32-S3 应用镜像")
    if len(data) > max_image_bytes:
        raise FirmwareAssetError(f"{label}超过 OTA 分区上限（{len(data)} 字节，最大 {max_image_bytes}）")
    if data[0] != ESP_IMAGE_MAGIC:
        raise FirmwareAssetError(f"{label}镜像头魔数非法，仅支持 ESP32-S3 应用二进制（.ino.bin）")
    if not 1 <= data[1] <= 16:
        raise FirmwareAssetError(f"{label}段数量异常（{data[1]}）")
    chip_id = struct.unpack_from("<H", data, 12)[0]
    if chip_id != CHIP_ID:
        raise FirmwareAssetError(f"{label}目标芯片不匹配（chip_id=0x{chip_id:04x}），仅支持 ESP32-S3")
    app_desc_magic = struct.unpack_from("<I", data, ESP_APP_DESC_OFFSET)[0]
    if app_desc_magic != ESP_APP_DESC_MAGIC:
        raise FirmwareAssetError(f"{label}缺少 ESP-IDF 应用描述头，请勿使用 merged 或 bootloader 镜像")


def extract_version(data: bytes) -> str:
    text = data.decode("latin-1")
    match = VERSION_PATTERN.search(text)
    if match is None:
        raise FirmwareAssetError("固件镜像缺少 OBOT_FW_META 语义版本元数据，无法生成内置固件清单")
    version = match.group(1)
    if not SEMANTIC_VERSION.fullmatch(version):
        raise FirmwareAssetError(f"固件内嵌版本号不是语义版本：{version}")
    return version


def extract_profile(data: bytes) -> str:
    text = data.decode("latin-1")
    match = PROFILE_PATTERN.search(text)
    if match is None:
        raise FirmwareAssetError("固件镜像缺少 OBOT_FW_META 板型画像（profile=），无法生成内置固件清单")
    profile = match.group(1)
    if profile not in PROFILE_SOURCES:
        raise FirmwareAssetError(f"固件镜像内嵌板型画像未知：{profile}")
    return profile


def build_profile_manifest(data: bytes, profile: str) -> dict:
    if profile not in PROFILE_SOURCES:
        raise FirmwareAssetError(f"未知板型画像：{profile}")
    _, file_name, max_image_bytes = PROFILE_SOURCES[profile]
    validate_app_image(data, max_image_bytes=max_image_bytes)
    version = extract_version(data)
    embedded_profile = extract_profile(data)
    if embedded_profile != profile:
        raise FirmwareAssetError(
            f"固件镜像内嵌板型画像 {embedded_profile} 与目标板型 {profile} 不符，拒绝同步为该板型内置资产"
        )
    return {
        "boardProfile": profile,
        "version": version,
        "chip": CHIP_NAME,
        "chipId": CHIP_ID,
        "fileName": file_name,
        "sizeBytes": len(data),
        "sha256": sha256_bytes(data),
        "maxBytes": max_image_bytes,
    }


def atomic_write(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_bytes(data)
    temporary.replace(path)


def sync_assets(
    output: Path = DEFAULT_OUTPUT,
    sources: dict[str, Path] | None = None,
) -> dict:
    """同步双板型镜像并写 schema 2 清单；任一板型镜像缺失或画像不符即整体失败。"""
    resolved = sources or {profile: spec[0] for profile, spec in PROFILE_SOURCES.items()}
    if set(resolved) != set(PROFILE_SOURCES):
        raise FirmwareAssetError(f"同步源必须覆盖全部板型画像：{sorted(PROFILE_SOURCES)}")
    # 先全档校验并构建条目，全部通过后才落盘，避免后序档位失败时留半套资产。
    staged: list[tuple[dict, bytes]] = []
    profiles: dict[str, dict] = {}
    for profile in BOARD_PROFILES:
        source = resolved[profile]
        if not source.is_file():
            raise FirmwareAssetError(f"缺少 {profile} 板型合一固件应用镜像：{source}；{build_guidance()}")
        data = source.read_bytes()
        entry = build_profile_manifest(data, profile)
        staged.append((entry, data))
        profiles[profile] = entry
    for entry, data in staged:
        atomic_write(output / entry["fileName"], data)
    manifest = {"schema": MANIFEST_SCHEMA, "profiles": profiles}
    atomic_write(
        output / MANIFEST_FILE,
        (json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8"),
    )
    return manifest


def _read_manifest(output: Path) -> dict:
    guidance = build_guidance()
    manifest_path = output / MANIFEST_FILE
    if not manifest_path.is_file():
        raise FirmwareAssetError(f"缺少内置固件清单：{manifest_path}；{guidance}")
    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise FirmwareAssetError(f"内置固件清单无法解析：{manifest_path}（{error}）；{guidance}") from error
    if not isinstance(manifest, dict):
        raise FirmwareAssetError(f"内置固件清单格式非法：{manifest_path}；{guidance}")
    if manifest.get("schema") != MANIFEST_SCHEMA:
        raise FirmwareAssetError(f"内置固件清单 schema 不受支持：{manifest.get('schema')}；{guidance}")
    profiles = manifest.get("profiles")
    if not isinstance(profiles, dict) or set(profiles) != set(PROFILE_SOURCES):
        raise FirmwareAssetError(
            f"内置固件清单必须包含全部板型画像：{sorted(PROFILE_SOURCES)}；{guidance}"
        )
    for profile, entry in profiles.items():
        _, expected_file, expected_max = PROFILE_SOURCES[profile]
        if not isinstance(entry, dict):
            raise FirmwareAssetError(f"内置固件清单 {profile} 条目格式非法；{guidance}")
        version = entry.get("version")
        if not isinstance(version, str) or not SEMANTIC_VERSION.fullmatch(version):
            raise FirmwareAssetError(f"内置固件清单 {profile} 版本号非法：{version}；{guidance}")
        if entry.get("chip") != CHIP_NAME or entry.get("chipId") != CHIP_ID:
            raise FirmwareAssetError(f"内置固件清单 {profile} 目标芯片不是 ESP32-S3；{guidance}")
        if entry.get("boardProfile") != profile:
            raise FirmwareAssetError(f"内置固件清单 {profile} 条目的 boardProfile 与板型不符；{guidance}")
        if entry.get("fileName") != expected_file:
            raise FirmwareAssetError(f"内置固件清单 {profile} 文件名必须是 {expected_file}；{guidance}")
        if entry.get("maxBytes") != expected_max:
            raise FirmwareAssetError(f"内置固件清单 {profile} 单槽上限与分区表不符；{guidance}")
        size = entry.get("sizeBytes")
        if not isinstance(size, int) or isinstance(size, bool) or size < MIN_IMAGE_BYTES:
            raise FirmwareAssetError(f"内置固件清单 {profile} 体积非法：{size}；{guidance}")
        sha256 = entry.get("sha256")
        if not isinstance(sha256, str) or not SHA256_PATTERN.fullmatch(sha256.lower()):
            raise FirmwareAssetError(f"内置固件清单 {profile} SHA-256 非法：{sha256}；{guidance}")
    return manifest


def check_assets(output: Path = DEFAULT_OUTPUT) -> dict:
    guidance = build_guidance()
    manifest = _read_manifest(output)
    for profile in BOARD_PROFILES:
        entry = manifest["profiles"][profile]
        _, _, max_image_bytes = PROFILE_SOURCES[profile]
        image_path = output / entry["fileName"]
        if not image_path.is_file():
            raise FirmwareAssetError(f"缺少 {profile} 板型内置固件镜像：{image_path}；{guidance}")
        data = image_path.read_bytes()
        validate_app_image(data, f"{profile} 内置固件", max_image_bytes=max_image_bytes)
        if len(data) != entry["sizeBytes"]:
            raise FirmwareAssetError(
                f"{profile} 内置固件体积与清单不一致（实际 {len(data)}，清单 {entry['sizeBytes']}）；{guidance}"
            )
        actual_sha = sha256_bytes(data)
        if actual_sha.lower() != entry["sha256"].lower():
            raise FirmwareAssetError(
                f"{profile} 内置固件 SHA-256 与清单不一致（实际 {actual_sha}，清单 {entry['sha256']}）；{guidance}"
            )
        if build_profile_manifest(data, profile) != entry:
            raise FirmwareAssetError(f"{profile} 内置固件清单字段与镜像头不一致；{guidance}")
    return manifest


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="只校验内置资产，不复制固件")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT, help="APK 内置固件资产目录")
    args = parser.parse_args(argv)
    try:
        manifest = check_assets(args.output) if args.check else sync_assets(args.output)
    except (OSError, FirmwareAssetError) as error:
        print(f"内置固件资产校验失败：{error}", file=sys.stderr)
        return 2
    action = "校验通过" if args.check else "已生成"
    summary = "；".join(
        f"{profile} v{entry['version']} ｜ {entry['sizeBytes']} 字节 ｜ SHA-256 {entry['sha256']}"
        for profile, entry in sorted(manifest["profiles"].items())
    )
    print(f"内置固件{action}：{summary}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
