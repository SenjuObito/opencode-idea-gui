package com.opencodebuddy.session;

import com.opencodebuddy.permission.PermissionRequest;
import com.opencodebuddy.provider.opencode.OpenCodeSDKBridge;
import com.opencodebuddy.tab.TabStreamRouter;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Session management for Claude conversations.
 * Maintains state and message history for a single chat session.
 */
public class OpencodeSession {

    private static final Logger LOG = Logger.getInstance(OpencodeSession.class);

    private final Gson gson = new Gson();
    private final Project project;
    /** Start time of the latest submitted turn, retained across Webview rebuilds. */
    private volatile long lastTurnStartedAtMillis;

    /**
     * Flag set when the user manually interrupts the current turn (clicks Stop).
     * Checked by {@link com.opencodebuddy.ui.toolwindow.OpencodeBuddyChatWindow#onStreamEnded()}
     * to suppress the task-completion notification sound for manual stops.
     * Reset to {@code false} at the start of each new {@link #send} call.
     */
    private volatile boolean manuallyInterrupted = false;

    // Session state manager
    private final com.opencodebuddy.session.SessionState state;

    /**
     * 本标签页从服务端读回了多少历史（opencode 2.x 分页）。
     *
     * <p>会话与 tab 一一对应，所以游标属于会话：两个 tab 打开同一份历史时
     * 各自翻页，不会把对方的游标带到自己的转录上。</p>
     */
    private final SessionHistoryWindow historyWindow = new SessionHistoryWindow();

    // Message processors
    private final com.opencodebuddy.session.MessageParser messageParser;
    private final com.opencodebuddy.session.MessageMerger messageMerger;

    // Context collector
    private final com.opencodebuddy.session.EditorContextCollector contextCollector;
    private final SessionContextService contextService;
    private final SessionProviderRouter providerRouter;
    private final SessionSendService sendService;
    private final SessionMessageOrchestrator messageOrchestrator;
    /** Host prompt row whose provisional identity is still in the ledger. */
    private volatile String pendingUserRecordId;

    // Callback facade
    private final SessionCallbackFacade callbackFacade;

    /**
     * Per-session owner of the daemon output pipeline. This session's data-plane
     * sink: the daemon tags each line with its session, the bridge hands it here,
     * and it is parsed into exactly this session's callback.
     */
    private final TabStreamRouter streamRouter;
    /**
     * Identity of this session incarnation. Bumped whenever the host rebuilds
     * the transcript from the engine (new session, cold history load), so a
     * view can tell an old document from the current one.
     */
    private volatile String engineEpoch = java.util.UUID.randomUUID().toString();

    // SDK bridge
    private final OpenCodeSDKBridge openCodeSDKBridge;

    /**
     * Represents a single message in the conversation.
     */
    public static class Message {
        public enum Type {
            USER, ASSISTANT, SYSTEM, ERROR, COMPACTION
        }

        public Type type;
        // The streaming handler thread reassigns these on every assistant update
        // (e.g. `raw = mergedRaw`, `content = builder.toString()`) while
        // StreamMessageCoalescer serializes the same Message off-EDT — enqueue only
        // shallow-copies the list, so elements are shared across threads. Without
        // volatile the serializer could read a stale reference and publish a snapshot
        // predating a just-reassigned tool_use block, which the frontend's structural
        // merge (it takes blocks from the new snapshot only) would then freeze as
        // missing.
        // This covers the reassignment race, the dominant mutation pattern. Note:
        // a few call sites still mutate the JsonObject in place (turnUsage / uuid /
        // usage stamps in ClaudeMessageHandler); those are a separate concern.
        public volatile String content;
        public long timestamp;
        public volatile JsonObject raw; // Raw message data from SDK
        /**
         * Lifecycle of a {@link Type#COMPACTION} record:
         * {@code {status, reason, startedAt, completedAt, durationMs, tokens, error}}.
         * Null for every other message type.
         */
        public volatile JsonObject compaction;

        public Message(Type type, String content) {
            this.type = type;
            this.content = content;
            this.timestamp = System.currentTimeMillis();
        }

        public Message(Type type, String content, JsonObject raw) {
            this(type, content);
            this.raw = raw;
        }
    }

    /**
     * Callback interface for session events.
     */
    public interface SessionCallback {
        void onMessageUpdate(List<Message> messages);

        void onStateChange(boolean busy, boolean loading, String error);

        default void onStatusMessage(String message) {
        }

        /**
         * The server is retrying the current turn (rate limit / quota) and has
         * told us why.
         *
         * <p>opencode emits {@code session.status} with {@code type=retry}
         * together with a human-readable {@code message} and an {@code action}
         * ({@code reason}, {@code title}, {@code message}, {@code label},
         * {@code link}). Without surfacing it the only thing the user ever sees
         * is a generic local timeout minutes later, with no hint that the
         * free tier or account quota is the actual cause.</p>
         *
         * @param jsonContent structured payload, always a JSON object literal
         */
        default void onRetryStatus(String jsonContent) {
        }

        void onSessionIdReceived(String sessionId);

        void onPermissionRequested(PermissionRequest request);

        void onThinkingStatusChanged(boolean isThinking);

        void onSlashCommandsReceived(List<String> slashCommands);

        void onNodeLog(String log);

        void onSummaryReceived(String summary);

        // Streaming callback methods (with default implementations for backward compatibility)
        default void onStreamStart() {
        }

        default void onStreamEnd() {
        }

