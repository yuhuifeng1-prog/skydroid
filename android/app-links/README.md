# Android 账号接入与发布检查

## 当前方案：手机浏览器 + 本机回环回调

Android 端现已支持无需电脑、直接调用手机浏览器登录 ChatGPT，并将换取的凭据直接用于 Skydive 实时会话（`/realtime/sd`）。此前基于 SIWC 的身份验证（`ChatGptOidc.kt`、仅校验 `id_token` 的 Nimbus JWKS 流程，以及依赖自有 client_id 与已验证 HTTPS App Link 的 `.ChatGptCallback`）已移除：该流程既需要未获批的客户端注册，也无法获得 `/realtime/sd` 所需的访问令牌。本目录下的 `assetlinks.json`、`callback.html`、`headers.txt` 仅作为历史候选材料保留，当前 APK 不再声明该 App Link。

> **声明**：当前登录使用 Codex 公开 OAuth 客户端 `app_EMoamEEZ73f0CkXaXp7hrann`（与桌面端 `src/auth.rs` 相同），本项目与 OpenAI 无隶属关系。v0.3.1 的浏览器登录与令牌流程已通过单元测试与 CI；真实账号登录、浏览器回跳、令牌刷新与实时会话的真机体验欢迎通过 Issues 与 Discussions 反馈。

## 授权与回调流程

1. **授权请求**：`net/ChatGptOAuth.kt` 与桌面端 `src/auth.rs` 对齐：
   - `authorize`：`https://auth.openai.com/oauth/authorize`
   - `token`：`https://auth.openai.com/oauth/token`
   - `client_id`：`app_EMoamEEZ73f0CkXaXp7hrann`
   - `redirect_uri`：`http://localhost:1455/auth/callback`
   - `scope`：`openid profile email offline_access`
   - PKCE S256、随机 `state`、`id_token_add_issuer=true`、`id_token_add_organizations=true`、`codex_cli_simplified_flow=true`、`originator=codex_cli_rs`；「切换账号」额外附带 `prompt=select_account`。
2. **前台服务保活**：`service/SignInService.kt` 声明 `FOREGROUND_SERVICE_SPECIAL_USE` 与 `foregroundServiceType="specialUse"`（含 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE=oauth_loopback_callback`），防止浏览器处于前台时系统冻结应用进程与回环监听。服务最长存活 5 分钟，收到回调、取消、完成或超时后自动停止。
3. **本机回环监听**：`net/LoopbackServer.kt` 仅绑定 `127.0.0.1:1455`，仅接受 `Host` 为 `localhost:1455` 或 `127.0.0.1:1455` 的 `GET /auth/callback`，拒绝重复参数并校验 `state`、`error`/`error_description`。收到有效授权码或授权错误后，向浏览器返回带安全响应头（`no-store`、`no-referrer`、严格 CSP、HTML 转义）的 `302 Found`（`Location: skyphone://auth/done`）与友好结果页，Custom Tabs / 浏览器据此跳回 App；该内部深层链接不携带授权码或令牌。
4. **先关监听再兑换**：收到回调后先关闭 `ServerSocket`，再使用 `SessionRefresher.authHttpClient(proxy)`（遵循「设置 → 网络」中的 HTTP 代理）向令牌端点兑换凭据，避免浏览器在前台时触发 Android 后台网络/DNS 限制。
5. **手动粘贴兜底**：若 1455 端口被占用、浏览器/VPN 拦截回环或跳回，或浏览器期间应用进程被回收（待处理请求已加密持久化），用户可在账号页粘贴完整回调 URL（支持 `localhost` / `127.0.0.1`、`/auth/callback?...`、`?code=...&state=...` 或裸 `code=...&state=...`）。解析规则与桌面 `skyphone login --manual` 相同，仍严格校验 `state` 与 5 分钟有效期。

## 凭据存储与续期

- `net/TokenStore.kt` 通过 `TokenCipher` 抽象使用 AndroidKeyStore AES-GCM（256 位密钥、12 字节 IV、按命名空间绑定的 AAD）加密保存 `access_token`、`refresh_token`、`id_token`、`account_id`、`expires_at`、`plan_type` 与 `email`。`Credentials.toString()` 与异常信息均脱敏，绝不向日志输出令牌。
- 兼容既有应用目录内的 `auth.json` / `debug_auth.json`：无加密会话时仍可读取旧会话；新浏览器登录成功后写入加密存储并清理旧明文会话文件。
- `net/SessionRefresher.kt` 在会话启动、重连与 Fastest 资格预检前检查 60 秒过期余量，必要时用 `refresh_token` 自动续期，并防止并发切换账号时覆盖新账号。遇到 401 或 `invalid_grant` 标记账号失效并提示重新登录，不静默重试。
- 「退出登录」结束当前会话，清除加密凭据、待处理请求、旧 `auth.json` 以及 AndroidKeyStore 中的加密密钥（不会退出浏览器中的 ChatGPT 账号）。

## 发版门禁与真机验收

- v0.3.1 起，`scripts/release/android_login.py`、`publish.py`、`release.yml` 与 8 语言 README 已切换为浏览器 + 本机回环登录门禁：`android-login.sha256` 固定公开 `CLIENT_ID`、`http://localhost:1455/auth/callback` 与 `skyphone://auth` 的 SHA-256，静态核验 APK 中的 `ChatGptOAuth`、`LoopbackServer`、`TokenStore`（AndroidKeyStore）、`SignInService`（`specialUse`）与 `skyphone://auth`，并拒绝旧的 App-Link 注册变量与「当前版本尚未开放登录」禁用开关。
- 在真机上完成以下验收（勿使用模拟器结果替代）：
  1. 全新安装后从首页/账号页点击「使用 ChatGPT 登录」，确认 Custom Tabs 打开、授权后自动 302 跳回 App，账号页显示邮箱、套餐与有效期，不出现令牌。
  2. 拒绝授权、`state` 不匹配、1455 端口占用、手动粘贴完整 URL 与裸 `code=...&state=...`、5 分钟超时均有明确提示且不泄露凭据。
  3. 使用新登录凭据完成 Default 实时语音会话与实际操作；Pro Max 账号验证 Fastest 资格预检与会话。
  4. 会话中断网后恢复网络，确认自动重连；令牌过期后确认自动续期，令牌被撤销/401 时提示重新登录。
  5. 验证「切换账号」与「退出登录」（清除凭据与 Keystore 密钥，重启后保持未登录），以及已有有效 `auth.json` 升级不受影响。
