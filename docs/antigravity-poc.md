# Antigravity ACP 最小接入验证

本文记录最初的独立、显式启动实验入口。后续首版 Bridge／Android 开发见 [集成说明](antigravity-integration.md)，原探针仍可独立运行，不会重启现有服务。
只验证官方 `agy acp`，不读取、搬运或转换桌面客户端 Token，不调用私有模型接口。

## 本次真实验证（2026-12-07）

- 从 Google 官方 CLI 安装脚本指向的 manifest 下载 Linux x64 CLI 1.5.25，SHA512 与官方 manifest 一致。
- `agy --version` 和 `agy acp --help` 成功。`agy` 是官方 Antigravity CLI 的可执行命令名。
- ACP `initialize` 成功，协商协议版本 1，agentInfo 为 Antigravity ACP Server 1.5.25。
- 握手声明 `loadSession`、session list/resume/close/fork/additionalDirectories，以及图片输入和嵌入上下文能力；不支持音频输入。
- 按用户指定使用可见浏览器中的 dong xu 账号完成官方 OAuth，并将授权码交回 `agy acp --login`；CLI 返回登录成功。授权码未写入报告，临时传递文件已删除。
- `session/list`、`session/new` 成功。首次 CLI 列表为空，创建测试会话后新进程可以列出该会话。
- 首次真实提示返回 `REMODEX_ACP_OK`，终止原因 `end_turn`。
- 退出 ACP 进程，再启动新进程执行 `session/load`，收到历史重放；追问上一轮标记时准确返回 `REMODEX_74219`，确认上下文保留。
- `session/resume` 成功，不重放旧消息；会话支持继续工具调用。
- 实测命令与文件写入分别产生 `session/request_permission`。检查请求内容后通过适配器选择本次 `allow`，工具状态从 pending 变为 in_progress/completed。没有启用跳过审批。
- 命令 `printf` 输出 `REMODEX_TOOL_OK`，退出码为 0；文件只写入测试目录 `approval-probe.txt`，实读内容为 `REMODEX_FILE_OK`，并收到文件 diff。
- 请求长回复后约 1 秒发送 `session/cancel`，同一 prompt 的响应明确返回 `stopReason: cancelled`。
- `session/set_config_option` 将思考等级设为 low 成功；切换模型到返回列表中的 `gemini-4-hydrogen`，收到配置确认并成功生成 `REMODEX_MODEL_OK`，随后恢复该测试会话的模型选择到 `gemini-4-neon`。
- 返回的模型目录含 Gemini 和 Claude 条目；本次只实际调用了 Gemini，不据模型目录推断 Claude 已验证可用。
- 本机发现 `.antigravity-hub-server` 远端服务组件及 `.gemini/antigravity` 会话数据；初始 PATH 没有 `agy`。

**此阶段结论：独立新建的 ACP 聊天核心链路可行。** 桌面已有会话未自动出现在首次 CLI 列表中；跨桌面会话接续、分叉、图片、长历史分页、手机断线重连和并发操作尚未验证。握手中的能力声明不等于这些功能已实测成功。

原始私有证据保存在 `.local/antigravity-poc/`：`probe-authenticated-1.jsonl`、`probe-authenticated-load.jsonl`、`live-extra.jsonl`、`live-model.jsonl`。`live-extra.js` 和 `live-model.js` 是本次明文实测脚本，包含本机测试路径及会话绑定，只作本次证据保留；可复用入口在下文。

### 登录前失败记录

最初 `session/list` 和 `session/new` 返回 RPC `-32000 Authentication required`；补充当前 root 桌面的 D-Bus、XDG runtime 和 DISPLAY 后仍失败，普通 CLI print 入口也要求登录。官方文档描述了本机 App/CLI 共享登录，本机原有界面登录未自动复用的原因仍未证实。此次通过用户授权的官方登录流程解决，不代表原有界面未登录或官方不支持共享登录。

官方依据：

- <https://antigravity.google/docs/cli/acp/>
- <https://antigravity.google/docs/ide/extensions/acp/>
- <https://antigravity.google/docs/install/?tab=cli>
- <https://agentclientprotocol.com/protocol/v1/initialization>

