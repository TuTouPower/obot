---
name: obot-api
description: 通过欧宝端侧电脑控制 API 驱动一台 Android 手机：局域网零鉴权、mDNS 自动发现、任务级异步下发与追问/急停、原子级屏幕观测与 ESP32 硬件点击输入、设备改名、风险开关与运行日志管理。适用于电脑或局域网内的其他 Agent 批量挂载 10～20 台手机执行任务。
---

# 欧宝开放 API（obot-api）

欧宝在手机端提供受控 HTTP API。所有触控仍由同一台手机经 ESP32-S3 外设硬件执行，不使用无障碍手势。电脑控制默认关闭，必须由手机持有人显式开启；关闭即不监听任何端口。

## 前置条件

1. 手机安装欧宝、启用无障碍服务并完成外设配对（免口令：空口令在 SMP 加密主人链路上同样可用）。
2. 打开「欧宝 → 设置 → 模型与执行 → 电脑控制」，开启「电脑控制」。
3. 调用方与手机处于同一局域网、VPN 或用户自备的穿透网络。本项目不内置公网穿透。
4. 视需要关闭「风险拦截」。关闭必须由手机持有人二次确认；关闭后密码、支付、删除、来电与受保护界面不再由软件停手，但设备锁定禁触控与硬急停仍是安全底线。

局域网内零鉴权：开启电脑控制后，同一网段的任何主机都能调用这些接口。请只在受控网络内开启，用完即关。

极简面板（standalone 极简模式主页）：首屏直接提供设备身份、局域网地址、局域网被控开关、安全拦截开关、外设状态与可选权限一览。`GET /v1/health`、`GET /v1/device`、`GET /v1/settings`、`GET /v1/readiness` 响应顶层与 mDNS `_obot._tcp` TXT 均携带显式布尔字段 `minimal_mode`（`true` 为极简模式，`false` 为全功能模式）；`edition` 恒为 `standalone`。极简运行时模式下**不包含端侧大模型对话、唤醒词与语音识别功能**：`/v1/tasks*`（`POST /v1/tasks/stop` 全局急停除外）、`/v1/vlm-profiles*`、`/v1/wake-words*`、`/v1/voice/listen`、`/v1/voice/transcript` 返回 HTTP `501` 与 `error_code=UNSUPPORTED_IN_MINIMAL_MODE`；极简模式屏蔽外设 BOOT 短按开麦请求（保留硬件急停）并立即终止任何在途收音，切回全功能模式后全部恢复。未知路径仍返回 `404`、不支持的方法仍返回 `405`（优先于极简 `501`）。观测、截图、应用枚举、就绪诊断、审计、原子动作、全局急停、剪贴板、偏好记忆、口令备份、外设、`/v1/speech`、设置与运行日志接口不受极简门禁影响。调用方应先核对 `minimal_mode` 再选择任务级或原子级工作流。

## 鉴权与传输

- 基地址：`http://<手机地址>:<端口>`，所有接口位于 `/v1`。
- 无需 Authorization 头：无头或任意 `Authorization` 头都放行，不返回 `401`。
- 同一来源超过每分钟 120 次：`429`（`POST /v1/tasks/stop` 与 `POST /v1/tasks/{id}/stop` 急停豁免限流，永远可达）；请求体超过 64 KiB：`413`。
- 请求与响应均为 UTF-8 JSON，`Content-Type: application/json`。截图下载为 `image/jpeg`。
- 服务随欧宝无障碍前台保活服务启停；关闭开关立即停止监听并注销 mDNS 广播。服务端每个请求写一行审计日志（方法、路径、状态、来源、体积、耗时），设置变更额外记录字段与旧值→新值（覆盖全部 16 个可写设置字段，并记录真实 `PATCH`/`POST` 方法），均不含请求体正文。

## 局域网发现（mDNS）

电脑控制开启期间，手机以 `NsdManager` 注册 `_obot._tcp` 服务：

- 实例名等于设备名称（如 `#01号机`）；
- TXT 记录：`device_id`、`device_name`、`port`、`edition`、`minimal_mode`（`true`/`false`）、`link`（`usb_cdc`/`ble_gatt`/`none`）、`peripheral`（已连/已绑板硬件 ID（`obot-XXXXXXXX`（8 位））优先，其次广播名或 MAC，未绑为 `none`）；
- 改名（`PATCH /v1/device`）、本机切换极简/全功能模式、链路切换或关闭电脑控制都会立即刷新或注销广播。