        default void onContentDelta(String delta) {
        }

        default void onThinkingDelta(String delta) {
        }

        /**
         * Called when a block reset signal is received during streaming.
         * This indicates a new assistant message has started within the stream
         * (e.g., after a tool_use loop iteration), and the frontend should
         * clear its streaming content refs to prevent cross-turn content merging.
         */
        default void onBlockReset() {
        }

        default void onUsageUpdate(int usedTokens, int maxTokens) {
        }

        default void onUserMessageUuidPatched(String content, String uuid) {
        }

        /**
         * Called when a session title update is received from the backend/SDK.
         *
         * @param sessionId the target session ID
         * @param title the updated session title
         */
        default void onSessionTitleReceived(String sessionId, String title) {
        }

        /**
         * Called when a Claude Code task_* SDK system event is received
         * (task_started / task_progress / task_notification).
         *
         * <p>Async subagents (Agent/Task tool invoked with run_in_background:true) run
         * in a background sidechain whose detailed
         * messages never enter the main SDK stream. The main stream only carries these
         * lightweight system events, which carry the agent's lifecycle signals: launch,
         * per-tool progress, and terminal completion (with result + usage). Forwarding
         * them to the frontend lets the subagent list reflect real running/completed
         * state instead of being stuck on the launch summary.</p>
         */
        default void onTaskEvent(String eventJson) {
        }

        default void onTodoUpdated(String jsonContent) {
        }

        /**
         * Canonical terminal state for a background subagent, decided by core.
         *
         * <p>Payload: {@code {toolUseId, childSessionId, status, description?,
         * summary?}} with {@code status} in {@code completed|failed|stopped}.
         * The value is engine-neutral: opencode v1's {@code task} and v2's
         * {@code subagent} both arrive here, so the webview never branches on
         * the engine.</p>
         */
        default void onSubagentStatus(String jsonContent) {
        }

        default void onQuestionRequested(String jsonContent) {
        }

        default void onPromptClosed(String kind, String jsonContent) {
        }

        default void onRevertStateUpdate(boolean hasRevert, String messageId) {
        }

        default void onRevertStateUpdate(boolean hasRevert) {
            onRevertStateUpdate(hasRevert, null);
        }

        /**
         * The server authoritatively removed these messages from the session.
         *
         * <p>A revert is only a "void from here on" marker; the real deletion happens
         * server-side on the next prompt (SessionRevert.cleanup), which publishes
         * {@code message.removed} per message. The frontend must drop those ids from
         * its local list as soon as the signal arrives — the follow-up snapshot is
         * shorter by exactly these messages, and without the early removal the
         * shrink-protection path would restore the voided tail instead of letting it
         * disappear.</p>
         */
        default void onMessagesRemoved(List<String> messageIds) {
        }

        /**
         * 一页更早的历史已前插到宿主转录（{@code message.prepended}）。
         *
         * <p>{@code messagesJson} 是 webview 直接消费的消息数组。事件按 tab
         * 投递，后台 tab 自己吸收，不动当前视图。</p>
         */
        default void onMessagesPrepended(String messagesJson) {
        }

        /**
         * 本 tab 的历史窗口状态（{@code history.window}）：还有没有更早的页、
         * 已加载多少轮 / 总共多少轮。
         */
        default void onHistoryWindow(String json) {
        }

        /**
         * The daemon's authoritative, session-scoped turn terminal (INV-C).
         *
         * <p>Payload is bare JSON: {@code {"sessionId":"ses_…","turnId":1042,
         * "reason":"idle"|"aborted"|"error"|"timeout"|"disconnected"}}.</p>
         *
         * <p>Deliberately distinct from {@link #onStreamEnd()} (the data-plane
         * "no more content" edge): this one names the session and the turn, so it
         * can clear the right session's running state even when that session is
         * not the active one, and a duplicate or late arrival for an
         * already-settled turn can be ignored instead of re-triggering cleanup.</p>
         */
        default void onTurnEnd(String jsonContent) {
        }

        /**
         * Flush the pending message snapshot now.
         *
         * <p>A compaction boundary needs deterministic ordering: the sealed
         * assistant and the compaction record must reach the view before the
         * first post-compaction delta.</p>
         */
        default void onFlushMessageUpdate() {
        }
    }

