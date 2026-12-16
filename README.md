# 欧宝（obot）

**给桌面 AI Agent 装上一只操作 Android 真机的物理手** —— 开源、可审计的 Android 端侧看屏与输入执行桥，配合外置 ESP32-S3 物理 HID 指针棒，在**不长期开启 USB 调试（ADB）、不申请无障碍模拟手势权限、不压制手机屏幕软键盘**的前提下，实现 Claude Code / Cursor / OpenClaw 等桌面 Agent 的真机自动化交互与 UI 回归验收，同时完整内置离线语音助手能力。

## 核心架构特点

- **物理指针执行，不占软键盘**：触控点击、长按、滑动、双指缩放全部由外置 ESP32-S3 通过原生 USB HID / BLE HOGP 绝对触控协议注入（无兼容支持时自动回退相对鼠标）；设备端**不注册实体键盘描述符（`keyboard=false`）**，常连时搜狗/系统软键盘照常弹出。
- **按需无障碍观察 + 免键盘文本路由**：手机端仅用无障碍能力读取界面结构树与按需截帧，空闲期休眠零轮询；文字输入依次走「无障碍直填 / Android 13+ 输入法整段提交 → 鼠标长按点粘贴菜单 → 页面数字盘 → 屏幕键盘兜底」。
- **桌面 Agent 零安装挂载**：拷贝 [`assets/user_skill/obot/`](assets/user_skill/obot/SKILL.md) 到你的桌面 Agent（内置 macOS `dns-sd` 与 Windows PowerShell 双原生发现脚本），即可自动发现局域网内开启电脑控制的 Android 设备。
- **完整支持端侧独立语音模式**：内置 `sherpa-onnx` + `Paraformer` 中文离线语音识别（模型按需首次下载并核验 SHA-256）与系统离线 TTS；搭配带麦 16MB 外设可实现板载离线唤醒。

______________________________________________________________________

## 安全与使用边界（请务必阅读）

- **仅限本人设备与授权测试**：本工具设计用于个人效率辅助与授权的移动 App 自动化验收；使用者须严格遵守所在国家法律法规及目标应用服务条款，严禁用于任何未授权自动化或违法违规用途。
- **局域网电脑控制默认关闭**：开启「电脑控制」后，手机会在局域网暴露 HTTP 接口（`0.0.0.0:<端口>`）与 mDNS `_obot._tcp` 广播且**不校验 `Authorization` 头**。请**仅在受信任的私有局域网内开启，用完即关**，切勿在公共 Wi-Fi 下开启。
- **风险拦截默认开启**：软件层默认拦截密码框、支付/删除/来电及 `FLAG_SECURE` 受保护界面；系统锁屏禁触控底线始终生效。

______________________________________________________________________

## 安装与上手

### 1. 获取手机端 APK

提供境内外双高速分流（同一官方发布签名、相同 SHA-256）：

- **国内加速下载**：`https://dl.kkkkyyyy.cn/obot/latest.json`
- **GitHub Releases（含同源签名 APK、DIY 固件与 Skill 压缩包）**：`https://github.com/TuTouPower/obot/releases`

### 2. DIY 空白 ESP32-S3 4MB 开发板刷机（单机体验）

仓库开放预编译 `generic_4m` 固件供自备 ESP32-S3（推荐 4MB 单口迷你板，如微雪 `ESP32-S3-Zero`）个人免费单机体验：

1. 从 [GitHub Releases](https://github.com/TuTouPower/obot/releases) 下载对应版本的 `obot-firmware-generic_4m-v<version>-merged.bin`（或通过脚本 `python3 scripts/fetch_firmware_assets.py --with-merged` 拉取至 `local/firmware/v<version>/obot-firmware-generic_4m-v<version>-merged.bin`）。
2. 使用 `esptool` 整片刷入（以实际下载路径为准）：

```bash
esptool --chip esp32s3 --port <SERIAL_PORT> write-flash 0x0 local/firmware/v<version>/obot-firmware-generic_4m-v<version>-merged.bin
```

3. 刷完后拔下电脑连接（让板子脱离 USB 独立供电以启用 BLE 广播，或直接经 OTG 接入手机走有线 `usb_abs`），在手机欧宝 App 中通过「扫码连接」或「蓝牙设备」选板绑定即可（免口令，首次建连自动认主；换绑手机长按板载 `BOOT` 键 8 秒清空主人）。

### 3. 挂载桌面 Agent Skill

直接将 [`assets/user_skill/obot`](assets/user_skill/obot/SKILL.md) 文件夹拷贝到你的桌面 Agent Skills 目录（或在 Release 中下载 `obot-skill-v<version>.zip` 解压），参考 [`SKILL.md`](assets/user_skill/obot/SKILL.md) 内的发现命令与接口说明即可开始操控。

______________________________________________________________________

## 从源码编译与运行单测

本公开仓库包含完整可独立构建的 Android 客户端源码（`src/app/`）与全部离线 JVM/Robolectric 单元测试。

1. **环境要求**：JDK 17、Android SDK 35、Python 3.11+。
2. **拉取离线语音 JNI/词表与锁定版本预编译固件资产**（自动按 SHA-256 校验）：

```bash
python3 scripts/fetch_asr_models.py
python3 scripts/fetch_firmware_assets.py
```

3. **构建与跑单测**：

```bash
./src/gradlew -p src :app:testDebugUnitTest :app:assembleDebug :app:lintDebug
```

构建产物输出至 `artifacts/obot-v<version>-debug.apk`（Release 未配置本地签名材料时产出 `src/app/build/outputs/apk/release/app-release-unsigned.apk`）。

______________________________________________________________________

## 分层开源与许可声明

本项目按模块采取分层许可，详情见仓库根目录 [LICENSE](LICENSE) 与各子协议全文：

|目录 / 产物|许可协议|授权范围|
|---|---|---|
|`assets/user_skill/obot/`|**MIT**（[LICENSE-MIT](LICENSE-MIT)）|桌面 Agent Skill 与跨平台发现脚本，允许自由集成、修改与分发|
|`src/app/` 及构建脚本|**PolyForm Shield 1.0.0**（[LICENSE-POLYFORM-SHIELD](LICENSE-POLYFORM-SHIELD)）|源码完全公开可审计与学习自用，禁止用于提供与本项目竞争的商业产品或换皮售卖|
|预编译 ESP32-S3 固件镜像|**专有二进制许可**（[LICENSE-FIRMWARE-BINARY](LICENSE-FIRMWARE-BINARY)）|允许个人免费单机刷入自备 ESP32-S3 及官方硬件使用；禁止商业预装分发与逆向|
