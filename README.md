# SkyDroid · 对手机说话，直接操作本机

**Android 测试版 0.1.0-alpha15**　[下载最新 APK（GitHub Releases）](https://github.com/yuhuifeng1-prog/skydroid/releases/latest)　|　[新版首页与设置](./dist/SkyDroid-controls-12.png)　|　[首字速度对比](./dist/SkyDroid-first-caption.mp4)　|　[圆环演示](./dist/SkyDroid-drag.mp4)　|　[安装、自检与限制](./dist/TESTING.md)　|　[安卓源码](./android)

本版内置 FunASR 离线流式字幕与语音唤醒。中文首字可以提前显示，随后根据完整语音校正。语音指令由 Skydive 独立处理。APK 约 302 MiB（可在 Releases 下载；从源码编译请先执行 `android/setup-funasr.ps1` 拉取模型与推理库）。

- **三种控制与采屏方式**（「设置 → 默认控制方式」）：
  - **无障碍**（默认）：无需开发者选项、Wi-Fi 或 Shizuku，使用无障碍手势与输入 + 系统屏幕共享。
  - **键鼠**：通过 Shizuku 或内置本机无线调试发送物理级鼠标/键盘事件 + 系统屏幕共享。
  - **ADB 采屏**：通过 Shizuku 或内置无线调试同时接管键鼠与零拷贝虚拟显示采屏，**开始会话无需系统屏幕共享弹窗，状态栏不显示「屏幕共享中」**（`FLAG_SECURE` 隐私窗口仍由系统底层自动遮黑）。
- **悬浮圆环与双击暂停收音**（「设置 → 实时字幕与圆环」）：说话时显示单行字幕，操作时空心圆环转动；按住可拖动位置，**双击悬浮圆环即可暂停或恢复收音**。
- **视频 / 直播防串音与自定义离线语音唤醒**（「设置 → 语音唤醒词」）：打开视频或直播时**不断开会话**，自动暂停向云端发送音频并恢复正常立体声媒体外放；同时由本机离线 FunASR（开启硬件回声消除）静默监听唤醒词。唤醒词支持**直接录音录入**、**补充同音发音**、**文字输入自定义**及**页面内 15 秒实测**，说出唤醒词或双击圆环即刻恢复收音。

**方案 v0.3 · Android 独立版**　[体验离线原型](./prototype.html)　|　[主要参考 · Skyphone v0.3.1](https://github.com/qybaihe/skyphone/tree/v0.3.1/android)

一部手机即可完成安装、配对、登录、发令和停止。**不需要电脑、桌面端、USB 线或自建音视频中转服务。** 用户在手机点「开始语音控制」，同意本次屏幕共享，再说“打开计算器，算一下 128 乘 36”。计算器应在本机打开并显示 4,608。

手机端独立运行仍需联网。系统屏幕共享授权用于让 Skydive 看见当前界面。会话期间手机把画面和麦克风音频直接发给云端，动作回到本机执行。无线调试只负责在同一部手机上取得键鼠执行能力。

测试版保留静音和停止按钮。原型中的独立暂停按钮暂未实现。

## 1　为什么参考 Skyphone 的 Android 版

已核对 [qybaihe/skyphone 独立版说明](https://github.com/qybaihe/skyphone#android)、[Android 工程](https://github.com/qybaihe/skyphone/blob/v0.3.1/android/README.md)及 [lmwacn/skyphone-android](https://github.com/lmwacn/skyphone-android)。前者 v0.3.1 已提供手机浏览器登录和 Android 13+ 独立 APK。首版以该 Android 工程为参照，跳过桌面 CLI。

| 原项目模块 | SkyDroid 设计 |
|---|---|
| [ProjectionCapturer](https://github.com/qybaihe/skyphone/blob/v0.3.1/android/app/src/main/java/com/skyphone/overlay/capture/ProjectionCapturer.kt) | 借鉴 MediaProjection 采屏、帧率控制、旋转更新。只开启本次授权的采集。 |
| [SkydiveRtcClient](https://github.com/qybaihe/skyphone/blob/v0.3.1/android/app/src/main/java/com/skyphone/overlay/webrtc/SkydiveRtcClient.kt) | 隔离音视频、会话状态、动作批次和执行回执。协议变化仅影响会话适配模块。 |
| [OverlayService](https://github.com/qybaihe/skyphone/blob/v0.3.1/android/app/src/main/java/com/skyphone/overlay/service/OverlayService.kt) | 借鉴前台服务、旋转检查和命令队列。原版启动和健康检查依赖无障碍实例，需连同权限引导、断线处理一起替换。 |
| [InputBackend](https://github.com/qybaihe/skyphone/blob/v0.3.1/android/app/src/main/java/com/skyphone/overlay/input/InputBackend.kt) | 保留输入抽象的分工，重新定义鼠标与键盘事件。标准模式使用无障碍手势及编辑接口，高级模式使用鼠标与键盘。 |

**官方接入边界。** 目标引擎仍是 OpenAI Skydive。Skyphone 是社区客户端，[OpenAI 公开说明](https://help.openai.com/en/articles/20001745-using-skydive-on-mac-and-windows)介绍的是 Mac 和 Windows 产品。暂未查到对第三方 Android APK 开放的正式 Skydive SDK 或稳定协议承诺。社区客户端能连接不代表新应用已获接入许可或任何订阅均可用。优先验证应用身份、手机浏览器授权、账号资格、接口可用性和允许的分发范围。不能取得授权时明确提示「Skydive 暂不可用」，停止采集和控制，不默认换模型。若要求全程只用官方发布的客户端，手机独立运行这一条件尚无法确认。

## 2　手机端体验

### 首次设置

1. **选择控制方式。** 标准模式在系统设置开启无障碍服务。高级模式可通过 Shizuku 或无线调试激活本机键鼠。
2. **自检。** 标准模式测试点击、滑动和中文输入。高级模式测试鼠标点击、滚轮与键盘。
3. **账号。** 在手机系统浏览器完成支持的用户授权，返回应用确认会话能力。开始前不取屏，不要求复制电脑登录文件。授权材料使用 Android Keystore 保护，不写日志。
4. **授权。** 首次使用语音申请麦克风和通知权限。每次新会话在应用可见时发起系统屏幕共享请求。跨应用任务需用户选择整个屏幕。只授权单个应用时首版不开启跨应用控制。

### 日常使用

- 首页只有一个主要入口「开始语音控制」。显示本机键鼠、Skydive 账号、麦克风与采屏状态。可选快捷设置入口，仍需完成系统授权。
- 配对有效时自动重新发现本机端口，免去重复输入。手机重启、网络切换、系统撤权后分别检查无线调试开关、执行服务和配对状态，按需恢复。
- 授权成功且执行器就绪后再建立语音会话。用户可手动回到目标页面或通过经过测试的键盘导航离开控制页。通知栏常驻「暂停」「静音」「结束」，不强制安装额外应用或打开悬浮窗。
- **静音**只关闭话筒，屏幕仍共享。**暂停**阻止新动作、释放按键并暂停上传音视频，恢复前需用户确认和新画面。**结束**立即撤销输入授权、停止采屏和录音、关闭会话与执行器。网络中断、锁屏、调试服务退出均结束会话，重连不重放旧命令。

## 3　单机架构

```text
             Android 手机                             云端
   ┌───────── SkyDroid APK ───────────┐
   │ 本机屏幕 → MediaProjection → 视频  ├── WebRTC ──→ Skydive
   │ 手机话筒 → WebRTC 音轨             ├── 语音 ─────→    │
   │ 会话控制 ← 动作队列 ← 数据通道     │←── 动作 ────────┘
   │      ↓                执行回执    ├─────────────→
   │ 本地检查 → 坐标换算 → 输入通道   │
   └──────────────────────┬───────────┘
                          ↓ 仅本机的受控连接
        标准模式 → 无障碍手势及编辑接口  /  高级模式 → Shizuku 或本机 ADB 键鼠
                                          ↓
                              Android 当前前台应用
```

建议 Kotlin、Jetpack Compose、前台服务、原生 WebRTC。优先验证 Android 13+，与参考工程最低版本一致。Android 11、12 具备无线调试基础，单独评估依赖和系统差异后扩展，不能直接宣称全支持。

**本机无线调试。** 参考 [Shizuku 的通知配对流程](https://shizuku.rikka.app/zh-hans/guide/setup/)和 [libadb-android 的同机连接能力](https://github.com/MuntashirAkon/libadb-android)。不要求用户另装 Shizuku。配对与连接端口分开发现，不固定端口，拒绝局域网其他设备。需检查候选库的许可、安全记录、厂商兼容性。优先仅在本机建立受鉴权的短期连接，禁止开放局域网控制服务。仅允许固定的执行器启动和关闭流程，远端不能下发 shell 命令。撤销绑定时删除本地授权并提示在系统无线调试列表中取消保存。[Android 无线调试文档](https://developer.android.com/tools/adb?hl=zh-cn)

**采集与音频。** 申请本次 [MediaProjection](https://developer.android.com/media/grow/media-projection?hl=zh-cn) 授权后按系统要求启动 mediaProjection 和 microphone [前台服务](https://developer.android.com/develop/background-work/services/fgs/service-types?hl=zh-cn)，再取得投影实例。会话内复用单个虚拟显示，旋转时更新缓冲区尺寸。H.264、长边 1280 像素、15 fps 起测，按文字清晰度和温升调整。话筒直入 WebRTC，不采集应用内部音频。遇到系统停止回调立即清理资源。

## 4　高级模式的键鼠操作

| 任务 | 本机允许的输入 | 不支持时 |
|---|---|---|
| 打开应用、选择项目、长按 | 定位可见图标，鼠标移动、左键按下、保持、释放 | 找不到目标时询问，禁止按包名直接启动 |
| 列表滚动、拖动 | 鼠标滚轮、按住左键移动 | 仅响应触摸的控件交给用户，拒绝多指手势 |
| 中英文输入 | 键盘按下与抬起。中文通过物理键盘拼音按键与候选序号，或鼠标点击可见软键盘 | 候选不明时暂停，禁用剪贴板粘贴和文本直写 |
| 返回和主页 | 已验证的键盘导航键或鼠标点击可见系统导航栏 | 不把编辑器 Home 等同于系统主页 |

高级模式通过 Shizuku 或内置无线调试启动键鼠执行器。连接中断后停止会话，不自动切换到标准模式。

**执行顺序。** 只接受已完成的动作命令，预览不执行。以会话、动作 ID 和画面版本去重。按视频有效区域去除黑边，将坐标归一化后做旋转逆变换并换算到本机显示像素。坐标越界、旋转中、分辨率改变或动作过期时拒绝。串行执行，报告成功、失败或不支持。关键点击后检查新画面，结果不明不重复点击。

**权限边界。** ADB 授权能力高于业务所需。临时执行器仅接受结构化键鼠事件并独立检查授权、心跳和会话版本。退出后释放按键和按住的鼠标按钮。自身授权页禁用自动操作。受保护页面黑屏或锁屏时停止，不绕过 [FLAG_SECURE](https://developer.android.com/security/fraud-prevention/activities)。屏幕文字按内容处理。首版只测试低风险任务，付款、验证码、解锁、授权、删除和实际发送交给用户。仅凭键鼠流无法保证识别每个敏感按钮。默认不落盘音视频、配对码、原始按键或文本。

## 5　兼容与验收

| 测试组 | 要验证的差异 |
|---|---|
| Pixel / 接近原生 Android | 本机配对、旋转、锁屏、重启后恢复 |
| 小米 / Redmi / HyperOS | 无线调试和输入权限分别检测，按具体错误提示额外安全设置 |
| OPPO / 一加 / realme、vivo / iQOO | 通知回复、后台配对、息屏回收、物理键盘中文输入 |
| 三星 / One UI、荣耀 | 安全策略、分屏、导航模式、折叠屏尺寸切换 |
| 华为等其他系统 | 先检查兼容 Android 应用、无线 ADB、本机回连和键鼠事件能力 |

以上是待测范围。以机型、系统构建号、输入法和导航方式记录结果，升级后重测。

1. **先验证两项依赖。** 一台基线机加一台国产定制系统手机，分别验证手机浏览器授权和可用的 Skydive 会话，以及本机配对后不借助电脑完成九宫格点击、按键和滚轮。记录真实输入来源，出现触屏事件即失败。两项可独立验证。
2. **打通第一条任务。** 从手机点开始，到语音打开计算器、输入 128 × 36、显示 4,608、从通知结束。全程不连接电脑。单独测试静音后画面仍共享、暂停后无动作、旋转后丢弃旧坐标。
3. **扩机型。** 每机 20 轮计算、滚动、中文草稿和返回主页，完整成功目标至少 19 轮。锁屏、断网、撤权、旋转、服务退出各测 10 轮，目标零重放、零残留按键。记录发令到首个动作耗时、温升与耗电。未通过前不承诺兼容。

参考项目仅用于设计分析。若后续复用代码，按[仓库许可](https://github.com/qybaihe/skyphone/blob/v0.3.1/LICENSE)和各第三方组件声明逐项核查。