    public OpencodeSession(
            Project project,
            OpenCodeSDKBridge openCodeSDKBridge
    ) {
        this.project = project;
        this.openCodeSDKBridge = openCodeSDKBridge;

        // Initialize managers
        this.state = new com.opencodebuddy.session.SessionState();
        this.messageParser = new com.opencodebuddy.session.MessageParser();
        this.messageMerger = new com.opencodebuddy.session.MessageMerger();
        this.contextCollector = new com.opencodebuddy.session.EditorContextCollector(project);
        this.callbackFacade = new SessionCallbackFacade(project);
        this.streamRouter = new TabStreamRouter(state, callbackFacade.getCallbackHandler());
        this.contextService = new SessionContextService(project);
        this.providerRouter = new SessionProviderRouter(openCodeSDKBridge);
        this.sendService = new SessionSendService(
                project,
                state,
                callbackFacade,
                openCodeSDKBridge,
                contextService,
                streamRouter);
        this.sendService.setRequestIdListener(this::onDaemonRequestId);
        this.messageOrchestrator = new SessionMessageOrchestrator(
                project,
                state,
                messageParser,
                callbackFacade,
                new SessionMessageOrchestrator.SessionHistoryAccess() {
                    @Override
                    public List<JsonObject> getProviderSessionMessages(String provider, String sessionId, String cwd) {
                        return providerRouter.getSessionMessages(provider, sessionId, cwd);
                    }

                    @Override
                    public SessionProviderRouter.MessagePage getProviderSessionMessagePage(
                            String provider,
                            String sessionId,
                            String cwd,
                            int limit,
                            String cursor,
                            String type,
                            String order) {
                        return providerRouter.getSessionMessagePage(
                                provider, sessionId, cwd, limit, cursor, type, order);
                    }

                    @Override
                    public JsonObject getLatestClaudeUserMessage(String sessionId, String cwd) {
                        // opencode has no Claude-format user-message file; uuid sync
                        // is a no-op and optimistic bubbles settle by content match.
                        return null;
                    }
                }
        );
        // 历史窗口属于这个会话（= 这个 tab），编排器负责按它翻页。
        this.messageOrchestrator.setHistoryWindow(this.historyWindow);
        // 冷启动装载页同时灌进记录账本，视图才能在不丢历史的前提下切到它。
        this.messageOrchestrator.setTranscriptLog(this.streamRouter.getTranscriptLog());
        // 历史前插只发账本事实（transcript.pull），不再走 legacy 快照。
        this.messageOrchestrator.setTranscriptPublisher(
                () -> this.streamRouter.getCoalescer().requestTranscriptPublish());
    }

    /** 本 tab 从服务端读回了多少历史（opencode 2.x 分页）。 */
    public SessionHistoryWindow getHistoryWindow() {
        return historyWindow;
    }

    /** 把更早的一页历史前插到本会话（磁盘分页）。 */
    public CompletableFuture<Void> loadEarlierPage() {
        return messageOrchestrator.loadEarlierPage();
    }

    /** 把本 tab 的历史窗口状态重推给 webview（{@code history.window}）。 */
    public void publishHistoryWindow() {
        messageOrchestrator.publishHistoryWindow();
    }

    public void setCallback(SessionCallback callback) {
        callbackFacade.setCallback(callback);
    }

    public CallbackHandler getCallbackHandler() {
        return callbackFacade.getCallbackHandler();
    }

    public SessionCallbackFacade getCallbackFacade() {
        return callbackFacade;
    }

    /**
     * This session's daemon output pipeline (data-plane sink). Registered with
     * the bridge so lines tagged with this session's id reach the right handler
     * regardless of which request happens to be in flight.
     */
    public TabStreamRouter getStreamRouter() {
        return streamRouter;
    }

    /** Identity of this session incarnation (see {@link #bumpEngineEpoch()}). */
    public String getEngineEpoch() {
        return engineEpoch;
    }

    public void bumpEngineEpoch() {
        this.engineEpoch = java.util.UUID.randomUUID().toString();
    }

    /**
     * This tab's transcript ledger.
     *
     * <p>Fed by record-level facts from the engine; the host-side source of
     * truth for the conversation once the new transport is enabled.</p>
     */
    public com.opencodebuddy.transcript.TranscriptLog getTranscriptLog() {
        return streamRouter.getTranscriptLog();
    }

    /**
     * Write the prompt into the ledger before the engine names it.
     *
     * <p>The view renders the ledger, so a prompt must exist there when it is
     * sent. The engine's user record replaces the provisional row by identity in
     * send order; if the engine never echoes, the prompt still keeps its place.</p>
     */
    public void recordPendingUserMessage(String requestId, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        String id = requestId != null && !requestId.isBlank()
                ? "local-" + requestId
                : "local-" + System.nanoTime();
        pendingUserRecordId = id;
        getTranscriptLog().beginPendingUserMessage(requestId, id, text);
        StreamMessageCoalescer coalescer = streamRouter.getCoalescer();
        if (coalescer != null) {
            coalescer.requestTranscriptPublish();
        }
    }

    /**
     * The daemon allocated its own request id. The webview request id and that
     * id are different allocations; alias them so `[TURN_START]` can find the
     * prompt row without guessing send order.
     */
    private void onDaemonRequestId(String daemonRequestId) {
        String recordId = pendingUserRecordId;
        if (recordId != null && !recordId.isBlank()) {
            getTranscriptLog().aliasPendingRequest(daemonRequestId, recordId);
            pendingUserRecordId = null;
        }
    }

    public com.opencodebuddy.session.EditorContextCollector getContextCollector() {
        return contextCollector;
    }

    // Getters - delegated to SessionState
    public String getSessionId() {
        return state.getSessionId();
    }

    public String getChannelId() {
        return state.getChannelId();
    }

    public boolean isBusy() {
        return state.isBusy();
    }

    public boolean isLoading() {
        return state.isLoading();
    }

    public String getError() {
        return state.getError();
    }

    /**
     * Returns whether the current (or most recent) turn was manually interrupted
     * by the user clicking Stop. Used to suppress the task-completion sound.
     *
     * @return {@code true} if the user manually interrupted the current turn
     */
    public boolean isManuallyInterrupted() {
        return manuallyInterrupted;
    }

    public List<Message> getMessages() {
        return state.getMessages();
    }

    /**
     * 命令面发起的手动压缩。
     *
     * <p>引擎的 {@code compaction.started} 不保证及时到达，而用户需要立刻在
     * 对话里看到“正在压缩”。命令面先建立乐观记录，引擎事件到达后由同一个
     * 状态机补 id，不会多出第二条。</p>
     */
    public void beginCompaction(String reason) {
        OpenCodeMessageHandler handler = streamRouter.getMessageCallback();
        if (handler != null) {
            handler.beginCompaction(reason, null);
        }
    }

