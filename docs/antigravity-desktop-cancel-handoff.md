# Antigravity 桌面任务停止接入交接

更新时间：2026-12-07（北京时间）。目标：在 Remodex 手机端停止由 Antigravity 桌面客户端启动的执行，同时保留现有手机发起任务的停止能力。

当前已发布 fix188（versionCode 205）。桌面会话目录、历史、置顶、最近使用和运行状态已经接入；**桌面取消接口尚未接通，Android 的无 turnId 停止路径也需要处理**。本次交接只整理现状和线索，没有对用户正在运行的任务发送取消请求。

## 直接接手的工作区

- 项目：`/data/projects/xdd/xdd-remodex`，主机 `xdd-linux`。不要根据旧演示页面里选中的 `xdd-server` 判断当前服务。
- 当前 HEAD：`66232db 维护：整理聊天、授权管理与 AGY 接入验证`。后续 AGY 接入和 fix186～fix188 修改仍在当前工作区，包含已修改及未跟踪文件；**仅检出 HEAD 会缺失这些实现**。先检查 Git 状态，保留现有工作，不做 reset/clean，不未经授权推送。
- 完整接入说明：[antigravity-integration.md](antigravity-integration.md)。本地开发 CLI：`.local/antigravity-poc/agy`，之前验证版本为 1.5.25；沿用已有登录，不需要重新索要 Google 密码或授权码。
- 根目录 `AGENTS.md`、用户提供的主机规范仍适用。诊断脚本用可审查的明文文件执行；`.local/` 不加入 Git。

## 已实现的停止链路

```text
手机停止按钮
  → CodexService.interruptTurnInternal
  → turn/interrupt {threadId, turnId}
  → bridge.js 按 AGY 会话 ID 路由
  → antigravity-runtime.js
      手机桥接持有 active 执行：所属 ACP client.session/cancel
      只有桌面 nativeStates=active：EXTERNAL_SESSION_RUNNING
```

| 位置 | 接手时重点阅读 |
| --- | --- |
| `android/app/src/main/kotlin/com/remodex/mobile/services/CodexServiceTurn.kt` | `interruptTurnInternal`（约 563 行）、`resolveInFlightTurnSnapshotForInterrupt`、`sendInterruptRpc`。当前强制寻找可取消 turnId，RPC 成功后直接调用 `noteTurnFinished`。 |
| `phodex-bridge/src/bridge.js` | `createAntigravityRuntime` 初始化（约 1158 行）、`shouldHandleRequest` 分流（约 1625 行）。继续复用同一个桥接服务。 |
| `phodex-bridge/src/antigravity-runtime.js` | `active`、`nativeStates`、`refreshThreadCatalog`；`handleRequest` 的 `turn/interrupt` 分支（约 431 行）；`runTurn` 和 `serial`。 |
| `phodex-bridge/src/antigravity-acp-client.js` | `cancel`（约 116 行）发送 ACP `session/cancel` 通知，并处理该 client 的待审批请求。 |
| `phodex-bridge/src/antigravity-native-catalog.js` | 现有桌面 owner 发现、loopback HTTP、鉴权、原生状态转换及错误处理。 |
| `android/app/src/main/kotlin/com/remodex/mobile/services/CodexServiceSidebar.kt`、`CodexServiceSync.kt` | 桌面 `notLoaded` 仅清除运行指示，不确认任务完成。 |
| `android/app/src/main/kotlin/com/remodex/mobile/data/IncomingEventRouter.kt` | `thread/status/changed`：active 进入运行状态，idle 清除运行状态。 |

行号仅供定位，以函数名为准。手机桥接持有的执行最终根据 ACP `session/prompt` 返回的 `stopReason` 转换为 interrupted/completed/failed；不能把发送取消通知当作已经收到终态。

身份必须按来源区分：

- CLI 会话手机 ID：`antigravity:<native UUID>`。
- 桌面会话手机 ID：`antigravity:desktop:<native UUID>`。
- 手机执行 turnId：`agy-turn:<UUID>`，是桥接生成的 ID，不能直接当作桌面原生 execution/invocation ID。
- `s.nativeId` 是原生会话 ID。不要按标题、项目简称或“当前最近一个会话”选择取消目标。

## 桌面本地接口的证据与待验证项

已验证的状态读取接口：

```http
POST http://127.0.0.1:<httpPort>/exa.language_server_pb.LanguageServerService/GetAllCascadeTrajectories
Content-Type: application/json
Connect-Protocol-Version: 1
X-Codeium-Csrf-Token: <从本机私有 owner 元数据读取>

{}
```

owner 元数据位于 `/root/.gemini/antigravity/daemon/ls_*.json`，包含 `pid`、`httpPort`、`httpsPort`、`lspPort`、`lsVersion`、`csrfToken`。CLI 默认数据目录为 `/root/.gemini/antigravity-cli/`。不要复制 token 到文档、源码、日志或手机响应；不要硬编码曾经使用过的 PID、端口或某个 `ls_*.json` 文件名。

