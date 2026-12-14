# Agent Instructions & Guidelines

本文档为 AI Agent 在本项目中协同开发时的指导准则与执行规范。

## 1. Git 提交规范 (Commit Message Conventions)

所有代码提交必须严格遵循以下格式规范：

### 格式要求
```text
<gitemoji> <中文描述>
```
例如：
- `✨ 启动页与徽标支持全息流动 Loading 动效`
- `🐛 修复长会话流式回复重复显示`
- `💄 优化状态胶囊悬浮阴影与毛玻璃模糊度`
- `⚡ 降低启动加载面板重绘频率以减少 CPU 开销`
- `♻️ 重构多会话隔离事件分发逻辑`

### 常用 Gitmoji 对照
| Gitmoji | 适用场景 |
| :--- | :--- |
| ✨ `:sparkles:` | 新增功能 (Feature) |
| 🐛 `:bug:` | 修复缺陷 (Bug Fix) |
| 💄 `:lipstick:` | 更新 UI 样式与视觉效果 (Style / UI) |
| ♻️ `:recycle:` | 代码重构 (Refactoring) |
| ⚡ `:zap:` | 性能优化 (Performance) |
| 📝 `:memo:` | 文档新增或更新 (Documentation) |
| 🔧 `:wrench:` | 构建工具或配置文件调整 (Configuration) |
| 🧪 `:test_tube:` | 增加或修改测试用例 (Testing) |
| 🚀 `:rocket:` | 部署或发布版本 (Release) |

---

## 2. 跨端一致性与架构守则
- **双端同步**：任何涉及 Webview / 启动层的变动，必须同时考量 VS Code 插件与 IntelliJ IDEA 插件（JCEF/Swing）的一致性与兼容性。
- **性能守则**：启动加载阶段避免重型 JS 阻塞，首帧尽量使用 CSS/SVG 原生硬件加速实现；Java 端 Swing Timer 确保在 `removeNotify` 时妥善销毁防泄漏。

### 数据流与状态归属
- **派生值不落 store**：能从事实（`messages`、`transcript`、`recordDoc`）算出的 UI 输出，不在 effect 里写回 tab/store；切 tab 时按新 active tab 重算（例如 `filteredFileChanges`）。
- **effect 不写 store 快照**：tab 的切换边界状态由 `saveCurrentTabSnapshot` / `selectTab` 复制；渲染期 effect 只镜像稳定的用户选择标量（model、mode、effort、usage），不得依赖每次渲染新建的数组或对象。
- **稳定快照契约**：store 的读取方法（`getSnapshot`、`localMessages`、`errorMessages`、投影 adapter）在内容不变时必须返回同一引用，供 React memo 与下游缓存使用；不要在 provider 里做投影缓存，缓存属于 owner/adapter 层。

### 问题归因与修复方式（强制）
- **先归因，再动手**：修复前必须明确这是流程问题还是架构问题。流程问题改流程（状态机、入口收敛）；架构问题改所有者与边界（谁拥有事实、谁只能读取）。禁止在错误的逻辑上叠加条件判断。
- **禁止身份标记式补丁**：不得通过“记住哪个对象是共享实例”“判断某个字段是不是 bootstrap/旧对象”来区分身份。身份必须由所有者给出，传输层不得持有可变的身份副本。
- **单一所有者**：一条事实只能有一个写者。tab 身份、`sessionId`、`epoch`、`revision`、ledger 内容都必须有明确的唯一所有者；其他层只能读取快照或接收参数。
- **发布只接受一个身份对象**：发布 transcript/消息帧时，地址（tab）、会话（session）、版本（epoch/revision）、内容（ledger）必须来自同一个不可变快照（如 `TabStreamRef`），禁止分别从多个字段或运行时全局状态取值。
- **共享基础设施不得承载 per-tab 事实**：window 级对象只能服务“尚无 tab 的窗口级通知”；一旦存在 tab，就必须使用该 tab 自己的数据平面，禁止把 window 对象改名后继续复用。
- **禁止用兜底掩盖身份错位**：全量替换（`transcript.open`）只允许在视图无文档或响应显式请求时发生；不得用“切回就重新请求”“收到空帧就忽略”这类策略替代身份修复。
- **请求只有一个入口**：`transcript.request` 只能由 `transcriptSync` 的 `ensureTranscript` / `refreshTranscript` 发出（两端 webview 各有一个，且有 grep 守卫测试）。新增“需要文档”的场景必须调用该入口，不得自行 `sendTabCommand('transcript.request')`。
- **请求与响应按 id 配对**：`transcript.request` 必须带 `requestId`，宿主在 `transcript.open` 中回带同一个 id；视图只接受匹配在途请求的全量副本，且同 incarnation 下拒绝 revision 倒退。
- **方案一致性**：实施必须与已确认的技术方案一致。不得以“改动小、风险低”为由替换为守卫式补丁；如果确实需要缩小范围，先说明并取得确认。

### 引擎模式与协议
- **引擎模式只认能力证据**：`/api/info` 返回 200 JSON 不等于 v2；没有 `apiVersion`/可解析 `version` 时不得默认 v2，应继续探测或返回 `unknown`。
- **跨端同源协议必须同步改**：`transcriptDoc`、`transcriptCallbacks`、`engine-probe` 为两端共享代码/包，任何协议语义变更必须同时修改 IDEA 与 VS Code，并补对应回归测试。


### 会话事实与撤回终态
- **会话事实只由宿主收敛**：撤回、删除、截断等消息事实由宿主账本（IDEA `TranscriptLog` / VS Code `transcriptLog`）维护并发布 `transcript.stage`；webview 只消费 `transcript.open/stage/pull` 投影，不得在本地裁剪 `recordDoc` 或维护第二份消息列表来“猜”服务端终态。
- **发送边界同步顺序**：发送新 prompt 前，宿主按服务端确定的 revert boundary 依次执行：保存 `boundaryId` → 裁 `SessionState.messages` → `TranscriptLog.trimFrom(boundaryId)` → `requestTranscriptPublish()` → 清 `revertState` 并通知 webview。顺序不得颠倒，确保 `transcript.stage` 的 `drop` 由宿主事实驱动。
- **清理旧事实先于写入新事实**：`recordPendingUserMessage` / `beginPendingUserMessage` 必须在 revert 裁剪完成后才写当前 prompt；当前 prompt 不属于旧 turn，不能靠 `trimFrom` 识别或保留 pending。
- **webview 只清 UI 边界**：`consumeRevertBoundary` 只清 `revertBoundaryId` 和 tab 的 UI 状态，不裁剪消息；占位条与旧卡片是否消失，由宿主 `transcript.stage` 的 `drop` 驱动。
- **v1/v2 一致**：v1 的 prompt 自动 cleanup 与 v2 的 `/revert/commit` 必须走同一宿主同步路径；不得只在某一协议或某一端修复。
- **失败兜底**：ledger 找不到 boundary 时 no-op，由权威 `message.removed` / 全量 `transcript.open` 纠正；不允许用 UI 猜测补齐。
- **双份事实收敛**：`SessionState.messages` 与 `TranscriptLog` 不得长期各维护一套会话事实；新增消息路径必须同步两者，后续应让 `SessionState.messages` 成为 ledger 的投影。
