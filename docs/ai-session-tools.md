# AI 独立会话工具

本入口是 Remodex 提供的可选 stdio MCP 服务，随服务端包发布；没有新增监听端口或常驻 systemd 服务。客户端按需启动它，本机连接指定 Codex Unix 控制套接字，远端通过已配置且校验主机密钥的 SSH 启动同一个程序。Linux/macOS 使用相同 Node 代码，要求 Node 20+、已运行的 Codex app-server 和可访问的现有项目目录。

它不修改 Codex 内置 `mcp__codex_tui` 的工具定义。两者可以共存；需要主机/项目约束时使用 `remodex_sessions` 命名空间。未注册 MCP、客户端禁用了该 MCP 或旧会话尚未重新加载工具时，代码存在不代表当前 AI 已能调用。

## 接口合同

| 工具 | 行为 |
| --- | --- |
| `list_hosts` | 实时读取授权服务目录，逐项探测连接，返回真实主机身份、显示名称、在线状态和 `current` 标记。`activeHostId` 只接受客户端明确选择；未提供时返回未知，不把第一个服务或本机当作当前服务。多个候选无当前选择时返回 `selectionRequired=true`。 |
| `list_projects` | 合并各主机原生 `project/list` 与分页 `thread/list` 的工作目录，返回 `projectId/nativeProjectId/source/name/hostId/hostName/systemHostname/cwd/isGitRepository`。列表只读，按真实路径去重；未登记目录使用主机绑定的 `directory:` ID，不冒充原生 ID。多根项目每个根一行，项目 ID 相同。离线主机仍在 `hosts` 中并带具体错误；不可访问的目录保留在列表中，`available=false`。 |
| `create_thread` | 指定 `hostId/projectId/title/prompt/requestId`，可选项目内 `cwd`。原生 `thread/start` 空白新建，再设置标题和 `turn/start`。不会分叉、创建目录、创建 worktree、初始化 Git 或回落到 projectless。 |
| `fork_thread` | 必须明确 `confirmInheritHistory=true`、`sourceThreadId`，仅同主机同项目分叉。可选 `prompt`，不传则不执行新任务。跨主机/项目分叉明确拒绝。 |
| `send_message_to_thread` | 向指定主机的已有空闲会话发送后续任务。运行中拒绝，不自动终止/排队，不擅自改模型。 |
| `get_operation_status` | 用 `hostId/requestId` 查询持久创建或发送回执，包括部分创建、失败阶段、会话 ID 和当前任务状态。 |
| `get_thread_status` | 原生只读状态及最新轮次，可区分未启动、运行、完成、停止、失败、未知，并保留原始失败详情。 |
| `stop_thread` | 对查询到的精确当前 turn 调用 `turn/interrupt`；可提供 `turnId` 防止停错轮次。返回 `stop_requested` 后查询确认，不删除/回退/归档任何文件或会话。 |

全部工具始终一同出现在 `tools/list`，主机断连不会让它们消失。明确区分 `HOST_NOT_CONFIGURED`、`HOST_ID_MISMATCH`、`HOST_DISCONNECTED`、`CLIENT_UNSUPPORTED`、`PERMISSION_DENIED`、`MODEL_CONTEXT_REQUIRED` 与原生拒绝等。保留原始异常类型、消息、RPC 错误码、阶段、堆栈、cause/suppressed；未知 SSH 拒绝保留退出码和有界 stderr，不从泛化错误猜测账号过期或权限原因。

## 主机与项目配置

服务选择顺序为 `list_hosts` → 选择 `hostId` → `list_projects(hostId)` → 创建。当前目录载体是客户端侧 JSON 配置：`hosts` 表示明确授权的连接，`activeHostId` 表示客户端当前选择，`contextHostId` 仅定位模型上下文。每次工具调用重新读取目录；新增、移除或更换连接不需要重载 MCP，已开始的操作仍绑定原连接。显示名与系统主机名不必相同。