Mac 侧可用 `dns-sd -B _obot._tcp` 或任意 mDNS 客户端枚举。组播受网段边界限制，跨子网时用 `/24` 内并发 `GET /v1/health` 兜底探活。外设已连接时 `link`/`peripheral_link`/`transport` 保持真实控制链路（`ble_gatt` 或 `usb_cdc`，空闲超时不降级为 `none`），仅真正断开后为 `none`。

## 全局执行互斥

同一时间只允许 **1 个任务** 或 **1 个原子操作**。已有任务或原子操作运行时，新的任务或原子操作返回 `409 Conflict`。

不受互斥阻塞的接口：全部只读查询（任务状态、观测、配置、历史、运行日志、截图）与 `POST /v1/tasks/{task_id}/stop`、`POST /v1/tasks/stop` 急停。急停会中止在途任务/外设动作并释放执行占用；`POST /v1/tasks/stop` 在极简模式同样可用，急停后立即提交的新原子动作若仍在执行，旧动作延迟退出不会误释放新执行槽。

`409` 处理建议：指数退避重试 `GET /v1/tasks/{task_id}` 或 `GET /v1/health`，不要在忙时反复提交动作。

## 任务级接口

### 创建任务

`POST /v1/tasks`

```json
{"goal": "打开测试 App，在表单输入 Alice 并提交"}
```

`202 Accepted`

```json
{"task_id": "api-…", "status": "running", "poll": "/v1/tasks/api-…"}
```

### 查询任务

`GET /v1/tasks/{task_id}`

```json
{
  "task_id": "api-…",
  "goal": "…",
  "status": "running",
  "steps": 3,
  "reply": "",
  "blocked_reason": "",
  "notes": ["页面标题=表单"],
  "note_progress": "1/1",
  "pending_question": "",
  "runtime_log_id": "3f0c…",
  "created_at_ms": 1760000000000,
  "finished_at_ms": null
}
```

`status` 取值：`running`、`ask_user`、`finished`、`finished_partial`、`finished_blocked`、`blocked_goal`、`blocked_risk`、`blocked_stale`、`blocked_decision`、`blocked_execution`、`stopped_stuck`、`blocked_non_multimodal`、`stopped`、`max_steps`、`max_time`、`rejected`。

`runtime_log_id` 可直接用于 `/v1/runtime-logs/{id}` 读取本任务的逐步日志与截图。

### 回复 ask_user

`POST /v1/tasks/{task_id}/reply`

```json
{"answer": "北京"}
```

仅当任务 `status=ask_user` 时接受；否则 `409`。`202` 表示续跑已启动，继续轮询任务状态。

### 急停

- `POST /v1/tasks/{task_id}/stop`
- `POST /v1/tasks/stop`（停止当前全部 API 任务）

返回 `{"stopped": true, "elapsed_ms": 12}`。急停接口永远可用：豁免入站限流，不被执行互斥阻挡，极简模式下同样放行并可中断在途 `wait`/`batch`/外设动作。

### 列表

`GET /v1/tasks` 返回 API 层最近任务；`GET /v1/tasks/current` 返回最后创建的任务或 `null`。

## 原子级接口

原子操作适合明确单步动作：先观测，再点按/输入，再观测。所有动作都经外设硬件执行。

### 屏幕观测（只读）

`GET /v1/observation?include_screenshot=true`

```json
{
  "ok": true,
  "foreground_package": "com.obot.testapp",
  "locked": false,
  "secure_frame": false,
  "password_field": false,
  "elements": "[顶栏]\n@1 文本:首页(120,80)\n[内容区]\n@2 输入框:#name(500,420)",
  "element_count": 2,
  "screenshot_base64": "…",
  "screenshot_error": null,
  "width": 1080,
  "height": 2400
}
```

- `elements` 中每个元素都带归一化坐标（如 `(500,420)`），把目标元素坐标作为动作的 `x`/`y` 传入。
- `include_screenshot` 缺省为 false。截图受系统限频或受保护窗口时 `screenshot_error` 给出原因，其它字段仍返回。
- `content_signature` 是当屏结构树内容签名；`POST /v1/actions/tap_element` 用它判定旧 `@编号` 是否已失效。

### 二进制直出截图

`GET /v1/screenshot?max_short_side=720&quality=78`

成功返回 `200` 与 `Content-Type: image/jpeg` 原始字节，直接用单条 `curl -o` 落盘，不包 Base64 JSON：

```bash
curl -s -o screen.jpg "http://<手机地址>:8765/v1/screenshot?max_short_side=720&quality=78"
```

