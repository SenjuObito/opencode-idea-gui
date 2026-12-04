package com.opencodebuddy.session;

import com.opencodebuddy.handler.SettingsHandler;
import com.opencodebuddy.notifications.OpencodeNotifier;
import com.opencodebuddy.util.TokenUsageUtils;
import com.opencodebuddy.util.MessageJsonConverter;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Owns session-history loading and post-send message reconciliation.
 */
public class SessionMessageOrchestrator {

    private static final Logger LOG = Logger.getInstance(SessionMessageOrchestrator.class);
    private static final int MAX_UUID_SYNC_RETRIES = 3;

    public interface SessionHistoryAccess {
        List<JsonObject> getProviderSessionMessages(String provider, String sessionId, String cwd);

        /**
         * One page of the transcript (opencode 2.x pages the message API).
         *
         * <p>The default keeps simple test doubles working: they only know how
         * to return the whole list, which is exactly one page with no cursor.</p>
         */
        default SessionProviderRouter.MessagePage getProviderSessionMessagePage(
                String provider,
                String sessionId,
                String cwd,
                int limit,
                String cursor,
                String type,
                String order) {
            return new SessionProviderRouter.MessagePage(
                    getProviderSessionMessages(provider, sessionId, cwd), null, false);
        }

        JsonObject getLatestClaudeUserMessage(String sessionId, String cwd);
    }

    @FunctionalInterface
    public interface UsageDisplay {
        void show(int usedTokens, int maxTokens);
    }

    private final SessionState state;
    private final MessageParser messageParser;
    private final SessionCallbackFacade callbackFacade;
    private final SessionHistoryAccess historyAccess;
    /** The tab's record ledger, injected by the session. */
    private volatile com.opencodebuddy.transcript.TranscriptLog transcriptLog;
    private final UsageDisplay usageDisplay;
    private final long initialUuidSyncDelayMs;
    private final long uuidRetryDelayMs;
    /** 本会话（= tab）从服务端读回了多少历史。 */
    private SessionHistoryWindow historyWindow = new SessionHistoryWindow();
    /** 统计用户回合时最多翻多少页（防服务端游标异常导致的无限翻页）。 */
    private static final int USER_TURN_PAGE_LIMIT = 50;

    /** 由 {@code OpencodeSession} 注入它自己的窗口（重载 / 换绑时一起重置）。 */
    void setHistoryWindow(SessionHistoryWindow window) {
        if (window != null) {
            this.historyWindow = window;
        }
    }

    /** Inject the tab's record ledger (cold history load seeds it). */
    public void setTranscriptLog(com.opencodebuddy.transcript.TranscriptLog log) {
        this.transcriptLog = log;
    }

    SessionHistoryWindow getHistoryWindow() {
        return historyWindow;
    }

    public SessionMessageOrchestrator(
            Project project,
            SessionState state,
            MessageParser messageParser,
            SessionCallbackFacade callbackFacade,
            SessionHistoryAccess historyAccess
    ) {
        this(
                state,
                messageParser,
                callbackFacade,
                historyAccess,
                (usedTokens, maxTokens) -> {
                    if (project != null) {
                        OpencodeNotifier.setTokenUsage(project, usedTokens, maxTokens);
                    }
                    callbackFacade.notifyUsageUpdate(usedTokens, maxTokens);
                },
                100,
                50
        );
    }

    SessionMessageOrchestrator(
            SessionState state,
            MessageParser messageParser,
            SessionCallbackFacade callbackFacade,
            SessionHistoryAccess historyAccess,
            UsageDisplay usageDisplay,
            long initialUuidSyncDelayMs,
            long uuidRetryDelayMs
    ) {
        this.state = state;
        this.messageParser = messageParser;
        this.callbackFacade = callbackFacade;
        this.historyAccess = historyAccess;
        this.usageDisplay = usageDisplay;
        this.initialUuidSyncDelayMs = initialUuidSyncDelayMs;
        this.uuidRetryDelayMs = uuidRetryDelayMs;
    }