状态响应包含 `trajectorySummaries[原生会话 UUID]`。已经实际读到 `CASCADE_RUN_STATUS_RUNNING` 和 `CASCADE_RUN_STATUS_IDLE`；使用时间来自 `lastUserInputTime`、`annotations.lastUserViewTime`。目录通过每 3 秒轮询更新。`status=idle` 只能证明当前不运行，不能单独证明是本次停止造成，或历史结果为 interrupted。

2026-12-07 对本机二进制 `/root/.antigravity-hub-server/bin/2.38.0-x64/language_server` 的只读字符串检查发现以下候选 RPC 路径：

```text
/exa.language_server_pb.LanguageServerService/CancelCascadeInvocation
/exa.language_server_pb.LanguageServerService/CancelCascadeSteps
/exa.language_server_pb.LanguageServerService/ForceStopCascadeTree
```

**以上只证明方法名存在，不证明请求 schema、正确调用对象、取消范围或返回语义。三个接口均未试调用。** 不要直接猜测 `{cascadeId: ...}` 等字段，也不要优先试可能影响整个执行树的 ForceStop 方法。

下一步优先检查客户端调用代码、protobuf 描述或在独立测试会话中观察桌面“停止”按钮的实际请求，确定方法、参数、执行标识和响应。若需要交互网页检查，使用 Ubuntu `:0` 上的既有可见浏览器及 CDP 9222，保留无关标签页。

## 接入时需要解决的四个问题

1. **确定真实执行 owner。** 现有 reader 将多个存活 owner 的目录合并，重复会话优先保留 active；输出仅有 sessions，不携带可供取消路由的 owner 引用。能读到会话不等于该进程持有它的执行权。取消前必须确认目标 owner 和当前执行身份，不能选元数据目录里的第一个文件，也不能向所有 owner 广播取消。凭据保留在服务端私有适配层。
2. **补齐无 turnId 的手机路径。** 桌面 active 通知没有桥接 turnId，现有 Android 预检查可能在发 RPC 前就报“尚未发布可取消 turn ID”或“No active turn”。为 AGY 设计明确的停止合同；如果以 threadId 取消，限定在支持该合同的 AGY 路径，保留 Codex 原有 turnId 和兼容重试逻辑。
3. **区分取消受理与停止确认。** 当前 Android 对 `turn/interrupt` 成功响应立即 `noteTurnFinished`。如果桌面 RPC 只是受理，需要修改客户端等待逻辑或让服务端在有界确认后才返回对应结果，不能单纯返回 `{}` 就让旋转指示消失。原生读取失败、未知状态和超时不得伪造 idle/interrupted。
4. **防止迟到停止影响新执行。** 核实原生接口能否绑定 invocation/执行代次。旧请求、重复点击、超时后的重试、owner 重启、任务自然结束并立刻启动下一轮都必须有明确处理。若协议只能按会话取消，应说明其竞态边界，不宣称已经保证按轮次取消；不要盲目自动重发有副作用请求。

建议新增可注入的桌面取消适配层，并在 `turn/interrupt` 中按执行所有权选择它或现有 ACP client。外部 active 时的 `turn/start`／模型设置拒绝分支先保留，只有确认桌面执行结束后再允许新提交。不要通过关闭语言服务器、退出桌面客户端或重启桥接来实现“停止”。

复用 `acpError` 和 `ai-session-rpc.js` 的 `diagnostic`：保留原始类型、cause、stack、suppressed、HTTP/RPC 码、操作阶段和目标标识；401/403、协议错误、网络失败、取消、超时及未知结果分别处理。`notSubmitted: true` 只能用于确认尚未提交的失败。取消请求可能已送达后超时，应记录结果未知。

## 测试和验收

现有测试入口：

- `phodex-bridge/test/antigravity-native-catalog.test.js`：loopback 鉴权、协议/HTTP/超时、敏感元数据脱敏。
- `phodex-bridge/test/antigravity-runtime.test.js`：手机 ACP 停止、审批收尾、失败原因和历史。
- `phodex-bridge/test/antigravity-sync.test.js`：当前明确断言桌面 active 停止返回 `EXTERNAL_SESSION_RUNNING`；实现后改成新合同并保留状态轮询、来源隔离回归。
- `phodex-bridge/test/xdd-bridge-integration.test.js`：手机 RPC 经桥接到正确来源；不能误发给 Codex。
- `android/app/src/test/kotlin/com/remodex/mobile/data/ThreadTurnSnapshotTest.kt`：快照语义；另补 AGY 无 turnId 停止、受理后仍在运行、失败与迟到响应的客户端回归。

至少覆盖：手机持有执行正常取消；桌面持有执行真实取消；无 turnId；同名会话及 CLI/桌面同 UUID 隔离；多个 owner；已结束/待审批/未知状态；重复点击；取消与下一轮启动竞争；owner 重启；401/403、连接中断、无效 JSON、超时和二次清理失败。除状态断言外，检查原因链、错误码、阶段和取消语义。