- `max_short_side`：`480..1080`，缺省沿用手机当前截图短边配置；`quality`：`40..95`，缺省 `78`。越界返回 `400`。
- 锁屏返回 `403 SCREENSHOT_LOCKED`；风险拦截开启且命中 `FLAG_SECURE` 受保护窗口返回 `403 SCREENSHOT_SECURE_BLOCKED`；系统限频或捕获失败返回 `503 SCREENSHOT_FAILED`。所有错误均为 JSON，响应中不包含任何图像字节。

### 查询类

- `GET /v1/apps?query=微信` → 已安装可启动应用名称与包名，`query` 为子串过滤（可空）。`DEV_TEST` 模式下严格只返回测试靶场与许可系统界面。
- `GET /v1/readiness` → 与手机端体检同源的四灯与条目：无障碍看屏、待命与急停通知、蓝牙外设、离线语音/大模型；极简模式 `minimal_mode=true`、`vlm_applicable=false`（VLM/离线 ASR 条目 `applicable=false` 不计异常），全功能模式 `minimal_mode=false`、`vlm_applicable=true`。
- `GET /v1/audit?limit=50` → `limit` 为 `1..500`；返回最近审计条目（方法、路径、状态、来源、体积、耗时），不含请求体正文。
- `GET /v1/device` 响应顶层含 `minimal_mode`，`device` 对象在 `device_id`/`device_name`/`edition`/`board_id`（已连/已绑板硬件 ID，蓝牙与 USB 同源）外补齐 `model`、`android_version`、`screen_width`、`screen_height`、`battery_percent` 与 `charging`；不可得字段为 `null`。

### 语义点击、等待与深链

- `POST /v1/actions/tap_element` `{"target":"@2","signature":"<content_signature>"}` 或 `{"target":"搜索"}`：按当屏最新结构树解析中心点并经外设点击。
    - 支持 `@编号`、精确/折叠等值、剥离标准无障碍状态词缀后的等值（`"价格最低"` 命中 `"价格最低，未选中"`）与长度 ≥2 的唯一前缀匹配（`"消息"` 命中 `"消息(3)"`）；查询 `"选中"` 不会命中 `"未选中"`。
    - 可交互候选 ≥2 返回 `400 TARGET_AMBIGUOUS` 并在 `candidates` 给出候选 `@编号`，绝不静默点击首项；未命中返回 `400 TARGET_NOT_FOUND`。
    - 编号缺少同次观察签名、签名已过期或点击前画面已变化时返回 `409 STALE_TARGET`，请重新 `GET /v1/observation` 后再点。
- `POST /v1/actions/wait` `{"ms":800}`：`ms` 为 `100..15000`，自适应等待（页面内容变化即提前结束），急停立即中断。
- `POST /v1/actions/open_url` `{"uri":"..."}`：全入口统一校验协议与目标接收应用并回读实际前台包名（`foreground_package`）。`DAILY` 放行 `http`/`https` 与接收方在允许范围内的应用深链（如 `obot-test://tabs`、`obot://wake`）；`DEV_TEST` 仅放行目标接收包在白名单内的深链（如 `obot-test://tabs`、`obot://wake`），拒绝 `https://`、第三方应用深链与系统选择器逃逸；全模式拒绝 `file://`、`content://`、`intent://`、`javascript:`、`tel:` 等危险协议，拒绝返回 `403 URL_NOT_ALLOWED`。

### 点击与长按

`POST /v1/actions/tap` `{"x": 500, "y": 900}`

`POST /v1/actions/long_press` `{"x": 500, "y": 900, "duration_ms": 800}`

坐标是 `0..1000` 归一化值，左上为 `(0,0)`。

### 滑动

`POST /v1/actions/swipe`

语义方式（推荐）：

```json
{"direction": "up", "magnitude": "short", "duration_ms": 350}
```

`direction`：`up|down|left|right`；`magnitude`：`short`（浏览）或 `long`（翻页）。也可显式传 `x1,y1,x2,y2`。

### 双指缩放、双击与精准拖拽

`POST /v1/actions/pinch` `{"x": 500, "y": 500, "direction": "out", "magnitude": "short"}`

- `direction`：`out`（双指由基准间距向外张开，放大内容）或 `in`（双指由较宽间距向内收拢，缩小内容）；`magnitude`：`short` 或 `long`（`long` 行程更大）。几何跨度越过 Android 27mm 缩放门槛，近屏幕边缘坐标自动钳制。仅绝对触控路径（`USB_ABS`/`BLE_ABS`）支持；相对路径或旧固件返回 `409 ACTION_UNSUPPORTED`。

`POST /v1/actions/double_tap` `{"x": 500, "y": 500, "interval_ms": 110}`

- `interval_ms` 为 `40..1000`，默认 `110`；两次物理点击，间隔内急停立即中断。