    public CompletableFuture<Void> syncUserMessageUuidsAfterSend() {
        String provider = state.getProvider();
        if ("codex".equals(provider)
                || SessionProviderRouter.isCliProvider(provider)
                || findLatestUnresolvedUserMessage() == null) {
            return CompletableFuture.completedFuture(null);
        }

        return CompletableFuture.runAsync(() -> {
            sleep(initialUuidSyncDelayMs);
            updateUserMessageUuids();
        });
    }

    void updateUserMessageUuids() {
        String sessionId = state.getSessionId();
        String cwd = state.getCwd();

        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }

        if (findLatestUnresolvedUserMessage() == null) {
            return;
        }

        for (int attempt = 1; attempt <= MAX_UUID_SYNC_RETRIES; attempt++) {
            try {
                JsonObject latestClaudeUserMessage = historyAccess.getLatestClaudeUserMessage(sessionId, cwd);
                if (latestClaudeUserMessage == null) {
                    if (attempt < MAX_UUID_SYNC_RETRIES) {
                        sleep(uuidRetryDelayMs);
                        continue;
                    }
                    return;
                }

                OpencodeSession.Message matchedMessage = patchMatchingUserMessage(latestClaudeUserMessage);
                if (matchedMessage != null && matchedMessage.raw != null && matchedMessage.raw.has("uuid")) {
                    callbackFacade.notifyUserMessageUuidPatched(
                            matchedMessage.content != null ? matchedMessage.content : "",
                            matchedMessage.raw.get("uuid").getAsString()
                    );
                    return;
                }

                if (attempt < MAX_UUID_SYNC_RETRIES) {
                    sleep(uuidRetryDelayMs);
                }
            } catch (Exception e) {
                LOG.warn("[Rewind] Failed to update user message UUIDs (attempt " + attempt + "): " + e.getMessage());
                if (attempt < MAX_UUID_SYNC_RETRIES) {
                    sleep(uuidRetryDelayMs);
                }
            }
        }
    }

    public CompletableFuture<Void> loadFromServer() {
        if (state.getSessionId() == null) {
            return CompletableFuture.completedFuture(null);
        }

        state.setLoading(true);
        callbackFacade.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());

        return CompletableFuture.runAsync(() -> {
            try {
                String currentSessionId = state.getSessionId();
                String currentCwd = state.getCwd();
                String currentProvider = state.getProvider();

                LOG.info("Loading session from server: sessionId=" + currentSessionId + ", cwd=" + currentCwd);
                // 显式要满一页：opencode 2.x 默认只回 50 条，长会话会看起来
                // 只有最新一页，且没有任何「还有更早」的提示。
                SessionProviderRouter.MessagePage firstPage =
                        historyAccess.getProviderSessionMessagePage(
                                currentProvider,
                                currentSessionId,
                                currentCwd,
                                SessionProviderRouter.FIRST_PAGE_SIZE,
                                null,
                                null,
                                null);
                List<JsonObject> serverMessages = firstPage.messages();
                if (serverMessages == null) {
                    serverMessages = List.of();
                }

                LOG.debug("Received " + serverMessages.size() + " messages from server");

                // OpenCode/Claude server databases never persist UI/transport error cards.
                // If the local session already has an error condition or a trailing error bubble
                // on this turn, preserve it so reloading the server transcript does not wipe the error.
                String existingError = state.getError();
                OpencodeSession.Message trailingError = null;
                List<OpencodeSession.Message> localMsgs = state.getMessages();
                if (!localMsgs.isEmpty() && localMsgs.get(localMsgs.size() - 1).type == OpencodeSession.Message.Type.ERROR) {
                    trailingError = localMsgs.get(localMsgs.size() - 1);
                }

                if (state.isBusy() && (serverMessages.isEmpty() || serverMessages.size() < localMsgs.size())) {
                    LOG.info("Server returned incomplete messages (" + serverMessages.size() + ") while session is busy with "
                            + localMsgs.size() + " messages, preserving in-flight state: " + currentSessionId);
                    return;
                }

                state.clearMessages();
                if (transcriptLog != null) {
                    // The ledger is empty on a cold open; this page is the only
                    // source. Seeding it here is what lets the view switch to
                    // the record document without losing the history.
                    transcriptLog.resetFromEngineEntries(firstPage.records(), firstPage.hasEarlier());
                }
                for (JsonObject msg : serverMessages) {
                    OpencodeSession.Message message = messageParser.parseServerMessage(msg);
                    if (message != null) {
                        state.addMessage(message);
                    }
                }
                if (trailingError != null) {
                    state.addMessage(trailingError);
                }
                if (existingError != null && !existingError.isBlank()) {
                    state.setError(existingError);
                } else {
                    state.setError(null);
                }

                // 用量必须从「已解析的会话消息」里取，而不是转换器的外层 JSON：
                // OpenCodeMessageConverter 把 opencode 的 tokens 挂在 outer.raw.tokens，
                // 外层对象本身没有 usage/turnUsage/tokens 字段，
                // TokenUsageUtils.findLastUsageFromRawMessages 因此永远拿到 null，
                // 历史会话的上下文用量就停在切会话时被重置的 0%。
                restoreTokenUsage();
                callbackFacade.notifyMessageUpdate(state.getMessages());
                // 这一页就是该 tab 的历史窗口：游标、已加载条数/轮数必须一起
                // 落盘，否则「还有更早」既算不出来也翻不回去。
                historyWindow.applyFirstPage(
                        currentSessionId,
                        serverMessages.size(),
                        countUserTurns(serverMessages),
                        firstPage.nextCursor(),
                        firstPage.hasEarlier(),
                        SessionProviderRouter.FIRST_PAGE_SIZE);
                callbackFacade.notifyHistoryWindow(historyWindow.snapshot(currentSessionId).toString());
                // 精确的「共 N 轮」需要按 user 类型再翻页；与恢复无关，晚到也
                // 不改变转录，所以放到后台跑，不拖慢「加载完成」。
                CompletableFuture.runAsync(
                        () -> requestUserTurnTotal(currentProvider, currentSessionId, currentCwd));
            } catch (Exception e) {
                state.setError(e.getMessage());
                LOG.error("Error loading session: " + e.getMessage(), e);
                // 关键：把失败传出去。此前异常在这里被吞掉、future 正常完成，调用方
                // 只能看到「加载成功但消息为空」，于是留下一个「sessionId 已绑定 +
                // 消息为空」的幽灵状态 —— 用户一发送消息就会被追加到旧会话，旧对话
                // 整份冒出来（表现为「打开是空的，发一条旧对话立刻出现」）。
                // 现在失败可被调用方识别，用于重试或解除绑定。
                throw new CompletionException(e);
            } finally {
                state.setLoading(false);
                callbackFacade.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
            }
        });
    }

    /**
     * Non-destructive authoritative reconciliation with the server transcript.
     * <p>
     * Reconciles in-memory messages with the authoritative server transcript when the session
     * is idle. If the server transcript has more messages or a newer final turn, the in-memory
     * snapshot is atomically updated and pushed through the callback facade.
     * If the session is currently streaming or the server returns empty data while local messages
     * exist, reconciliation safely yields without mutating state.
     * </p>
     * @return CompletableFuture completing with true if local state was updated with new messages, false otherwise
     */
    public CompletableFuture<Boolean> reconcileWithServer() {
        if (state.getSessionId() == null || state.isBusy()) {
            return CompletableFuture.completedFuture(false);
        }

        return CompletableFuture.supplyAsync(() -> {
            try {
                if (state.isBusy()) {
                    return false;
                }

                String currentSessionId = state.getSessionId();
                String currentCwd = state.getCwd();
                String currentProvider = state.getProvider();

                LOG.info("Reconciling session from server: sessionId=" + currentSessionId + ", cwd=" + currentCwd);
                List<JsonObject> serverMessages =
                        historyAccess.getProviderSessionMessages(currentProvider, currentSessionId, currentCwd);
                if (serverMessages == null || serverMessages.isEmpty()) {
                    LOG.debug("Reconcile returned no messages for " + currentSessionId + ", keeping local state");
                    return false;
                }

                List<OpencodeSession.Message> parsedMessages = new ArrayList<>();
                for (JsonObject msg : serverMessages) {
                    OpencodeSession.Message message = messageParser.parseServerMessage(msg);
                    if (message != null) {
                        parsedMessages.add(message);
                    }
                }

                if (parsedMessages.isEmpty()) {
                    return false;
                }

                List<OpencodeSession.Message> localMessages = state.getMessages();
                boolean needsUpdate = false;
                if (parsedMessages.size() > localMessages.size()) {
                    needsUpdate = true;
                } else if (parsedMessages.size() == localMessages.size() && !localMessages.isEmpty()) {
                    OpencodeSession.Message latestParsed = parsedMessages.get(parsedMessages.size() - 1);
                    OpencodeSession.Message latestLocal = localMessages.get(localMessages.size() - 1);
                    String parsedContent = latestParsed.content != null ? latestParsed.content : "";
                    String localContent = latestLocal.content != null ? latestLocal.content : "";
                    if (!parsedContent.equals(localContent)) {
                        needsUpdate = true;
                    }
                }

                if (!needsUpdate) {
                    LOG.debug("Reconcile matched local state for session " + currentSessionId + " (" + localMessages.size() + " msgs)");
                    return false;
                }

                if (state.isBusy()) {
                    LOG.info("Session became busy during reconcile, discarding server snapshot: " + currentSessionId);
                    return false;
                }

                LOG.info("Reconcile updating session " + currentSessionId + ": local=" + localMessages.size()
                        + " msgs, server=" + parsedMessages.size() + " msgs");
                String existingError = state.getError();
                OpencodeSession.Message trailingError = null;
                if (!localMessages.isEmpty() && localMessages.get(localMessages.size() - 1).type == OpencodeSession.Message.Type.ERROR) {
                    trailingError = localMessages.get(localMessages.size() - 1);
                }
                if (trailingError != null) {
                    parsedMessages.add(trailingError);
                }
                if (existingError != null && !existingError.isBlank()) {
                    state.setError(existingError);
                } else {
                    state.setError(null);
                }
                state.replaceMessages(parsedMessages);
                restoreTokenUsage();
                callbackFacade.notifyMessageUpdate(state.getMessages());
                return true;
            } catch (Exception e) {
                LOG.warn("Reconcile failed for session " + state.getSessionId() + ": " + e.getMessage());
                return false;
            }
        });
    }

    private OpencodeSession.Message patchMatchingUserMessage(JsonObject historyMessage) {
        if (!historyMessage.has("type") || !"user".equals(historyMessage.get("type").getAsString())) {
            return null;
        }
        if (!historyMessage.has("uuid") || historyMessage.get("uuid").isJsonNull()) {
            return null;
        }

        String historyContent = extractMessageContentForMatching(historyMessage);
        if (historyContent == null || historyContent.isEmpty()) {
            return null;
        }

        String uuid = historyMessage.get("uuid").getAsString();
        List<OpencodeSession.Message> localMessages = state.getMessagesReference();
        for (int i = localMessages.size() - 1; i >= 0; i--) {
            OpencodeSession.Message localMsg = localMessages.get(i);
            if (localMsg.type != OpencodeSession.Message.Type.USER) {
                continue;
            }
            synchronized (localMsg) {
                if (localMsg.raw != null && localMsg.raw.has("uuid") && !localMsg.raw.get("uuid").isJsonNull()) {
                    continue;
                }
                if (!historyContent.equals(localMsg.content)) {
                    continue;
                }

                if (localMsg.raw == null) {
                    localMsg.raw = createDefaultUserRaw(localMsg.content);
                }
                localMsg.raw.addProperty("uuid", uuid);
            }
            return localMsg;
        }

        return null;
    }

    static JsonObject createDefaultUserRaw(String content) {
        JsonObject raw = new JsonObject();
        JsonObject message = new JsonObject();
        JsonArray contentArray = new JsonArray();
        JsonObject textBlock = new JsonObject();
        textBlock.addProperty("type", "text");
        textBlock.addProperty("text", content != null ? content : "");
        contentArray.add(textBlock);
        message.add("content", contentArray);
        raw.add("message", message);
        return raw;
    }

    private OpencodeSession.Message findLatestUnresolvedUserMessage() {
        List<OpencodeSession.Message> messages = state.getMessagesReference();
        for (int i = messages.size() - 1; i >= 0; i--) {
            OpencodeSession.Message message = messages.get(i);
            if (message.type != OpencodeSession.Message.Type.USER) {
                continue;
            }
            if (message.content == null || message.content.isEmpty() || "[tool_result]".equals(message.content)) {
                continue;
            }
            if (message.raw == null) {
                return message;
            }
            if (!message.raw.has("uuid") || message.raw.get("uuid").isJsonNull()) {
                return message;
            }
        }
        return null;
    }

    String extractMessageContentForMatching(JsonObject msg) {
        if (!msg.has("message") || !msg.get("message").isJsonObject()) {
            return null;
        }
        JsonObject message = msg.getAsJsonObject("message");
        if (!message.has("content")) {
            return null;
        }

        JsonElement contentElement = message.get("content");
        if (contentElement.isJsonPrimitive()) {
            return contentElement.getAsString();
        }

        if (contentElement.isJsonArray()) {
            JsonArray contentArray = contentElement.getAsJsonArray();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < contentArray.size(); i++) {
                JsonElement element = contentArray.get(i);
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject block = element.getAsJsonObject();
                if (block.has("type") && "text".equals(block.get("type").getAsString()) && block.has("text")) {
                    if (sb.length() > 0) {
                        sb.append("\n");
                    }
                    sb.append(block.get("text").getAsString());
                }
            }
            return sb.toString();
        }

        return null;
    }

    /**
     * 恢复历史会话的上下文用量环。
     *
     * <p>对应 vscode 插件 {@code OpenCodeSession.republishUsageFromHistory()}：
     * 在 state 里已经装好解析后的消息之后，从最后一条带用量的助手消息重推一次
     * used/max。没有历史用量则什么都不推，让前端保持原样，而不是把 0 当成真值。</p>
     *
     * <p>取值走 {@code state.getMessages()}（{@link OpencodeSession.Message#raw} 层），
     * 因为 opencode 的 token 快照位于 {@code raw.tokens}；早期版本误传
     * {@link OpenCodeMessageConverter} 的外层对象（用量埋在 {@code raw} 里），
     * 导致 {@code findLastUsageFromRawMessages} 恒为 null、用量环永远显示 0%。</p>
     */
    private void restoreTokenUsage() {
        try {
            JsonObject lastUsage = TokenUsageUtils.findLastUsageFromSessionMessages(
                    state.getMessages(), state.getProvider());
            if (lastUsage == null) {
                return;
            }

            int usedTokens = TokenUsageUtils.extractContextTokens(lastUsage, state.getProvider());
            int fallbackMaxTokens = SettingsHandler.getModelContextLimit(
                    state.getProvider(), state.getModel());
            int maxTokens = TokenUsageUtils.extractMaxTokens(lastUsage, fallbackMaxTokens);
            usageDisplay.show(usedTokens, maxTokens);
            LOG.debug("Restored token usage from history: " + usedTokens + " / " + maxTokens);
        } catch (Exception e) {
            LOG.warn("Failed to extract token usage from history: " + e.getMessage());
        }
    }

    /**
     * 磁盘分页：把更早的一页历史前插到本会话的转录开头。
     *
     * <p>归属只看会话自己：事件用会话的 adapter 投递，adapter 带 tab 身份，
     * 后到的响应不会被写进用户后来切到的那个 tab。重复点击与过期响应由历史
     * 窗口的 generation 拦截。</p>
     */
    public CompletableFuture<Void> loadEarlierPage() {
        final String sessionId = state.getSessionId();
        if (sessionId == null) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.runAsync(() -> {
            Integer generation = historyWindow.beginEarlier();
            if (generation == null) {
                // 已有请求在飞 / 没有更早的页：重推状态，让按钮不会卡在 loading。
                publishHistoryWindow(sessionId);
                return;
            }
            publishHistoryWindow(sessionId);
            try {
                SessionProviderRouter.MessagePage page = historyAccess.getProviderSessionMessagePage(
                        state.getProvider(),
                        sessionId,
                        state.getCwd(),
                        historyWindow.getPageSize(),
                        historyWindow.getEarlierCursor(),
                        null,
                        null);
                if (!historyWindow.isCurrent(generation)) {
                    return;
                }
                if (page.messages().isEmpty()) {
                    // 服务端把这一页过滤成空：没有更早的内容了。
                    historyWindow.finishEarlier(generation, 0, 0, null, false);
                    return;
                }
                List<OpencodeSession.Message> older = new ArrayList<>();
                for (JsonObject json : page.messages()) {
                    OpencodeSession.Message message = messageParser.parseServerMessage(json);
                    if (message != null) {
                        older.add(message);
                    }
                }
                if (!historyWindow.isCurrent(generation)) {
                    return;
                }
                if (!sessionId.equals(state.getSessionId())) {
                    // 会话本身已换绑：不要把旧页前插到新转录。
                    historyWindow.failEarlier(generation);
                    return;
                }
                if (older.isEmpty()) {
                    historyWindow.finishEarlier(generation, 0, 0, null, false);
                    return;
                }
                state.prependMessages(older);
                if (transcriptLog != null) {
                    // The same page lands in the ledger, in the past direction.
                    transcriptLog.prependEngineEntries(page.records(), page.hasEarlier());
                }
                callbackFacade.notifyMessagesPrepended(
                        MessageJsonConverter.convertMessagesToJson(older));
                historyWindow.finishEarlier(
                        generation,
                        older.size(),
                        countUserTurns(page.messages()),
                        page.nextCursor(),
                        page.hasEarlier());
            } catch (Exception e) {
                LOG.warn("Failed to load an earlier history page: " + e.getMessage());
                historyWindow.failEarlier(generation);
            } finally {
                if (historyWindow.isCurrent(generation)) {
                    publishHistoryWindow(sessionId);
                }
            }
        });
    }

    /** 把本 tab 的历史窗口状态推给 webview（{@code history.window}）。 */
    public void publishHistoryWindow() {
        publishHistoryWindow(state.getSessionId());
    }

    private void publishHistoryWindow(String sessionId) {
        callbackFacade.notifyHistoryWindow(historyWindow.snapshot(sessionId).toString());
    }

    /**
     * 统计整个会话的用户回合数，供「还有 N 轮」这类文案使用。
     *
     * <p>用 {@code type=user} 过滤翻页，而不是拉全量：一个 1000+ 条消息的
     * 会话只有十几个 user 记录。服务端的坑是过滤页即使已经到底，
     * {@code nextCursor} 仍可能非空，所以终止条件是某页返回 0 条。</p>
     */
    private void requestUserTurnTotal(String provider, String sessionId, String cwd) {
        int generation = historyWindow.getGeneration();
        int total = 0;
        String cursor = null;
        try {
            for (int pageIndex = 0; pageIndex < USER_TURN_PAGE_LIMIT; pageIndex++) {
                SessionProviderRouter.MessagePage page = historyAccess.getProviderSessionMessagePage(
                        provider,
                        sessionId,
                        cwd,
                        SessionProviderRouter.FIRST_PAGE_SIZE,
                        cursor,
                        "user",
                        null);
                if (page.messages().isEmpty()) {
                    break;
                }
                total += page.messages().size();
                cursor = page.nextCursor();
                if (cursor == null || cursor.isEmpty()) {
                    break;
                }
            }
        } catch (Exception e) {
            // 只影响文案：拿不到精确总数就保持 null，不编造轮数。
            LOG.debug("Failed to count user turns for " + sessionId + ": " + e.getMessage());
            return;
        }
        if (!historyWindow.isCurrent(generation) || !sessionId.equals(state.getSessionId())) {
            return;
        }
        historyWindow.setTotalTurns(total);
        publishHistoryWindow(sessionId);
    }

    /** 一页转录里的用户回合数（{@code type=user}，工具结果条不算回合）。 */
    private static int countUserTurns(List<JsonObject> messages) {
        int turns = 0;
        for (JsonObject message : messages) {
            if (message != null && message.has("type") && !message.get("type").isJsonNull()
                    && "user".equals(message.get("type").getAsString())) {
                turns += 1;
            }
        }
        return turns;
    }

    private void sleep(long delayMs) {
        if (delayMs <= 0) {
            return;
        }
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
