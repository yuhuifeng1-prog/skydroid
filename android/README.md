# SkyDroid Android

[测试说明](../dist/TESTING.md) · [设计文档](../README.md)

基于 [Skyphone Android v0.3.1](https://github.com/qybaihe/skyphone/tree/v0.3.1/android)，上游提交 15645a1eda317a4cf9e5da0cb4786d9b0d98faf6。保留上游 Kotlin 命名空间，应用 ID 独立。MIT 许可和第三方声明在项目根目录。社区客户端与 OpenAI 无官方隶属关系。

使用 JDK 17、Android SDK Platform 36、Build Tools 35.0.0 和 Gradle 8.11.1。从 android 目录执行以下命令。

```powershell
.\setup-funasr.ps1
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
```

测试版产物位于 `app/build/outputs/apk/debug/app-debug.apk`。debug 构建使用本机测试签名，禁用 debuggable。自行构建签名可能与分发包不同。

- `ui/PairActivity.kt` 提供默认控制方式、系统授权入口与两种免登录自检。通过设置进入，首次默认为无障碍，之后使用保存在本机的选择。`ui/PairReply.kt` 仅用于高级模式。
- 云端握手和重连固定使用 Default（sd-fast）。弱网时允许视频码率自适应下调，音频发送优先级提高。屏幕更新被限帧时，截屏线程按剩余间隔请求一次最新画面，不重发已交付的纹理。执行状态通知异步提交，同一执行状态下省去重复构建。首个实际操作的到达与排队时间分别记录。
- `input/ControlInput.kt` 负责持久化模式并选择唯一输入通道。标准模式使用 `SkyAccessibilityService` 的手势和 Android 13 输入接口，不读取窗口控件树或剪贴板。高级模式沿用 Shizuku 和本机 ADB。
- `input/ShizukuLink.kt` 通过 Shizuku API 13.1.5 请求授权，绑定非守护模式的 `ShizukuMouse`。仅传递固定键鼠事件，服务校验调用者 UID。管理器需另外安装。
- `input/LocalInput.kt` 管理两种互斥连接。备用 ADB 通道仅连接本机回环地址，私钥保存在 Android Keystore。
- `input/MouseAgent.java` 在已授权的调试会话内处理固定格式的鼠标和键盘事件。没有任意命令接口。
- `service/OverlayService.kt` 管理手机采屏、话筒、命令队列、断开及停止。
- `caption/` 提供本机中文流式转写、可拖动圆环、操作状态及离线试说。正式会话复用 WebRTC 的 PCM16 音频，试说仅在页面前台独立采音。识别结果只供显示，不参与指令执行。模型随 APK 分发，由 sherpa-onnx 直接从 assets 加载。
- [FunASR 流式 Paraformer](https://github.com/modelscope/FunASR/tree/main/examples/industrial_data_pretraining/paraformer_streaming) 使用 [INT8 转换版](https://huggingface.co/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en) 和 sherpa-onnx 2.0.4。首次构建前在 Windows PowerShell 运行 setup-funasr.ps1，下载并校验三个模型文件和 Android AAR。已有文件校验通过即跳过。手机端无需下载。相关许可见 LICENSES 目录。
- 首字预览使用同一个 FunASR 模型的独立解码流。检测到清晰起音时，最多取约 50 毫秒前导和 290 毫秒语音，仅对该副本补静音并解码一次。只预览首个汉字。正常识别流可以替换或撤回它。没有候选、输入太弱、开头为英文或主流已经可以解码时沿用正常字幕。文字更新会立即请求绘制。
- 识别线程从 PCM16 副本取样，保留 180 毫秒开头，静音 450 毫秒后补齐解码上下文。检测到媒体播放时提高起音门槛。音频队列丢帧、录音格式变化或静音后重新建立解码流。应用名修正限于字幕文本。
- `input/CommandExecutor.kt` 执行手机上的键鼠动作。禁止直接启动目标应用。

首版保留上游账户和网络代码，云端可用性依赖服务端和账号。真实登录、语音到操作的端到端流程尚未验证。