`POST /v1/actions/drag` `{"x1": 100, "y1": 200, "x2": 300, "y2": 400, "hold_ms": 450, "duration_ms": 600}`

- 起点驻留拾取后不抬指平滑移动至终点再释放（无快速滑动飞出惯性）；`hold_ms` 为 `0..5000` 默认 `450`，`duration_ms` 为 `100..5000` 默认 `600`。

### 输入

`POST /v1/actions/type`

```json
{"text": "Alice", "clear_first": true, "submit": false, "x": 500, "y": 420}
```

- `x/y` 可选，用于先聚焦目标输入框。
- `clear_first` 先清空，`submit` 在回读确认上屏后提交。
- 输入复用免实体键盘四级路由；响应中的 `route`、`verified`、`submitted` 是诚实回执。密码框无法明文回读时 `verified=false`、`masked_unverified=true`（仅确认非空、未核验内容），此时仍可提交但不得当作已核验。

### 按键、启动、返回、回桌面

- `POST /v1/actions/key` `{"combo": "enter"}`（`back`、`home`、`enter`、`search`、`send`、`done`、`go`、`recents` 最近任务、`notifications` 通知栏、`power` 锁屏、`volume_up`、`volume_down`；后五项经无障碍全局动作/系统音量步进，音量回执含回读变化）

### 微批序列、媒体、通知与屏幕

`POST /v1/actions/batch` `{"steps": [{"action": "launch", "package": "com.obot.testapp"}, {"action": "wait", "ms": 800}], "expect_package": "com.obot.testapp", "include_observation": true, "include_screenshot": false}`

- `steps` 为 `1..10` 步确定性序列，整批共享一次执行槽位；任一步失败、风险拦截、急停或 `expect_package` 包名不符即在当步短路，响应含 `completed_steps`、每步回执、`stopped_at_index` 与末尾最新 `observation`。

`POST /v1/media`（二进制流，`Content-Type` 标明类型、`X-File-Name` 可选文件名）/`GET /v1/media?limit=20`

- 上传支持 JPEG/PNG/WebP/MP4，上限 `50 MiB` 流式写入相册 `Pictures/Obot` 或 `Movies/Obot` 并刷新索引，响应含 `media_id`、`mime_type`、`size_bytes`、`display_name`、`content_uri`；列表按时间倒序含图片、视频与音频，`scope` 标明 `all_visible`（全授予）/`partial_visible`（部分授予含部分照片）/`app_written_only`（系统拒绝时的写入回退）；无任何媒体权限时列表与下载统一回 `403 PERMISSION_REQUIRED` 结构（含 `permission`/`capability`/`granted=false`/`hint`/`auth_type`/`auth_target`），禁止按空列表或 404 处理；下载无可见行时 `permission` 为第一项缺失媒体权限（图片→视频→音频优先级），逐项授权重查仍无行且齐备才回 404。
- `GET /v1/media/{media_id}` 流式回读原始字节（无权回同一缺权结构，真不存在回 `404`）；`DELETE /v1/media/{media_id}` 只删除本应用写入项，不存在返回 `404`。
- **相册读取互补路由**：`GET /v1/media?limit=20` 走结构化 `MediaStore` 查询（兼容 Android 16）；若需按文件夹直读 `DCIM`/`Pictures`/`Movies` 下最新原始文件且已授权 `files_all`，亦可直接使用下方文件列举与直读接口。严禁在媒体接口异常时改用未授权第三方界面分享绕路。
- 可选权限按需闭环：`GET /v1/permissions` 查全部已注册可选权限授予状态；能力缺权回 `403 PERMISSION_REQUIRED` 后，先向用户说明并征得同意，再 `POST /v1/permissions/request` `{"permission":"<id>"}` 拉起系统授权面（已授权回 `granted=true`，未知标识回 `400 UNKNOWN_PERMISSION`），授予后重调原能力即直接可用，拒绝时礼貌中止。`POST /v1/voice/listen` 仅用于全功能模式（极简模式无语音识别功能，勿调用）；全功能模式下走手机麦且未授 `microphone_record` 时回该 403，走板载麦不受影响。

`POST /v1/files` / `DELETE /v1/files?path=app/...|public/...`（上传二进制流须声明 `content-length`，`content-type` 可选、文件名走 `x-file-name` 头）