真实测试应使用独立测试会话和可停止的无副作用任务，核对电脑执行确实结束、手机状态随确认更新、历史和其他会话仍正常。不要把用户现有运行任务作为探测对象。最后从手机实际点击停止，不能只用 curl 或桥接 mock 代替端到端验收。

服务端测试需要隔离状态目录，并移除继承的线上文件服务端口：

```bash
cd /data/projects/xdd/xdd-remodex
env -u REMODEX_FILE_STREAM_PORT \
  REMODEX_DEVICE_STATE_DIR=/data/projects/xdd/xdd-remodex/.local/validation/agy-desktop-cancel/test-state \
  .local/toolchains/node/bin/node --test \
  phodex-bridge/test/antigravity-native-catalog.test.js \
  phodex-bridge/test/antigravity-runtime.test.js \
  phodex-bridge/test/antigravity-sync.test.js \
  phodex-bridge/test/bridge.test.js \
  phodex-bridge/test/xdd-bridge-integration.test.js
```

若需要组合诊断或测试，先写成 `.local/validation/agy-desktop-cancel/` 下的明文脚本再运行。假 ACP 测试需注入 `readNativeCatalog: async () => null` 或专用 fake，避免意外读到本机真实 owner。

Android 使用 `scripts/build-android.sh`；发布构建命令沿用：

```bash
env -u REMODEX_FILE_STREAM_PORT \
  REMODEX_TEST_NODE=/data/projects/xdd/xdd-remodex/.local/toolchains/node/bin/node \
  make android-release
```

Android 不增加共享锁、build-limited 或额外资源限制。修改 Compose 控件时使用项目 `remodex-m3e` 技能。原生 QA 设备 `127.0.0.1:5560` 是共享 redroid，不保证空闲；上轮出现其他任务抢占和 UiAutomation 冲突，不要关闭其他应用或操作它们的权限提示。

## 线上部署与已有验证记录

当前桥接服务 `remodex-test-bridge.service` 使用独立快照：

```text
.local/deployments/xdd-remodex-server-fix188-agy-groups-20261207
/etc/systemd/system/remodex-test-bridge.service.d/zzzzzzz-local-agy-groups-20261207.conf
```

**修改工作区源码不会自动替换线上快照。** 使用 `scripts/remodexctl` 管理服务；下一版创建新的快照和独立覆盖文件，保留可回滚入口及现有 `REMODEX_AGY_BIN`、`REMODEX_AGY_HIDDEN_THREADS` 配置。隐藏列表仅排除之前明确的 3 个自建验证会话，不删除原生记录，不扩大成所有 CLI 会话。不要回滚或覆盖新生成的登录和配对数据。

可参考 `.local/validation/fix188-agy-groups/`：

- `stage-bridge.py`、`deploy-bridge.py`、`rollback-bridge.sh`：上一版部署示例。新部署须改目标目录和覆盖文件名，不能原样重跑；该 rollback 会回到 fix188 之前的版本，不是下一版的现成回滚脚本。
- `verify-deployed.py`、`verify-deployed.js`：用服务环境及私有状态副本核验，不操作用户实际置顶。
- `live-catalog-check.json`、`deployed-verification.json`：4 条真实桌面会话、使用时间与运行状态快照；运行数量会变化，不应硬编码。
- `server-final-targeted.log`：133 项通过。完整 Bridge 回归 1080 项中 1069 通过、9 跳过、2 项旧 rollout 时序断言失败，随后两项单独复测通过；原始记录和 `rollout-isolated.log` 均保留。
- `release-final.log`、`test-counts.json`、`publish.json`、`served-update-check.json`：1146 项 Android Release 测试零失败零跳过，发布 lint、签名打包及三个更新入口完整 APK 哈希校验通过；未把完整 lint 宣称为通过。
- `light-*.png`、`dark-*.png`、`large-*.png`：真实 SidebarScreen 的隔离 QA 数据截图。未完成实体手机停止、完整置顶手势、TalkBack 或 Release 流式滚动验收。

另有 `.local/validation/agy-desktop-cancel-handoff/inspect-methods.sh`，本次只读扫描上述候选取消方法名。早期 `.local/validation/agy-home-live/` 的脚本中存在已过期的硬编码端口，不能直接照抄调用。

下一版本号应先核对 `.local/artifacts/downloads/update.json`。交接时最新为 fix188／205，若无人另行发布，下一版可用 fix189／206。发布使用 `scripts/publish-android.sh --publish`，保留版本递增、签名与测试校验，不自动覆盖安装用户手机。

## 可复制到下一会话的任务说明

> 请先阅读 `/data/projects/xdd/xdd-remodex/docs/antigravity-desktop-cancel-handoff.md` 和当前 Git 工作区。继续实现手机停止 Antigravity 桌面发起任务：确认真实 owner、取消 RPC schema 和执行身份；补齐 Android 无 turnId 路径及受理/停止确认语义；保留手机 ACP 停止、Codex、配对、额度和现有历史功能。先使用独立测试会话验证，不停止用户正在运行的会话，不用杀进程代替取消。完成错误与竞态回归、真实手机点击验收，再按现有流程更新服务和 APK。