Android fix179 起通过已认证的加密连接同步配对设备 ID、名称/别名、当前选择和当前会话。连接、会话或列表变化时同步，连接保持期间每 20 秒续期；切换服务主动清除旧桥接选择，突然断网最多 65 秒后过期。`selectionUpdatedAt` 是桥接接收时间；过期返回 `PHONE_SELECTION_UNAVAILABLE`，不伪装为当前在线。桥接只绑定此刻已认证的手机连接，新手机握手清空旧选择，不合并不同手机的当前选择。没有接入 Codex Desktop 私有主机目录。

在当前主机的 MCP 配置加入：

```json
"phoneCatalog": {
  "file": "/absolute/remodex-state/ai-service-catalog.json",
  "localHostId": "本机配置 hosts 中的 ID"
}
```

文件在桥接的 `REMODEX_DEVICE_STATE_DIR` 下，未配置时为 `~/.remodex/ai-service-catalog.json`。`localHostId` 必须对应 `transport: local`，且 worker 的 Codex endpoint 必须与桥接相同。MCP 每次调用读取手机快照，不需要为每个设备切换重启 Codex。

**发现不等于授予跨主机执行权限。** 已配对设备都会列出；远端 worker 配置上 `bridgeDeviceId`（手机配对设备的稳定 ID）后，按身份关联对应 SSH 通路。没有执行通路的设备使用 `paired:<deviceId>` ID，并返回 `HOST_ROUTE_REQUIRED`，不会尝试本机、猜测 SSH 密码或输出配对密钥。手机不会把私钥、relay session、地址或可执行命令同步到目录；命令路径、项目边界仍只来自本机管理员配置。明确配置的 SSH 服务也保留在列表中，即使不在手机配对列表。

1. 在实际执行开发的主机上安装本服务端依赖（`cd phodex-bridge && npm ci --ignore-scripts`）。复制 `ops/ai-sessions.host.example.json` 到该用户的私有配置目录；配置该主机的稳定 ID、Codex socket、允许的项目根和私有状态目录。主机 ID 是显式配置的逻辑 ID，结果同时返回系统主机名以便核对。
2. `allowedRoots` 必须是已存在目录，路径经过 realpath 检查，软链接不得越界。创建前、发送前再次检查；不可用时原样返回失败，不创建替代目录。不要填不存在的备用根。
3. 已登记项目沿用原生 ID；会话工作目录使用稳定 `directory:` ID，`nativeProjectId=null/source=session_directory`。读取列表不会批量登记项目；明确创建时才为选定目录登记并使用返回的原生 ID。目录必须仍在当前服务的项目/会话元数据中，且通过已有 `allowedRoots` 和实际可访问性检查。已有目录尚无会话、也未登记时，可在对应主机显式登记（不创建文件、不启动开发任务）：

```bash
node /data/projects/xdd/xdd-remodex/phodex-bridge/bin/remodex-ai-tools.js \
  --register-project /home/user/.config/remodex/ai-sessions.host.json \
  MyWidget /data/projects/xdd/mywidget/mywidget-android
```

注册复用已有同根项目，并使用稳定原生幂等键避免重复。然后重新调用 `list_projects` 获取项目 ID。列表不扫描整盘、不读取会话正文，也不从 Git 仓库名猜项目。临时 Quick Chat、用户主目录与文件系统根目录不作为自动发现的项目；显式登记的根仍保留。分页失败或达到每类 10000 个会话上限会返回 `complete=false/discoveryErrors`，保留真实阶段、错误码和原因链。

4. 在 AI 客户端所在电脑复制 `ops/ai-sessions.client.example.json`。SSH 使用已有 `~/.ssh/config` 中的主机名，也可设置绝对 `sshConfig` 路径；端口、用户和密钥由 SSH 配置管理，不写进工具参数。`nodePath/remoteScript/hostConfig` 是远端绝对路径。远端 host 配置的 ID 必须等于客户端选定 ID，不匹配立即拒绝。
5. 如果 MCP 就运行在目标服务器，用本机传输：

```json
{
  "contextHostId": "xdd-server",
  "hosts": [{
    "id": "xdd-server",
    "transport": "local",
    "hostConfig": "/home/user/.config/remodex/ai-sessions.host.json"
  }]
}
```