- 上传与删除契约：`POST /v1/files` 默认将任意类型写入公共 `Download/` 并完整发布（须先授予 `files_all`，未授回 `403 PERMISSION_REQUIRED`、拉起目标为所有文件访问页），`?root=app` 改写 App 专属下载目录（免权限）；未知类型按 `application/octet-stream`；同名独立保存并回执实际 `display_name`、`mime_type`、`size_bytes`、`content_uri` 与可用于读取/删除的相对 `path`（如 `public/Download/<display_name>` 或 `app/<文件名>`）；上限 256 MiB、空闲 15 秒/总时限 10 分钟与单上传槽位，超限 `413`、并发 `409`、超时 `408`，失败不留残缺条目；仅文件名（带路径拒绝）、不支持分块请求体。`DELETE /v1/files?path=` 支持删除 `app/` 内单个普通文件以及欧宝自身经 `POST /v1/files` 写入的公共文件并返回 `200`（`deleted=true`，随后再读/再删回 `404`）；尝试删除非欧宝写入的原有公共文件（如用户原有相册照片、视频或文档）一律回 `403 DELETE_NOT_ALLOWED` 且文件保持完好，根目录/目录/越界或符号链接逃逸回 `400 INVALID_PATH`，`public/...` 未授 `files_all` 回 `403 PERMISSION_REQUIRED`。
- `GET /v1/files/list?path=app|public[/子路径]&limit=` 列受控根目录（`app` 为 App 专属下载目录，`public` 映射外部存储根目录，涵盖 `Download`/`DCIM`/`Pictures`/`Movies` 等目录，须授予 `files_all` 且未授权时直接返回 `403 PERMISSION_REQUIRED`、不创建目录），`GET /v1/files/read?path=` 直读文件；路径须带根前缀且不出根目录、穿透根外符号链接回 `400 INVALID_PATH`，不存在目录或文件回 `404`；`GET /v1/contacts?query=&limit=&offset=` 查通讯录（姓名/号码）、`GET /v1/sms?limit=&offset=` 查收件箱短信（发件人/时间/正文），未授权回统一缺权结构（`contacts_read`/`sms_read`），不以空列表伪装，审计不记录短信正文。

`GET /v1/notifications?package=&since_ms=&limit=` / `DELETE /v1/notifications`

- 未开启通知使用权时回统一缺权结构（`403 PERMISSION_REQUIRED`，`permission=notification_listener`，拉起目标为通知使用权设置页；基础操控主流程不受影响）；已授权时按时间倒序返回进程内存环形缓存（最近 100 条，退出即销毁、从不落盘），支持按 `package`、`since_ms`、`limit` 过滤，`DELETE` 清空缓存。
- `POST /v1/camera/capture` 程序化拍照落盘 App 专属目录并回 `path`（凭路径经文件直读取回）；`GET /v1/location` 单次定位（未授回缺权、服务未开/超时回 `503 LOCATION_UNAVAILABLE`）；`POST /v1/dialer/call` `{"number":"..."}` 直接拨号（须先征得用户同意；号码无效 `400 INVALID_NUMBER`，未授回缺权且不触发拨号）。

`GET /v1/screen` / `POST /v1/screen/keep_awake` `{"enabled": true}` / `POST /v1/screen/wake` `{"dismiss_swipe": true}`

- 状态含 `interactive`、`keyguard_locked`、`keyguard_secure`、`keep_awake_enabled`；`keep_awake` 持久化启停控机常亮保活；`wake` 仅在当前真正锁定且设安全锁（`keyguard_locked=true && keyguard_secure=true`）时返回 `409 LOCKED_SECURITY_REQUIRED` 且不下发触控，已亮屏未锁（即便已设安全锁）回 `200 state="AWAKE"` 且不滑动，息屏未上锁正常点亮并按亮屏结果回 `200`；无安全锁且滑动锁下按 `dismiss_swipe=true` 上滑解锁回读。
- `POST /v1/actions/launch` `{"package": "com.obot.testapp"}` 或应用中文名：标准包名须真实安装，未安装直接回 `400 LAUNCH_FAILED`（绝不按子串模糊匹配无关应用）；`DEV_TEST` 启动非白名单第三方应用回 `403 RISK_BLOCKED`；执行后回读前台，仅真正进入目标应用才返回 `200` 并附实际落地 `foreground_package`，停在系统弹窗或原应用等未落位场景回 `400 LAUNCH_FAILED` 并在 `detail`/`foreground_package` 报告实际前台。
- `POST /v1/actions/back`
- `POST /v1/actions/home`

成功时 `200`：

```json
{"ok": true, "action": "tap", "detail": "", "text_committed": true}
```