    /** 命令面 RPC 结果的兜底收口（引擎终态事件仍是权威来源）。 */
    public void finishCompaction(String status, String error) {
        OpenCodeMessageHandler handler = streamRouter.getMessageCallback();
        if (handler != null) {
            handler.finishCompaction(status, null, "", error, null, "manual", null);
        }
    }

    /**
     * 提供底层会话状态访问，用于历史恢复等需要直接重建会话内存态的场景。
     */
    public SessionState getState() {
        return state;
    }

    public String getSummary() {
        return state.getSummary();
    }

    public long getLastModifiedTime() {
        return state.getLastModifiedTime();
    }

    /**
     * Set session ID and working directory (used for session restoration).
     */
    public void setSessionInfo(String sessionId, String cwd) {
        this.engineEpoch = java.util.UUID.randomUUID().toString();
        state.setSessionId(sessionId);
        if (sessionId != null && !sessionId.trim().isEmpty()) {
            callbackFacade.notifySessionIdReceived(sessionId);
        }
        if (cwd != null) {
            setCwd(cwd);
        } else {
            state.setCwd(null);
        }
    }

    /**
     * Get the current working directory.
     */
    public String getCwd() {
        return state.getCwd();
    }

    /**
     * Set the working directory.
     */
    public void setCwd(String cwd) {
        state.setCwd(cwd);
        LOG.info("Working directory updated to: " + cwd);
    }

    /**
     * Launch Claude agent.
     * Reuses existing channelId if available, otherwise creates a new one.
     */
    public CompletableFuture<String> launchClaude() {
        if (state.getChannelId() != null) {
            return CompletableFuture.completedFuture(state.getChannelId());
        }

        state.setError(null);
        state.setChannelId(UUID.randomUUID().toString());

        return CompletableFuture.supplyAsync(() -> {
                    try {
                        // Validate and clean invalid sessionId (e.g., path instead of UUID)
                        String currentSessionId = state.getSessionId();
                        if (currentSessionId != null && (currentSessionId.contains("/") || currentSessionId.contains("\\"))) {
                            LOG.warn("sessionId looks like a path, resetting: " + currentSessionId);
                            state.setSessionId(null);
                            currentSessionId = null;
                        }

                        // Select SDK based on provider
                        String currentProvider = state.getProvider();
                        String currentChannelId = state.getChannelId();
                        String currentCwd = state.getCwd();
                        JsonObject result = providerRouter.launchChannel(
                                currentProvider,
                                currentChannelId,
                                currentSessionId,
                                currentCwd
                        );

                        // Check if sessionId exists and is not null
                        if (result.has("sessionId") && !result.get("sessionId").isJsonNull()) {
                            String newSessionId = result.get("sessionId").getAsString();
                            // Validate sessionId format (should be UUID format)
                            if (!newSessionId.contains("/") && !newSessionId.contains("\\")) {
                                state.setSessionId(newSessionId);
                                callbackFacade.notifySessionIdReceived(newSessionId);
                            } else {
                                LOG.warn("Ignoring invalid sessionId: " + newSessionId);
                            }
                        }

                        return currentChannelId;
                    } catch (Exception e) {
                        state.setError(e.getMessage());
                        state.setChannelId(null);
                        callbackFacade.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
                        throw new RuntimeException("Failed to launch: " + e.getMessage(), e);
                    }
                }).orTimeout(com.opencodebuddy.config.TimeoutConfig.QUICK_OPERATION_TIMEOUT,
                        com.opencodebuddy.config.TimeoutConfig.QUICK_OPERATION_UNIT)
                .exceptionally(ex -> {
                    if (ex instanceof java.util.concurrent.TimeoutException) {
                        String timeoutMsg = "Channel launch timed out (" +
                                com.opencodebuddy.config.TimeoutConfig.QUICK_OPERATION_TIMEOUT + "s), please retry";
                        LOG.warn(timeoutMsg);
                        state.setError(timeoutMsg);
                        state.setChannelId(null);
                        callbackFacade.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
                        throw new RuntimeException(timeoutMsg);
                    }
                    throw new RuntimeException(ex.getCause());
                });
    }

    /**
     * Send a message using global agent settings.
     *
     * @deprecated Use {@link #send(String, String)} with explicit agent prompt instead.
     */
    @Deprecated
    public CompletableFuture<Void> send(String input) {
        return send(input, (List<Attachment>) null, null);
    }

    /**
     * Send a message with a specific agent prompt.
     * Used for per-tab independent agent selection.
     */
    public CompletableFuture<Void> send(String input, String agentPrompt) {
        return send(input, null, agentPrompt, null, null);
    }

    /**
     * Send a message with a specific agent prompt and file tags.
     * Used for Codex context injection.
     */
    public CompletableFuture<Void> send(String input, String agentPrompt, List<String> fileTagPaths) {
        return send(input, null, agentPrompt, fileTagPaths, null);
    }

    /**
     * Send a message with a specific agent prompt, file tags and requested permission mode.
     * requestedPermissionMode priority: payload > sessionMode > default.
     */
    public CompletableFuture<Void> send(String input, String agentPrompt, List<String> fileTagPaths, String requestedPermissionMode) {
        return send(input, null, agentPrompt, fileTagPaths, requestedPermissionMode, null, null);
    }

