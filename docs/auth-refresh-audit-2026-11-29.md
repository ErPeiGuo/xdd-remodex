# 授权刷新审计（2026-11-29）

## 已证实的问题

- 原先的 `last-remodex-run.json` 和每个账号的 Codex stderr 文件覆盖写入，不能证明缺失日期是否执行过刷新。
- JS 调度器在随后的 waiting 检查中会把 `failedProfiles` 写为空数组。Python 跳过当天已尝试账号时也可能覆盖此前失败结果。
- 手动刷新成功原先没有与自动刷新一样更新 `last_success`。
- 手机只在账号详情展示维护状态，没有跨页面的未读提醒。

本批修复上述记录及提醒问题，增加按操作和日期保存的诊断，保留请求、核验、落盘、异常原因链及次生故障。没有改变北京时间 04:00 后补执行、闲置账号每天最多一次自动尝试的规则。正在使用的账号仍优先由 Codex 自行更新；桥接同步较新凭据，临近过期时才通过当前运行实例做受限补刷新。

## 用户个案的证据边界

2 号的现存凭据记录最后刷新于 11 月 24 日；11 月 29 日 04:00 的保留诊断显示刷新 HTTP 401、没有核验到新凭据。当天稍后的额度查询成功不代表 refresh token 可用。缺失的 25—28 日逐次日志无法还原，不能断言每天都尝试过，也不能断言从未刷新成功。当前没有证据证明那次请求成功生成了新凭据、却被本项目丢弃。

## 官方实现与规范核对

- [Codex 0.172.0 account processor](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/app-server/src/request_processors/account_processor.rs)：`get_auth_status_response` 调用刷新后仍可返回已有授权信息；成功 RPC 不是刷新成功证据。
- [Codex 0.172.0 auth manager](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/login/src/auth/manager.rs)：区分 refresh token expired / reused / invalidated；错误日志可以只有 HTTP 状态，不能从 401 猜具体原因。
- [OAuth 2.0 Security BCP，4.14.2](https://www.rfc-editor.org/rfc/rfc9700.html#section-4.14.2)：刷新令牌轮换及重放检测可能使旧令牌失效。因此不能为了排障对真实旧凭据连续重试，也不能混用不同版本的 access / refresh token。这不是对用户账号失效原因的判定。

## 验证方式

服务端测试使用临时目录及合成凭据，覆盖成功核验并原子保存、HTTP/RPC 拒绝、存储失败及私有恢复文件、异常因果链、日调度、进程中断、日志保留、旧故障迁移。另用本机已安装 Codex 0.172.0 连接仅回环的合成 OAuth 服务，验证成功、明确拒绝、调度成功/失败及同日不重复；不调用真实账号刷新。

本机验证产物在 `.local/validation/auth-refresh-audit/`，不纳入公开仓库。审计完成时未部署；后续发布结果见下文。历史缺口不能通过新增日志补回。

本批服务端全量 Node 测试 991 项通过、8 项跳过，Python 授权测试 62 项通过；新增的桥接路由测试也通过。Android 1093 项 Release 单测及 lintVitalRelease 通过。首次检查有一个既有 `AppUpdateDownloadTest.cancelDuringReadStopsRequestAndCleansBeforeCompletion` 的 IOException 失败，重跑通过，首次失败日志保留，未修改该下载模块。

故障注入另外区分了“新凭据没有保存”和“新凭据已保存、后续状态记录失败”。后者仍保留错误并提醒，但明确显示凭据已保存，避免误导用户重复轮换。

Android 15 专用测试包验证全局提醒的稍后处理、重新进入、详情、明确已读、进程重启及新增失败，覆盖浅色、深色 150% 字号。首次快速返回前台测试发现仅监听 ON_START 不足，已改为 ON_RESUME／ON_PAUSE 并通过同一场景。测试仅发起只读历史请求，不刷新凭据。实体手机、自选色及 TalkBack 尚未实测。

## fix178 本机发布

用户授权后，2026-11-29 发布 `0.1.7-ws-fix178`（versionCode 195）到本机 App 内更新，APK 为 8,454,389 字节。发布构建的 1093 项单测及 lintVitalRelease 通过，签名与旧版本一致；10004 `/updates/` 和兼容 19093 下载入口的实际内容、SHA-256 均核对通过。

本机桥接已切到独立 fix178 部署目录并重启，原 Codex PID 及启动时间未变，同一手机完成 trusted_reconnect。现有 2、3 号故障已保存为 legacy 历史，调度 waiting 检查仍保留失败标记。没有额外轮换真实凭据，也没有覆盖安装手机或推送 GitHub。部署检查和仅回滚程序的脚本保存在 `.local/validation/fix178-release/`；回滚不得恢复旧授权文件。