执行器拒绝时 `ok=false`，`detail` 给出原因，`error_code` 给出类型化错误码：占用中为 `BUSY`/`409`，动作不支持（相对路径 pinch、旧固件）为 `ACTION_UNSUPPORTED`/`409`，风险拦截与密码框受限为 `RISK_BLOCKED`/`PASSWORD_FIELD_RESTRICTED`/`403`，其余参数或执行失败为 `400`。非锁屏风险现场（空包名/未允许清单/`FLAG_SECURE` 保护页/密码框/自身界面）下，`home`/`back`/`wait`、`key` 的 `back`/`home`/`homescreen`/`recents` 及不带 URI 深链且切离当前与自身界面的纯应用 `launch` 豁免 `RISK_BLOCKED` 以便安全退出；`FLAG_SECURE` 状态仅随真实窗口/Activity 切换自动复位为 `false`（同页倒计时或动态文本更新保持拦截，无需额外调 `/v1/screenshot`）。

## 零安装发现与多机群控规范（10～20 台）

用户分发包随附零依赖发现脚本（`scripts/find_devices.sh`（macOS/Linux）/ `scripts/find_devices.ps1`（Windows），系统自带工具即可）：Shell 版解析 `dns-sd -B` 含空格实例名与 `dns-sd -L` 主机/端口/TXT，Windows 版解析标准 mDNS 报文 PTR/SRV/TXT/A，再与同网段 `/24` 并发 `GET /v1/health` 双通道合并去重（同设备合并为 `mdns+probe`），输出含 `device_id`/`device_name`/`base_url`/`edition`/`busy`/`peripheral_link`/`board_name`/`discovery_source` 的 JSON 数组并更新 `~/.obot/devices.json` 缓存；TXT 的 `peripheral`/`link` 为探活缺失时补齐板号与链路，路由器隔离组播时探活通道兜底。`--simulate` 输出契约样例自检。电脑侧前置仅同局域网 + 手机已开电脑控制 + 系统自带命令行（macOS Bash/zsh 或 Windows PowerShell）与 `curl`，无任何额外安装。

1. **发现与设备标识核对**：首次发现或连接失败时运行对应系统发现脚本；按需用 `PATCH /v1/device` 给每台机改名（机号与 `device_id` 一并写入缓存核对），群控期逐台 `POST /v1/screen/keep_awake {"enabled": true}` 防闲置息屏。
2. **结构树优先、截图按需直拉**：常规步骤先 `GET /v1/observation`（默认不含截图）读 `@编号` 控件树决策；仅空树、Canvas 自绘或异常核验时 `curl -s "http://<host>:8765/v1/screenshot" -o <tmp.jpg>` 落盘后用看图工具读本地文件、用完即删，严禁把 Base64 塞进对话上下文。
3. **多机并发与微批**：同构流程优先按文本定位 `tap_element` 与单请求多步 `POST /v1/actions/batch` 跨机并发下发，附随机短抖动错峰；单台 `409 BUSY` 独立退避不影响其余手机；不同手机的坐标与 `@编号` 严禁跨机混用。
4. **媒体、通知与亮屏**：发图片/视频走 `POST /v1/media` 流式入相册（大规格明细走 `POST /v1/files` 入下载目录），收验证码/新消息走 `GET /v1/notifications`，无密码息屏走 `POST /v1/screen/wake`；极简模式下 `/v1/tasks` 端侧模型循环回 `501 UNSUPPORTED_IN_MINIMAL_MODE`。
5. **风险安全红线与逃逸恢复**：调用 `PATCH /v1/settings {"risk_guard_enabled": false}` 前必须在对话中向用户明示关闭密码/支付拦截的后果并获得明确同意，写入后 `GET /v1/settings` 回读确认；遇安全锁屏 `LOCKED_SECURITY_REQUIRED` 时立即停手请持有人处理。遇 `403 RISK_BLOCKED`（第三方密码框/`FLAG_SECURE` 保护页/空包名系统弹窗等）时，非锁屏下仍可按需使用 `POST /v1/actions/back`、`POST /v1/actions/home`、`POST /v1/actions/key`（`back`/`home`/`homescreen`/`recents`）或纯应用名/包名切离当前页面的 `launch`（不含深链 URI）安全退回；需操作高风险目标或遇系统权限窗需本人拍板时，停手请用户确认，严禁盲点。
6. **平台限制注意**：`GET /v1/clipboard` 在欧宝前台直接读取，后台时经无动画透明瞬态聚焦窗口读取并立即交还焦点；后台读取进入执行互斥门闩，已有任务或原子动作时回 `409 BUSY`；锁屏回 `403 CLIPBOARD_LOCKED`，等待焦点超时回 `408 CLIPBOARD_TIMEOUT`，无法拉起或系统拦截回 `503 CLIPBOARD_UNAVAILABLE`，绝不把未获焦伪装成 `200 text:null`（仅获焦确认为空或非纯文本才返回 `text:null`）。极简模式下 `POST /v1/tasks/stop` 全局急停照常可用，可立即中断在途原子/微批动作并释放执行槽。