    /**
     * Send a message with a specific agent prompt, file tags, requested permission mode,
     * and requested reasoning effort.
     */
    public CompletableFuture<Void> send(
            String input,
            String agentPrompt,
            List<String> fileTagPaths,
            String requestedPermissionMode,
            String requestedReasoningEffort
    ) {
        return send(input, null, agentPrompt, fileTagPaths, requestedPermissionMode, requestedReasoningEffort, null);
    }

    /**
     * Send a message with a specific agent prompt, file tags, requested permission mode,
     * requested reasoning effort, and Codex fast mode.
     * The Codex fast mode maps to the official service tier used by Codex CLI /fast.
     */
    public CompletableFuture<Void> send(
            String input,
            String agentPrompt,
            List<String> fileTagPaths,
            String requestedPermissionMode,
            String requestedReasoningEffort,
            String requestedCodexFastMode
    ) {
        return send(input, null, agentPrompt, fileTagPaths, requestedPermissionMode,
                requestedReasoningEffort, requestedCodexFastMode, null);
    }

    /**
     * Send a message with an optional DSH agent preset.
     */
    public CompletableFuture<Void> send(
            String input,
            String agentPrompt,
            List<String> fileTagPaths,
            String requestedPermissionMode,
            String requestedReasoningEffort,
            String requestedCodexFastMode,
            String requestedDshPreset
    ) {
        return send(input, null, agentPrompt, fileTagPaths, requestedPermissionMode,
                requestedReasoningEffort, requestedCodexFastMode, requestedDshPreset, false);
    }

    public CompletableFuture<Void> send(
            String input,
            String agentPrompt,
            List<String> fileTagPaths,
            String requestedPermissionMode,
            String requestedReasoningEffort,
            String requestedCodexFastMode,
            String requestedDshPreset,
            boolean autoOpenFileEnabled
    ) {
        return send(input, null, agentPrompt, fileTagPaths, requestedPermissionMode,
                requestedReasoningEffort, requestedCodexFastMode, requestedDshPreset, autoOpenFileEnabled);
    }

    /**
     * Send a message with attachments using global agent settings.
     *
     * @deprecated Use {@link #send(String, List, String)} with explicit agent prompt instead.
     */
    @Deprecated
    public CompletableFuture<Void> send(String input, List<Attachment> attachments) {
        return send(input, attachments, null, null, null);
    }

    /**
     * Send a message with attachments and a specific agent prompt.
     * Used for per-tab independent agent selection.
     *
     * @param input       User input text
     * @param attachments List of attachments (nullable)
     * @param agentPrompt Agent prompt (falls back to global setting if null)
     */
    public CompletableFuture<Void> send(String input, List<Attachment> attachments, String agentPrompt) {
        return send(input, attachments, agentPrompt, null, null);
    }

    /**
     * Send a message with attachments, agent prompt, and file tags.
     * Used for Codex context injection.
     *
     * @param input        User input text
     * @param attachments  List of attachments (nullable)
     * @param agentPrompt  Agent prompt (falls back to global setting if null)
     * @param fileTagPaths File tag paths for Codex context injection
     */
    public CompletableFuture<Void> send(String input, List<Attachment> attachments, String agentPrompt, List<String> fileTagPaths) {
        return send(input, attachments, agentPrompt, fileTagPaths, null);
    }

    /**
     * Send a message with attachments, agent prompt, file tags, and a requested permission mode.
     * The effective mode is resolved with priority:
     * Priority: requestedPermissionMode > sessionMode > default.
     */
    public CompletableFuture<Void> send(
            String input,
            List<Attachment> attachments,
            String agentPrompt,
            List<String> fileTagPaths,
            String requestedPermissionMode
    ) {
        return send(input, attachments, agentPrompt, fileTagPaths, requestedPermissionMode, null, null);
    }

    /**
     * Send a message with attachments, agent prompt, file tags, requested permission mode,
     * requested reasoning effort, and Codex fast mode.
     * The effective mode is resolved with priority:
     * Priority: requestedPermissionMode > sessionMode > default.
     * The Codex fast mode maps to the official service tier used by Codex CLI /fast.
     */
    public CompletableFuture<Void> send(
            String input,
            List<Attachment> attachments,
            String agentPrompt,
            List<String> fileTagPaths,
            String requestedPermissionMode,
            String requestedReasoningEffort,
            String requestedCodexFastMode
    ) {
        return send(input, attachments, agentPrompt, fileTagPaths, requestedPermissionMode,
                requestedReasoningEffort, requestedCodexFastMode, null);
    }

    /**
     * Send a message with attachments, agent prompt, file tags, requested permission
     * mode, and requested reasoning effort (model variant).
     *
     * @param requestedCodexFastMode legacy multi-engine parameter, ignored
     * @param requestedDshPreset     legacy multi-engine parameter, ignored
     */
    public CompletableFuture<Void> send(
            String input,
            List<Attachment> attachments,
            String agentPrompt,
            List<String> fileTagPaths,
            String requestedPermissionMode,
            String requestedReasoningEffort,
            String requestedCodexFastMode,
            String requestedDshPreset
    ) {
        return send(input, attachments, agentPrompt, fileTagPaths, requestedPermissionMode,
                requestedReasoningEffort, requestedCodexFastMode, requestedDshPreset, false);
    }