`contextHostId` 只用于定位调用者会话的模型。只有客户端确实提供 `CODEX_THREAD_ID` 时才能自动读取；否则 AI 必须显式传 `sourceHostId/sourceThreadId`。该读取只用 `thread/read(includeTurns=false)` 的模型、供应商和推理强度，不读入聊天历史。不知道当前模型就报错，不采用服务端默认模型替代。用户明确指定 `model` 时才使用覆盖值。

## 注册给 Codex

先验证对应主机关系和路径，再在需要使用工具的客户端配置：

```toml
[mcp_servers.remodex_sessions]
command = "/absolute/path/to/node"
args = ["/absolute/path/to/phodex-bridge/bin/remodex-ai-tools.js", "--config", "/absolute/path/to/ai-sessions.client.json"]
startup_timeout_sec = 15
tool_timeout_sec = 120
```

按客户端支持方式重新加载 MCP 或重新打开会话。验收时必须在**实际客户端的工具列表**看到上述八个工具，再做操作，不能只以配置文件存在为成功。MCP 未启动时客户端仍可能隐藏其工具，这是宿主客户端的行为，本服务无法修改；检查客户端启动诊断。服务已连接而目标机器离线时，本服务保证工具不消失。

## 创建示例

先 `list_projects`，核对 `xdd-server` 上返回的是 `/data/projects/xdd/mywidget/mywidget-android`，然后：

```json
{
  "hostId": "xdd-server",
  "projectId": "list_projects 返回的 ID（含 directory: ID）",
  "cwd": "/data/projects/xdd/mywidget/mywidget-android",
  "title": "用户明确要求的新任务标题",
  "prompt": "只填写本次开发说明，不粘贴当前会话历史",
  "sourceHostId": "调用者会话所在主机",
  "sourceThreadId": "调用者会话 ID，仅用于继承当前模型",
  "requestId": "本次请求的 UUID"
}
```

返回实际 `hostId/systemHostname/cwd/model/threadId/turnId/started/state/entry`。`state=started` 表示收到原生轮次启动回执，**不代表开发任务完成**；查看 `threadStatus` 或继续查询。标题设置、位置验证、启动失败都会保留已创建的 threadId 并报告失败，不继续误投任务。

`entry.url` 是原生 `codex://threads/<id>`，`entry.openOnHostId` 指定它属于哪台主机。它是可点击的 Codex 入口，**不会自动替桌面端切换远程主机**，也不是 Android Remodex 的深链；需要先在支持该 URL 的 Codex 客户端选中对应主机。不要把本地客户端打开不了远端链接报告为会话创建失败，也不要伪造一个尚未支持的 Android 跳转地址。

## 幂等、异步边界与停止

创建调用等待 thread/start、标题设置和 turn/start 回执，不等待模型完成任务。发送前将操作阶段写入 `stateDir/operations`（目录 0700，文件 0600，原子替换与 fsync）。`requestId` 相同且参数相同只返回旧回执；内容不同则冲突。超时或断线后仍能 `get_operation_status` 查询，`outcome_unknown` 不等于成功或失败，不自动再次创建或发送。

若进程恰在原生创建成功、收到 ID 前崩溃，可能只有操作编号而没有会话 ID。原生 thread/start 没有可依赖的幂等键，本接口不会声称“绝不留下空会话”，也不会盲目重试。需要人工从目标主机列表核对。回执达到 2048 条时拒绝新增并要求归档已核对记录，避免无限增长；未解决的回执不能删除后当成新请求重试。

关闭 MCP/SSH 连接不会请求终止 Codex 开发任务；取消一条工具等待也不等于停止任务。明确停止使用 `stop_thread`，只停止对应当前轮次，原来的文件改动保留。审批、用户问答不由本工具自动批准或代答，需进入目标会话处理。

## 验证入口

```bash
node --test phodex-bridge/test/ai-sessions.test.js
REMODEX_NATIVE_CODEX=/absolute/path/to/codex \
  node --test phodex-bridge/test/ai-sessions-native.test.js
```