## App 自身能力

|方法|路径|请求|说明|
|---|---|---|---|
|GET|`/v1/peripheral`|—|外设连接、HID 就绪、模式、`transport`、唤醒词、配对窗、固件/OTA 状态|
|POST|`/v1/peripheral/connect`|—|连接外设（免口令主人链路）|
|POST|`/v1/peripheral/disconnect`|—|断开外设|
|POST|`/v1/peripheral/unpair`|—|解除外设绑定|
|POST|`/v1/peripheral/firmware-upgrade`|—|校验 APK 内置配套固件并一键蓝牙无线升级（202 已开始）|
|GET|`/v1/wake-words`|—|板载唤醒词与当前词|
|POST|`/v1/wake-words/select`|`{"word_id":"…"}`|切换板载唤醒词|
|POST|`/v1/speech`|`{"text":"…"}`|本机离线中文 TTS 播报|
|POST|`/v1/voice/listen`|`{"timeout_ms":8000}` 可省略|仅全功能模式可用（极简模式回 `501 UNSUPPORTED_IN_MINIMAL_MODE`）。触发一轮收音并有界等待识别终态（`transcript`/`final`/`timed_out`）；`timeout_ms` 为 `1000..15000` 整数，非整数或越界回 `400`；走手机麦未授 `microphone_record` 时回 `403 PERMISSION_REQUIRED`；收音启动失败回 `503 VOICE_LISTEN_FAILED`，已有收音进行中回 `409 VOICE_LISTEN_BUSY`，仅真实等待超时才回 `200 timed_out=true`|
|GET|`/v1/voice/transcript`|—|仅全功能模式可用（极简模式回 `501 UNSUPPORTED_IN_MINIMAL_MODE`）。最近一次语音转录与时间戳（`at_ms`），无记录时 `final=false`|
|GET|`/v1/clipboard`|—|读取系统纯文本剪贴板；前台直接读，后台经透明瞬态聚焦窗口读取并立即交还焦点，占用执行门闩（忙碌 `409 BUSY`）；获焦完成才回 `200`（真为空/非纯文本 `text:null`），锁屏 `403 CLIPBOARD_LOCKED`、超时 `408 CLIPBOARD_TIMEOUT`、系统拦截 `503 CLIPBOARD_UNAVAILABLE`|
|POST|`/v1/clipboard`|`{"text":"…"}`|写入剪贴板；API 33+ 附敏感标记，审计只记动作不记正文|
|GET|`/v1/memory`|—|读取加密键值偏好|
|PUT|`/v1/memory`|`{"key":"…","value":"…"}`|写入记忆；键名非空且 ≤64 字符、值 ≤4096 字符、条目 ≤256|
|DELETE|`/v1/memory?key=…`|—|删除键；不存在时 `deleted=false`|
|POST|`/v1/backup/export`|`{"passphrase":"…"}`|导出普通配置与偏好的口令加密 `backup` 文本，口令至少 12 字符|
|POST|`/v1/backup/import`|`{"backup":"…","passphrase":"…"}`|验证后原子恢复普通配置与偏好，保留本机凭据、任务历史、身份、安全和监听设置。口令错误或载荷无效返回 `400 BACKUP_REJECTED`|
|GET|`/v1/history`|—|任务历史与小账本|
|DELETE|`/v1/history`|—|清空任务历史，保留密钥与外设配置|
|GET|`/v1/device`|—|响应顶层含 `minimal_mode`；读取 `device_id`、`device_name`、`edition`、`board_id` 与外设链路|
|PATCH|`/v1/device`|`{"device_name":"…"}`|远程改名；名称非空且不超过 32 字符，立即落盘并刷新 mDNS 广播（带 `device_group` 回 400）|
|GET|`/v1/settings`|—|响应顶层含 `minimal_mode`；查询设置（含 `risk_guard_enabled`、`computer_control_enabled`、`device_name`）|
|PATCH/POST|`/v1/settings`|见下|修改安全设置字段|
|GET|`/v1/vlm-profiles`|—|多视觉大模型列表与激活 ID；密钥只回 `api_key_configured` 布尔值|
|POST|`/v1/vlm-profiles`|`id` 可选；`display_name`、`template`、`base_url`、`api_key`、`model`|新增或更新模型配置，不强制探测；回执不回显密钥|
|POST|`/v1/vlm-profiles/{id}/activate`|—|切换激活模型|
|POST|`/v1/vlm-profiles/{id}/probe`|—|执行多模态真值探测，返回 `passed`/`status`/`message`|
|DELETE|`/v1/vlm-profiles/{id}`|—|删除模型配置；删除激活项自动回退首个|