    public CompletableFuture<Void> send(
            String input,
            List<Attachment> attachments,
            String agentPrompt,
            List<String> fileTagPaths,
            String requestedPermissionMode,
            String requestedReasoningEffort,
            String requestedCodexFastMode,
            String requestedDshPreset,
            boolean autoOpenFileEnabled
    ) {
        return send(input, attachments, agentPrompt, fileTagPaths, requestedPermissionMode,
                requestedReasoningEffort, requestedCodexFastMode, requestedDshPreset,
                autoOpenFileEnabled, null);
    }

    /**
     * Send a message and record its prompt row only after the pending revert
     * has been applied to both message owners.
     *
     * <p>The prompt is a new fact, not part of the old turn the revert trim
     * removes. Passing its request id through the send boundary lets the
     * ledger write the row after {@code trimFrom}, so the trim cannot delete
     * the message that is being sent right now.</p>
     */
    public CompletableFuture<Void> send(
            String input,
            List<Attachment> attachments,
            String agentPrompt,
            List<String> fileTagPaths,
            String requestedPermissionMode,
            String requestedReasoningEffort,
            String requestedCodexFastMode,
            String requestedDshPreset,
            boolean autoOpenFileEnabled,
            String requestId
    ) {
        lastTurnStartedAtMillis = System.currentTimeMillis();
        // Reset the manual-interrupt flag at the start of a new turn so that
        // a fresh send is not mistaken for a user-initiated stop.
        manuallyInterrupted = false;
        state.clearTurnAborted();
        String normalizedInput = (input != null) ? input.trim() : "";
        Message userMessage = contextService.buildUserMessage(normalizedInput, attachments);
        sendService.updateSessionStateForSend(userMessage, normalizedInput);
        // The current prompt is a new fact, not part of the old turn the revert
        // trim just removed. Write its ledger row only after the trim, or the
        // trim would delete the row for this very send.
        recordPendingUserMessage(requestId, input);

        final String finalAgentPrompt = agentPrompt;
        final List<String> finalFileTagPaths = fileTagPaths;
        final String finalRequestedPermissionMode = requestedPermissionMode;
        final String finalRequestedReasoningEffort = requestedReasoningEffort;

        return launchClaude().thenCompose(chId -> {
            sendService.prepareContextCollector(contextCollector, autoOpenFileEnabled);

            return contextCollector.collectContext().thenCompose(openedFilesJson ->
                    sendService.sendMessageToProvider(
                            chId,
                            userMessage.content,
                            attachments,
                            openedFilesJson,
                            finalAgentPrompt,
                            finalFileTagPaths,
                            finalRequestedPermissionMode,
                            finalRequestedReasoningEffort,
                            null,
                            null
                    )
            ).thenCompose(v -> {
                // The session id is known by now (assigned from [SESSION_ID]),
                // which is why the command text is recorded here rather than at
                // send time. A command interrupted mid-turn still gets recorded:
                // the send future completes on abort too.
                recordCommandText(normalizedInput);
                return syncUserMessageUuidsAfterSend();
            });
        }).exceptionally(ex -> {
            failHostTurn(ex);
            return null;
        });
    }

    /**
     * Settle the active host turn on this session through its owner.
     *
     * <p>Every terminal route (daemon marker, interrupt, permission denial,
     * send failure, daemon death) converges here; the tab's
     * {@link com.opencodebuddy.tab.TabTurnGate} makes it first-wins.</p>
     *
     * @return {@code true} when this call transitioned the turn
     */
    public boolean settleHostTurn(String reason) {
        OpenCodeMessageHandler handler = streamRouter.getMessageCallback();
        if (handler != null && handler.settleHostTurn(reason)) {
            return true;
        }
        SessionCallbackAdapter adapter = streamRouter.getAdapter();
        if (adapter != null && adapter.finishActiveTurn(reason)) {
            state.setBusy(false);
            state.setLoading(false);
            callbackFacade.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
            return true;
        }
        return false;
    }

    private void failHostTurn(Throwable ex) {
        state.setError(ex != null ? ex.getMessage() : null);
        if (!settleHostTurn("error")) {
            state.setBusy(false);
            state.setLoading(false);
            callbackFacade.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
        }
    }

    /**
     * Send a shell command in the session context (opencode `!` semantics).
     */
    public CompletableFuture<Void> sendShell(String command) {
        return sendShell(null, command);
    }