## 代码入口

- `phodex-bridge/src/acp-stdio-client.js`：子进程 stdio JSON-RPC，帧大小限制、超时、原始错误及退出诊断。
- `phodex-bridge/src/antigravity-poc-runtime.js`：握手、创建、列表、加载、恢复、文本提示、停止与审批回调。
- `phodex-bridge/bin/remodex-antigravity-poc.js`：命令行探针，可保存私有 JSONL 证据。
- `phodex-bridge/test/antigravity-poc.test.js`：真实子进程夹具测试，不连接 Google、不消耗模型额度。

实验适配器保留 ACP 原始事件，不伪装为 Codex 的 turn/item 事件。正式接入还需稳定消息标识、历史分页、运行时隔离及 Android 能力控制。
未声明文件或终端客户端能力；未知反向请求返回 method-not-found。CLI 没有审批界面，遇到审批明确返回 cancelled；适配器提供 `permission` 事件与 `answerPermission` 方法，供未来 UI 显式选择服务端提供的 optionId。

## 在本机继续验证

当前测试二进制位于私有目录：

```bash
/data/projects/xdd/xdd-remodex/.local/antigravity-poc/agy --version
```

本次官方登录已成功，无需重复登录。其他环境若 CLI 无法使用现有登录，在用户终端完成官方登录（授权码只输入该终端）：

```bash
/data/projects/xdd/xdd-remodex/.local/antigravity-poc/agy acp --login
```

使用已安装的其他官方 CLI 时，可替换下面的 `--bin`，无需修改系统 PATH。
以下命令从仓库根目录运行，工作目录必须已存在；报告使用独占创建，重复验证需换一个文件名：

```bash
node phodex-bridge/bin/remodex-antigravity-poc.js \
  --bin /data/projects/xdd/xdd-remodex/.local/antigravity-poc/agy \
  --cwd /data/projects/xdd/xdd-remodex/.local/antigravity-poc/workspace \
  --list \
  --prompt 'Do not run tools or read files. Reply exactly REMODEX_ACP_OK.' \
  --output /data/projects/xdd/xdd-remodex/.local/antigravity-poc/probe-authenticated.jsonl
```

握手和列表为只读探测；提供 `--prompt` 会创建新会话并调用模型。也可用 `--load SESSION_ID` 重放已有会话或 `--resume SESSION_ID` 无重放恢复，再配合 `--prompt` 继续。首次只选择本次实验创建的会话，不在活跃桌面会话上直接测试并发写入。

`--cancel-after-ms 1000` 在开始发送 1 秒后请求停止；只有运行时返回终止结果才能证明它已停止，不能把发出取消通知当作停止成功。
默认单次请求超时为 90 秒，`--timeout` 可修改。超时保留“结果未知”，不重试发送；PoC 请求取消并在退出时收尾自己的子进程。

## 诊断与测试

错误保留 JSON-RPC 原始码、data、cause、堆栈、请求阶段、请求 ID，以及子进程退出码、signal 和有界 stderr。
不按 `-32000` 一概判断为登录错误，正文和原始 data 均保留。调用方取消保持 AbortError；CLI 退出码为 130，其他失败为 1。
报告权限 0600，事件日志上限约 8 MiB，stderr 尾部上限 64 KiB；截断显式标注。报告可能含消息内容、目录和会话身份，仅保存于 `.local/` 或用户指定的受保护目录，不提交 Git。

```bash
node --test phodex-bridge/test/antigravity-poc.test.js
```

夹具覆盖：拆包中文流、列表/加载/恢复、RPC 原因链、默认拒绝审批、审批选项及迟到回复、取消、超时不重试、非法 JSON/截断帧/超大帧、进程异常退出与缺失可执行文件、未声明能力。
这些通过仅证明适配代码在夹具协议下正确，不能代替官方运行时端到端验收。

后续验收重点：桌面既有会话只读加载与归属核对 → 历史分页与稳定消息标识 → 断线重连和并发隔离 → Android 集成。原有 Codex 服务和配对状态未改动。