第二项使用独立 CODEX_HOME、独立守护进程和回环假模型服务，不读取真实授权、不执行真实开发任务。Linux 可额外设置 `REMODEX_NATIVE_SSHD=/usr/sbin/sshd` 验证专用回环 SSH（临时密钥和独立端口，测试结束清理）。跨机器网络、目标 Mac 和实际客户端工具重新加载需单独验收。

协议依据：[Codex App Server](https://developers.openai.com/codex/app-server/)、[MCP tools](https://modelcontextprotocol.io/specification/2025-11-25/server/tools)、[MCP stdio](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports)。以本机生成的 Codex schema 和真实调用结果为准。

## 本批验收记录（2026-11-30）

- 专项 12 项通过：空白新建、精确主机/目录/模型、目录拒绝、重复请求、未知启动结果、原始错误链、停止保留文件、显式分叉、离线发现，以及已收到启动回执但历史暂未就绪的状态。
- Codex 0.172.0 独立守护进程 + 回环假 Responses + MCP stdio 全链路通过；另经真实 SSH 传输（专用回环 sshd、临时密钥）重复通过。核对新会话没有源会话消息、模型相同、标题/项目正确、分叉只在显式请求时发生、工具进程重启不终止任务、停止不删除文件。未使用真实账号额度。
- `make test-server` 通过：桥接 1017 项通过、9 项跳过（包含默认不运行的原生验收），Python 62 项通过，中继 51 项通过。随后新增的启动过渡状态专项及最终原生 SSH 验收另跑通过。`npm pack --dry-run --ignore-scripts` 确认入口和四个源码模块进入包，未发布包。
- 本机 Codex 已注册 `remodex_sessions`，通过 `config/mcpServer/reload` 加载，当前会话实际发现七个工具并成功调用 `list_projects/get_thread_status`。配置仅绑定已核实的 `xdd-linux`；`xdd-server` 尚未映射，实际调用得到 `HOST_NOT_CONFIGURED`，没有回落本机。
- 本机原生项目表目前只有 Remodex；示例中的 MyWidget 尚未在生产注册，须先确认目标主机。没有在真实项目创建任务，没有重启桥接/Codex，没有改 APK 或发布 GitHub。实体远端机器、macOS 和跨主机深链点击未验收。诊断及私有配置备份位于 `.local/validation/ai-sessions/`，不进入 Git。

后续服务选择调整：新增 `list_hosts`，当前八个工具已由 Codex 重新加载且实际调用成功。专项增至 14 项并通过，真实 Codex + SSH 验收再次通过。覆盖多服务选择、离线保留、当前服务缺失、目录热读取和执行中连接不被新选择替换。本机实际返回一个已配置服务，`currentHostId=null/selectionSource=not-provided`，如实表示客户端尚未传入当前选择；没有把本机伪装成手机当前服务。这是 fix179 前的验收结论；fix179 的手机目录同步见上文及下方记录。


### fix179：手机服务目录接入

- 手机会话、配对列表和连接状态驱动同步，补充 20 秒续期；请求绑定连接代次和目标设备，取消继续传播，超时保留阶段和原始异常。旧桥接不支持时保留明确失败，不影响聊天。
- 同步走现有加密 RPC，无新端口、常驻服务或配对密钥外传。本机 MCP 配置明确绑定目录；远端仍要求授权执行通路，离线/缺失通路都有独立错误。
- 新增目录与桥接入口测试：身份匹配、凭据不外传、错误阶段、当前选择过期、连接重置、无通路不可误执行；Android 测试核对 payload 无密钥/会话 bearer。


### 项目目录漏项修复（2026-11-30）

fix179 首版只读取原生项目登记表，本机登记表只有 Remodex，而手机项目分组来自会话 cwd。现将原生登记与未归档/归档会话目录合并去重。查询不创建项目，不启动任务，不扩大执行目录权限。`create_thread` 使用目录 ID 时先登记所选根，然后使用真实原生 ID 空白新建；结果同时保留 requestedProjectId 与 projectId。登记失败不会改投其他目录，原生错误保留在操作回执中。曾返回的目录 ID 在该目录后来登记后仍可解析，不会突然失效。