    /**
     * Send a shell command with a specific user-visible display prompt.
     */
    public CompletableFuture<Void> sendShell(String displayPrompt, String command) {
        lastTurnStartedAtMillis = System.currentTimeMillis();
        manuallyInterrupted = false;
        String normalizedCommand = (command != null) ? command.trim() : "";
        if (normalizedCommand.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        String effectivePrompt = (displayPrompt != null && !displayPrompt.trim().isEmpty())
                ? displayPrompt.trim()
                : "!" + normalizedCommand;

        Message userMessage = new Message(Message.Type.USER, effectivePrompt);
        sendService.updateSessionStateForSend(userMessage, effectivePrompt);

        return launchClaude().thenCompose(chId ->
                sendService.sendShellToOpenCode(chId, normalizedCommand)
        ).thenCompose(v -> syncUserMessageUuidsAfterSend()).exceptionally(ex -> {
            failHostTurn(ex);
            return null;
        });
    }

    private CompletableFuture<Void> syncUserMessageUuidsAfterSend() {
        return messageOrchestrator.syncUserMessageUuidsAfterSend();
    }

    /**
     * Remember the text of a native slash command for history reloads.
     *
     * <p>opencode expands `/review` into the full command template before it
     * persists the user message, and stores no command name. Without this the
     * reloaded transcript shows the template; with it the converter puts the
     * typed text back (see {@link OpenCodeMessageConverter#matchCommandTexts}).</p>
     */
    private void recordCommandText(String input) {
        if (input == null || SessionSendService.parseSlashCommand(input) == null) {
            return;
        }
        String sessionId = state.getSessionId();
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        SessionCommandTextStore store = SessionCommandTextStore.getInstanceOrNull();
        if (store != null) {
            store.record(sessionId, lastTurnStartedAtMillis, input);
        }
    }

    /**
     * Interrupt the current execution.
     */
    public CompletableFuture<Void> interrupt() {
        // Mark this turn as manually interrupted so the stream-end handler
        // suppresses the task-completion notification sound.
        manuallyInterrupted = true;
        // Record the abort before the server can echo it. Both the daemon's
        // `{aborted:true}` completion and v2's `session.step.failed`
        // ("Step interrupted") are routed through the error path; this flag is
        // what turns them into a silent stop instead of an error bubble.
        state.markTurnAborted();

        String provider = state.getProvider();
        String channelId = state.getChannelId();
        if (channelId == null) {
            state.setError(null);
            if (!settleHostTurn("aborted")) {
                state.setBusy(false);
                state.setLoading(false);
                callbackFacade.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
            }
            return CompletableFuture.completedFuture(null);
        }

        // The abort must target the opencode session id (`ses_*`), not the local
        // channel UUID — the daemon passes this value straight to `sdk.abort()`,
        // and opencode rejects non-`ses_` ids with
        // `Expected a string starting with "ses"`, leaving the server-side turn
        // retrying forever while the UI already cleared its loading state.
        String sessionId = state.getSessionId();

        return CompletableFuture.runAsync(() -> {
            try {
                providerRouter.interruptChannel(provider, channelId, sessionId);
                if (!isCurrentChannel(provider, channelId)) {
                    return;
                }
                state.setError(null);  // Clear previous error state
                if (!settleHostTurn("aborted")) {
                    state.setBusy(false);
                    state.setLoading(false);
                    callbackFacade.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
                }
            } catch (Exception e) {
                if (isCurrentChannel(provider, channelId)) {
                    state.setError(e.getMessage());
                    if (!settleHostTurn("error")) {
                        state.setBusy(false);
                        state.setLoading(false);
                        callbackFacade.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
                    }
                }
                throw new CompletionException(e);
            }
        });
    }

    private boolean isCurrentChannel(String provider, String channelId) {
        return Objects.equals(provider, state.getProvider())
                && Objects.equals(channelId, state.getChannelId());
    }

    /**
     * Restart the Claude agent.
     */
    public CompletableFuture<Void> restart() {
        return interrupt().thenCompose(v -> {
            state.setChannelId(null);
            state.setBusy(false);
            callbackFacade.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
            return launchClaude().thenApply(chId -> null);
        });
    }

    /**
     * Load message history from the server.
     *
     * <p>After the transcript lands, background subagent state is reconciled
     * once: a persisted transcript only carries the launch acknowledgement, so
     * a session reopened after the child finished would otherwise show a
     * permanent spinner. The reconcile is fire-and-forget and never changes the
     * load result.</p>
     */
    public CompletableFuture<Void> loadFromServer() {
        return messageOrchestrator.loadFromServer()
                .whenComplete((ignored, error) -> {
                    if (error == null) {
                        reconcileSubagentStates();
                    }
                });
    }

    /**
     * Ask core for the canonical status of every background subagent in this
     * session and forward the terminal ones as the same {@code subagent.status}
     * event the live path uses.
     *
     * <p>One bounded request per load, no polling. Core already normalises the
     * v1 {@code task} / v2 {@code subagent} difference, so nothing here branches
     * on the engine.</p>
     */
    private void reconcileSubagentStates() {
        String sessionId = state.getSessionId();
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        openCodeSDKBridge.getSessionSubagents(sessionId, state.getCwd(), 20)
                .whenComplete((payload, error) -> {
                    if (error != null || payload == null || !payload.isJsonObject()) {
                        return;
                    }
                    JsonObject root = payload.getAsJsonObject();
                    if (root.has("success") && !root.get("success").getAsBoolean()) {
                        return;
                    }
                    JsonElement list = root.get("subagents");
                    if (list == null || !list.isJsonArray()) {
                        return;
                    }
                    for (JsonElement item : list.getAsJsonArray()) {
                        if (item == null || !item.isJsonObject()) {
                            continue;
                        }
                        JsonObject entry = item.getAsJsonObject();
                        if (!entry.has("terminal") || entry.get("terminal").isJsonNull()
                                || !entry.get("terminal").getAsBoolean()) {
                            continue;
                        }
                        callbackFacade.getCallbackHandler()
                                .notifySubagentStatus(toSubagentStatusPayload(entry));
                    }
                });
    }

    /**
     * Core's batch vocabulary is the transcript vocabulary
     * ({@code completed|error|running}); the event contract uses
     * {@code completed|failed|stopped}.
     */
    private static String toSubagentStatusPayload(JsonObject entry) {
        JsonObject payload = new JsonObject();
        for (String field : new String[]{"toolUseId", "childSessionId", "description", "summary"}) {
            JsonElement value = entry.get(field);
            if (value != null && !value.isJsonNull() && value.isJsonPrimitive()) {
                payload.addProperty(field, value.getAsString());
            }
        }
        JsonElement status = entry.get("status");
        String raw = status != null && !status.isJsonNull() && status.isJsonPrimitive()
                ? status.getAsString() : "";
        payload.addProperty("status", "error".equals(raw) ? "failed" : raw);
        return payload.toString();
    }

    /**
     * Represents a file attachment (e.g., image).
     */
    public static class Attachment {
        public String fileName;
        public String mediaType;
        public String data; // Base64 encoded data

        public Attachment(String fileName, String mediaType, String data) {
            this.fileName = fileName;
            this.mediaType = mediaType;
            this.data = data;
        }
    }

    /**
     * Set the permission mode.
     */
    public void setPermissionMode(String mode) {
        state.setPermissionMode(mode);
        LOG.info("Permission mode set to " + mode);
    }

    /**
     * Get the permission mode.
     */
    public String getPermissionMode() {
        return state.getPermissionMode();
    }

    /**
     * Set the model.
     */
    public void setModel(String model) {
        state.setModel(model);
        LOG.info("Model updated to: " + model);
    }

    /**
     * Get the model.
     */
    public String getModel() {
        return state.getModel();
    }

    /**
     * Returns the start time of the latest submitted turn, or {@code 0} when
     * no turn has been submitted yet.
     */
    public long getLastTurnStartedAtMillis() {
        return lastTurnStartedAtMillis;
    }

    /**
     * Set the AI provider.
     */
    public void setProvider(String provider) {
        state.setProvider(provider);
        LOG.info("Provider updated to: " + provider);
    }

    /**
     * Get the AI provider.
     */
    public String getProvider() {
        return state.getProvider();
    }

    /**
     * Get the current runtime session epoch.
     */
    public String getRuntimeSessionEpoch() {
        return state.getRuntimeSessionEpoch();
    }

    /**
     * Rotate the runtime session epoch.
     */
    public String rotateRuntimeSessionEpoch() {
        String epoch = state.rotateRuntimeSessionEpoch();
        LOG.info("[Lifecycle] Rotated runtime session epoch to: " + epoch);
        return epoch;
    }

    /**
     * Set the reasoning effort level.
     */
    public void setReasoningEffort(String effort) {
        state.setReasoningEffort(effort);
        LOG.info("Reasoning effort updated to: " + effort);
    }

    /**
     * Get the reasoning effort level.
     */
    public String getReasoningEffort() {
        return state.getReasoningEffort();
    }

    /**
     * Set the Codex service tier. Null means use Codex defaults; "fast" matches Codex CLI /fast.
     */
    public void setCodexServiceTier(String serviceTier) {
        state.setCodexServiceTier(serviceTier);
        LOG.info("Codex service tier updated to: " + (serviceTier != null ? serviceTier : "standard"));
    }

    /**
     * Get the Codex service tier.
     */
    public String getCodexServiceTier() {
        return state.getCodexServiceTier();
    }

    /**
     * Get the list of available slash commands.
     */
    public List<String> getSlashCommands() {
        return state.getSlashCommands();
    }


    /**
     * Handle a permission decision.
     */
    public void handlePermissionDecision(String channelId, boolean allow, boolean remember, String rejectMessage) {
        if (OpencodePermissionRegistry.isOpencodePermissionId(channelId)) {
            replyOpencodePermission(channelId, allow, remember, rejectMessage);
            return;
        }
        LOG.warn("[OpenCode] dropping decision for unknown permission id " + channelId);
    }

    /**
     * Handle an "always allow" permission decision.
     */
    public void handlePermissionDecisionAlways(String channelId, boolean allow) {
        if (OpencodePermissionRegistry.isOpencodePermissionId(channelId)) {
            replyOpencodePermission(channelId, allow, true, null);
            return;
        }
        LOG.warn("[OpenCode] dropping always-decision for unknown permission id " + channelId);
    }

    /**
     * Forward an opencode permission-dialog decision to the server.
     *
     * <p>opencode permission requests ({@code per_...} ids) are held by the
     * server: the pending request blocks the turn until it is answered.
     * Without this reply the model stream spins
     * forever ("asking permission, clicked allow, still running"). The reply
     * goes through the daemon's {@code opencode.replyPermission} command with
     * the session/directory captured when the request arrived, since the
     * server's reply endpoint is workspace-scoped.</p>
     */
    private void replyOpencodePermission(String permissionId, boolean allow, boolean remember, String rejectMessage) {
        OpencodePermissionRegistry.PendingPermission pending =
                OpencodePermissionRegistry.consume(permissionId);
        String sessionId = pending != null && pending.sessionId != null
                ? pending.sessionId : state.getSessionId();
        String directory = pending != null && pending.directory != null
                ? pending.directory : state.getCwd();
        // Daemon vocabulary: allow/allowAlways/deny → SDK once/always/reject.
        String reply = allow ? (remember ? "allowAlways" : "allow") : "deny";
        String message = allow ? null : (rejectMessage != null ? rejectMessage : null);
        openCodeSDKBridge.replyPermission(sessionId, permissionId, reply, message, directory)
                .whenComplete((ok, error) -> {
                    if (error != null || !Boolean.TRUE.equals(ok)) {
                        LOG.warn("[OpenCode] permission reply failed: id=" + permissionId
                                + " error=" + (error != null ? error.getMessage() : "daemon rejected"));
                    }
                });
    }

    public SessionState.RevertState getRevertState() {
        return state.getRevertState();
    }

    public void setRevertState(SessionState.RevertState revertState) {
        state.setRevertState(revertState);
    }
}