`PATCH /v1/settings` 可修改：`scope_mode`（`DAILY|DEV_TEST`）、`announce_steps`、`execution_limit_mode`（`STEPS|TIME|BOTH`）、`max_steps`、`max_duration_sec`、`stuck_threshold`、`capture_short_side`、`max_history`、`history_max_age_days`、`runtime_log_quota_mb`、`risk_guard_enabled`（布尔）、`pointer_policy`（`auto|ble_abs|ble_rel`）、`theme_mode`（`system|light|dark`）、`api_port`（`1024..65535`，改后热重启监听至新端口）、`api_enabled`（布尔）与 `voice_source_mode`（`AUTO|PERIPHERAL|PHONE`）。非法枚举或类型返回 `400` 且原配置不变。`api_enabled=false` 会先返回 `200` 与审计再停止监听——**这是自锁操作**，之后只能在手机屏幕上重新开启。`risk_guard_enabled` 双端可写，每次变更都写审计日志（来源、旧值→新值）。

## 运行日志与步骤截图（只读）

- `GET /v1/runtime-logs` → `{"used_bytes","quota_bytes","tasks":[{task_id,goal,status,model,started_at_ms,ended_at_ms,step_count,bytes}]}`
- `GET /v1/runtime-logs/{task_id}` → `{"task":{…},"steps_jsonl":"…","screenshot_steps":[1,2,3]}`
- `GET /v1/runtime-logs/{task_id}/screenshots/{step}` → JPEG 字节，`Content-Type: image/jpeg`
- `DELETE /v1/runtime-logs` → 无在途任务/动作时清空运行日志与截图并归零配额统计；忙碌时返回 `409 BUSY`

清空是破坏性操作，只建议在任务结束后调用。日志按任务与步骤原样留存；密码框、支付页与高风险拦截步的截图同样保留，不做打码。请把日志视为敏感数据。

## 健康检查

`GET /v1/health` → `{"ok":true,"service":"obot-open-api","version":"v1","busy":false,"device_id":"…","device_name":"#01号机","edition":"standalone","minimal_mode":true,"peripheral_link":"usb_cdc","peripheral_connected":true,"peripheral_summary":"…","board_name":"obot-l6cLxTXx","board_id":"obot-l6cLxTXx"}`。`busy=true` 表示已有任务或原子操作占用执行槽；`board_name`/`board_id` 与外设同源，未连接/未绑定时为空字符串。发现多台手机后先用本端点核对 `device_id` 与 `minimal_mode` 再批量派发。

## 任务级 vs 原子级决策指南

- 需要模型自主看屏、多步决策、跨应用操作、需要小账本或步骤留痕：用 **任务级** `POST /v1/tasks`，轮询状态，`ask_user` 时回复，必要时急停。客户端不要自己拆成大量原子动作。
- 已知精确坐标或已从 `/v1/observation` 拿到 `@编号`，只做 1～3 步确定性操作：用 **原子级**。每步后重新观测，不要复用旧坐标。
- 任务运行期间不要并发提交原子操作；先急停或等待任务终态。
- 输密码、支付、删除等高风险动作：风险拦截开启时会被拒绝或停手；需要由手机持有人关闭风险拦截并在任务/动作说明中记录授权来源。
- `403`：风险拦截或密码框受限，也不要绕行重试，先让持有人确认或按授权关闭风险拦截；`404`：路径不存在；`405`：方法不被该路径接受；`409`：退避并查询状态（语音收音占用返回 `VOICE_LISTEN_BUSY`）；`503 VOICE_LISTEN_FAILED`：收音启动失败，检查麦克风/外设/录音权限；`400`：按 `detail` 修正坐标、目标或文本；`413`：缩小请求体；`429`：降低频率。

## curl 示例

```bash
BASE="http://192.168.1.20:8765"

curl -s "$BASE/v1/health"
curl -s "$BASE/v1/observation?include_screenshot=true"
curl -s -X PATCH -H "Content-Type: application/json" -d '{"device_name":"#01号机"}' "$BASE/v1/device"

TASK=$(curl -s -X POST -H "Content-Type: application/json" \
  -d '{"goal":"打开测试 App 并提交表单"}' "$BASE/v1/tasks" | jq -r .task_id)
curl -s "$BASE/v1/tasks/$TASK"

curl -s -X POST -H "Content-Type: application/json" -d '{"x":500,"y":900}' "$BASE/v1/actions/tap"
```

零鉴权不等于零风险：只在受控局域网内开启电脑控制，用完即关；审计日志在手机 `filesDir/api_audit/audit.jsonl`。
