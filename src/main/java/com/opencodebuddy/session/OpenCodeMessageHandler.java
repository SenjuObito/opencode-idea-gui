package com.opencodebuddy.session;

import com.opencodebuddy.handler.provider.ModelProviderHandler;
import com.opencodebuddy.permission.PermissionRequest;
import com.opencodebuddy.provider.common.MessageCallback;
import com.opencodebuddy.provider.common.SDKResult;
import com.opencodebuddy.session.OpencodeSession.Message;
import com.opencodebuddy.transcript.TranscriptLog;
import com.opencodebuddy.transcript.TranscriptRecord;
import com.opencodebuddy.util.UsageCostCalculator;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.intellij.openapi.diagnostic.Logger;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * OpenCode message callback handler.
 *
 * <p>Processes the Claude-compatible message events produced by
 * {@link OpenCodeMarkerParser} from the daemon's opencode marker stream:
 * streaming text/thinking deltas, assistant/user/tool messages, usage,
 * session ids, plus opencode-specific permission/question/todo/revert
 * passthrough events.</p>
 */
public class OpenCodeMessageHandler implements MessageCallback {

    private static final Logger LOG = Logger.getInstance(OpenCodeMessageHandler.class);

    private final SessionState state;
    private final CallbackHandler callbackHandler;
    private final MessageMerger messageMerger = new MessageMerger();
    /**
     * Shadow ledger fed by the record-level facts. It runs beside the legacy
     * state and never drives the UI; its only consumer is the difference
     * report at turn end (migration step 2).
     */
    private final TranscriptLog transcriptLog;

    /** Wakes the tab's stage publisher after a ledger mutation. */
    private volatile Runnable transcriptFactListener;

    /** Stable ledger row id for the running compaction card. */
    private String compactionRecordID;

    /** Content accumulator for the current assistant message. */
    private final StringBuilder assistantContent = new StringBuilder();

    /** Current assistant message object being processed. */
    private Message currentAssistantMessage = null;

    /**
     * Streaming segment activity tracking (session-scoped).
     * Tool calls act as segment boundaries: subsequent text or thinking deltas
     * will open a new block at the tail instead of merging backward into
     * blocks that preceded the tools.
     */
    private volatile boolean textSegmentActive = false;
    private volatile boolean thinkingSegmentActive = false;

    private boolean isStreaming = false;
    private boolean streamEndedThisTurn = false;
    /** Engine turn identity this handler is currently settling. */
    private String activeTurnID;

    /**
     * Whether the current host turn already reached its terminal. A turn
     * settles once: [TURN_END], error fallback and completion fallback all
     * converge here instead of each emitting a separate terminal.
     */
    private boolean turnSettled = false;
    /** First positive durable-seq turn id observed during the current stream. */
    private volatile long currentTurnEngineId = -1L;
    /** Daemon turn ids already settled (or retired by a host settlement). */
    private static final int MAX_SETTLED_ENGINE_TURNS = 256;
    private final Set<Long> settledEngineTurnIds = new LinkedHashSet<>();
    private final Deque<Long> settledEngineTurnOrder = new ArrayDeque<>();

    /** Engine-provided turn id of the newest delivered line. */
    private volatile long engineTurnId = -1L;
    /** Engine-provided sequence of the newest delivered line, for observation. */
    private volatile long lastEngineSeq = -1L;
    /** Count of skipped sequence numbers seen so far (diagnostic only). */
    private volatile long sequenceGapCount = 0L;

    public OpenCodeMessageHandler(SessionState state, CallbackHandler callbackHandler) {
        this(state, callbackHandler, null);
    }

    public OpenCodeMessageHandler(
            SessionState state,
            CallbackHandler callbackHandler,
            com.opencodebuddy.transcript.TranscriptLog transcriptLog
    ) {
        this.state = state;
        this.callbackHandler = callbackHandler;
        this.transcriptLog = transcriptLog;
    }

    /**
     * Register the tab's sink for "a record fact changed the ledger".
     *
     * <p>Kept separate from construction because the router owns the output
     * pipeline and attaches it after the handler exists.</p>
     */
    public void setTranscriptFactListener(Runnable listener) {
        this.transcriptFactListener = listener;
    }

    private void notifyTranscriptFact() {
        Runnable listener = transcriptFactListener;
        if (listener != null) {
            listener.run();
        }
    }

    @Override
    public synchronized void onMessage(String type, String content) {
        LOG.debug("OpenCodeMessageHandler.onMessage: type=" + type
                + ", content length=" + (content != null ? content.length() : 0));

        switch (type) {
            // Record-level facts (transcript protocol v1). The ledger consumes
            // these; the legacy handlers below still own the current UI path
            // until the shadow phase is over.
            case "record" -> handleRecord(content);
            case "part" -> handlePart(content);
            case "part_delta" -> handlePartDelta(content);
            case "record_removed" -> handleRecordRemoved(content);
            case "turn_start" -> handleTurnStart(content);
            case "assistant" -> handleAssistantMessage(content);
            case "user" -> handleUserMessage(content);
            case "session_id" -> handleSessionId(content);
            case "stream_start" -> handleStreamStart();
            case "stream_end" -> handleStreamEnd();
            case "thinking_delta" -> handleThinkingDelta(content);
            case "content_delta", "content" -> handleContentDelta(content);
            case "status" -> {
                if (content != null && !content.trim().isEmpty()) {
                    callbackHandler.notifyStatusMessage(content);
                }
            }
            case "retry_status" -> handleRetryStatus(content);
            case "turn_error" -> handleTurnError(content);
            case "node_log" -> {
                if (content != null && !content.isBlank()) {
                    callbackHandler.notifyNodeLog(content);
                }
            }
            case "usage" -> handleUsage(content);
            case "message_start", "message_end", "block_reset", "tool_result" -> {
                resetStreamingAccumulator();
            }
            case "permission_request" -> handlePermissionRequest(content);
            case "permission_closed" -> handlePermissionClosed(content);
            case "question_request" -> handleQuestionRequest(content);
            case "question_closed" -> handleQuestionClosed(content);
            case "todo_updated" -> handleTodoUpdated(content);
            case "subagent_status" -> handleSubagentStatus(content);
            case "session_title" -> handleSessionTitle(content);
            case "revert_state" -> handleRevertState(content);
            case "message_removed" -> handleMessagesRemoved(content);
            case "turn_end" -> handleTurnEnd(content);
            case "session_compact_result" -> handleSessionCompactResult(content);
            case "compaction_started" -> handleCompactionStarted(content);
            case "compaction_delta" -> handleCompactionDelta(content);
            case "compaction_ended" -> handleCompactionEnded(content);
            case "compaction_failed" -> handleCompactionFailed(content);
            default -> LOG.debug("OpenCodeMessageHandler: Unhandled message type: " + type);
        }
    }

    @Override
    public synchronized void onError(String error) {
        if (state.isTurnAborted() || isAbortSignal(error)) {
            // Stop was pressed. The daemon reports it as a failed request
            // ("User interrupted") and v2 also emits a step failure
            // ("Step interrupted"); neither belongs in the transcript.
            LOG.info("[OpenCode] ignoring error after user abort: " + error);
            finishAbortedTurn();
            return;
        }
        if (!acceptHostTerminal(null)) {
            LOG.debug("[OpenCode] ignoring duplicate/old error terminal: " + error);
            return;
        }
        isStreaming = false;
        streamEndedThisTurn = true;
        state.setError(error);
        state.setBusy(false);
        state.setLoading(false);
        state.updateLastModifiedTime();

        LOG.info("[OpenCode] message handler onError: " + error);
        state.replaceLastErrorMessage(error);
        state.clearLiveAssistant();
        resetStreamingAccumulator();

        callbackHandler.notifyStreamEnd();
        callbackHandler.notifyMessageUpdate(state.getMessages());
        callbackHandler.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
        completeAcceptedTerminal(null, TranscriptRecord.Status.ERROR, syntheticTerminalJson("error"));
    }

    /**
     * End an aborted turn silently: clear the running state and the stream
     * accumulators, but write no error and no transcript row.
     *
     * <p>Kept separate from {@link #onComplete} because the abort can surface
     * through either entry point and both must leave the same state.</p>
     */
    private synchronized void finishAbortedTurn() {
        if (!acceptHostTerminal(null)) {
            return;
        }
        isStreaming = false;
        streamEndedThisTurn = true;
        state.setBusy(false);
        state.setLoading(false);
        state.setError(null);
        state.updateLastModifiedTime();
        state.clearLiveAssistant();
        resetStreamingAccumulator();
        callbackHandler.notifyStreamEnd();
        callbackHandler.notifyMessageUpdate(state.getMessages());
        callbackHandler.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
        completeAcceptedTerminal(null, TranscriptRecord.Status.ABORTED, syntheticTerminalJson("aborted"));
    }

    /**
     * Begin the host-owned turn on this session when a send is accepted.
     *
     * <p>The handler owns the engine-side terminal gate for that turn. Starting
     * a new turn retires any previous engine id so a late terminal from it is
     * rejected instead of settling the new turn.</p>
     */
    public synchronized void beginHostTurn() {
        if (!turnSettled) {
            rememberSettledEngineTurn(currentTurnEngineId);
            rememberSettledEngineTurn(engineTurnId);
        }
        isStreaming = false;
        streamEndedThisTurn = false;
        activeTurnID = null;
        currentTurnEngineId = -1L;
        engineTurnId = -1L;
        turnSettled = false;
        resetStreamingAccumulator();
        state.clearTurnAborted();
    }

    /**
     * Host-initiated terminal (interrupt, permission denial, send failure,
     * daemon restart). It converges through the same single settlement gate as
     * the daemon markers, so only the first terminal can clear the turn.
     */
    public synchronized boolean settleHostTurn(String reason) {
        if (!acceptHostTerminal(null)) {
            return false;
        }
        String normalizedReason = reason != null && !reason.isBlank() ? reason : "aborted";
        if (isAbortReason(normalizedReason)) {
            state.markTurnAborted();
        }
        isStreaming = false;
        streamEndedThisTurn = true;
        state.setBusy(false);
        state.setLoading(false);
        state.updateLastModifiedTime();
        state.clearLiveAssistant();
        resetStreamingAccumulator();
        callbackHandler.notifyStreamEnd();
        callbackHandler.notifyMessageUpdate(state.getMessages());
        callbackHandler.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
        completeAcceptedTerminal(
                null,
                settleStatusForReason(normalizedReason, state.getError()),
                syntheticTerminalJson(normalizedReason));
        return true;
    }

    private static boolean isAbortReason(String reason) {
        if (reason == null) {
            return false;
        }
        String value = reason.trim().toLowerCase(java.util.Locale.ROOT);
        return "aborted".equals(value)
                || "abort".equals(value)
                || "interrupted".equals(value)
                || "cancelled".equals(value)
                || "canceled".equals(value)
                || "permission_denied".equals(value);
    }

    private static TranscriptRecord.Status settleStatusForReason(String reason, String error) {
        if (reason == null) {
            return error != null ? TranscriptRecord.Status.ERROR : TranscriptRecord.Status.COMPLETE;
        }
        String value = reason.trim().toLowerCase(java.util.Locale.ROOT);
        if (isAbortReason(value) || "daemon_restart".equals(value) || "timeout".equals(value)) {
            return TranscriptRecord.Status.ABORTED;
        }
        if ("error".equals(value) || "failed".equals(value)) {
            return TranscriptRecord.Status.ERROR;
        }
        return TranscriptRecord.Status.COMPLETE;
    }

    private static String syntheticTerminalJson(String reason) {
        JsonObject payload = new JsonObject();
        payload.addProperty("reason", reason);
        return payload.toString();
    }

    /**
     * First-wins gate for the session turn terminal.
     *
     * <p>An already-settled turn is rejected, and when the terminal names an
     * engine turn id, that id must not already be settled nor disagree with the
     * turn currently running. This keeps a late terminal from an older turn
     * from clearing a newer turn on the same session.</p>
     */
    private boolean acceptHostTerminal(Long daemonEngineTurnId) {
        if (turnSettled) {
            return false;
        }
        if (daemonEngineTurnId != null && daemonEngineTurnId > 0) {
            if (settledEngineTurnIds.contains(daemonEngineTurnId)) {
                return false;
            }
            if (currentTurnEngineId > 0 && currentTurnEngineId != daemonEngineTurnId) {
                return false;
            }
            currentTurnEngineId = daemonEngineTurnId;
        }
        turnSettled = true;
        rememberSettledEngineTurn(daemonEngineTurnId == null ? -1L : daemonEngineTurnId);
        rememberSettledEngineTurn(engineTurnId);
        rememberSettledEngineTurn(currentTurnEngineId);
        return true;
    }

    private void rememberSettledEngineTurn(long engineTurnId) {
        if (engineTurnId <= 0 || settledEngineTurnIds.contains(engineTurnId)) {
            return;
        }
        settledEngineTurnIds.add(engineTurnId);
        settledEngineTurnOrder.addLast(engineTurnId);
        while (settledEngineTurnOrder.size() > MAX_SETTLED_ENGINE_TURNS) {
            settledEngineTurnIds.remove(settledEngineTurnOrder.removeFirst());
        }
    }

    /**
     * Settle the ledger and hand the one terminal to the tab adapter.
     *
     * <p>The adapter flushes the final transcript stage synchronously before
     * publishing {@code turn.ended}; this method only records the host fact
     * and asks for the terminal.</p>
     */
    private void completeAcceptedTerminal(
            String ledgerTurnFallback,
            TranscriptRecord.Status status,
            String adapterTerminalJson) {
        if (transcriptLog != null) {
            String ledgerTurnID = activeTurnID != null && !activeTurnID.isBlank()
                    ? activeTurnID : ledgerTurnFallback;
            transcriptLog.settleTurn(ledgerTurnID, status, System.currentTimeMillis());
            notifyTranscriptFact();
        }
        activeTurnID = null;
        callbackHandler.notifyTurnEnd(adapterTerminalJson);
        reportTranscriptDiff();
    }

    /**
     * Whether an error text is the engine's way of saying "the user stopped".
     *
     * <p>The flag on {@link SessionState} is authoritative for a stop pressed in
     * this window; the text check covers an abort issued elsewhere (another
     * client, a server-side cancel) and late events from an older bridge.</p>
     */
    private static boolean isAbortSignal(String message) {
        if (message == null) {
            return false;
        }
        String trimmed = message.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        return lower.equals("aborted")
                || lower.equals("abort")
                || lower.equals("user interrupted")
                || lower.equals("step interrupted")
                || lower.equals("messageabortederror")
                || lower.contains("messageabortederror")
                || lower.contains("user interrupted")
                || lower.contains("step interrupted");
    }

    /**
     * Whether a `[TURN_ERROR]` payload is the server's abort echo.
     *
     * <p>v2 sends {@code {kind:"aborted", message:"Step interrupted"}}; the
     * message text is localized on some servers, so the machine-readable
     * {@code kind}/{@code type} is checked first.</p>
     */
    private static boolean isAbortPayload(String jsonContent) {
        if (jsonContent == null || jsonContent.isBlank()) {
            return false;
        }
        try {
            JsonObject payload = com.google.gson.JsonParser.parseString(jsonContent.trim()).getAsJsonObject();
            String kind = stringOrNull(payload, "kind");
            if (kind == null) {
                kind = stringOrNull(payload, "type");
            }
            if (kind != null && "aborted".equalsIgnoreCase(kind)) {
                return true;
            }
            if (payload.has("error") && payload.get("error").isJsonObject()) {
                String nested = stringOrNull(payload.getAsJsonObject("error"), "type");
                if (nested != null && "aborted".equalsIgnoreCase(nested)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            // Not JSON — the message-text check is the only signal.
        }
        return false;
    }

    @Override
    public synchronized void onComplete(SDKResult result) {
        if (!acceptHostTerminal(null)) {
            return;
        }
        boolean streamEndedBeforeComplete = streamEndedThisTurn;
        boolean wasStreaming = isStreaming;

        isStreaming = false;
        streamEndedThisTurn = true;
        state.setBusy(false);
        state.setLoading(false);
        state.updateLastModifiedTime();

        if (wasStreaming && !streamEndedBeforeComplete) {
            LOG.warn("OpenCode onComplete called without prior stream_end; forcing stream cleanup");
            callbackHandler.notifyMessageUpdate(state.getMessages());
            callbackHandler.notifyStreamEnd();
        }
        state.clearLiveAssistant();
        resetStreamingAccumulator();
        callbackHandler.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());

        String reason = state.isTurnAborted()
                ? "aborted"
                : state.getError() != null ? "error" : "completed";
        completeAcceptedTerminal(
                null,
                settleStatusForReason(reason, state.getError()),
                syntheticTerminalJson(reason));
    }

    // ===== Record-level facts (transcript ledger) =====

    /**
     * Envelope identity of the line being delivered.
     *
     * <p>Observed only for now: a gap is logged, never acted on. The ledger
     * rebuild decision belongs to the sync layer, and inferring a gap from a
     * counter during the shadow phase would be exactly the kind of guess this
     * contract removes.</p>
     */
    public synchronized void setStreamIdentity(Long turnId, Long seq) {
        if (turnId != null && turnId > 0) {
            engineTurnId = turnId;
            if (!turnSettled
                    && currentTurnEngineId <= 0
                    && !settledEngineTurnIds.contains(turnId)) {
                currentTurnEngineId = turnId;
            }
        }
        if (seq == null || seq < 0) {
            return;
        }
        long previous = lastEngineSeq;
        if (previous >= 0 && seq > previous + 1) {
            sequenceGapCount += seq - previous - 1;
            LOG.debug("[Transcript] engine sequence advanced " + previous + " -> " + seq);
        } else if (previous >= 0 && seq <= previous) {
            LOG.debug("[Transcript] engine sequence repeated " + previous + " -> " + seq);
        }
        lastEngineSeq = seq;
    }

    public long engineTurnId() {
        return engineTurnId;
    }

    public long sequenceGapCount() {
        return sequenceGapCount;
    }

    /**
     * The daemon named the prompt turn before the engine answered. Move the
     * host's provisional prompt row to that identity, preserving its content.
     */
    private void handleTurnStart(String jsonContent) {
        if (jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        try {
            JsonObject payload = com.google.gson.JsonParser.parseString(jsonContent.trim()).getAsJsonObject();
            String requestId = stringOrNull(payload, "requestId");
            String turnID = stringOrNull(payload, "turnID");
            if (turnID == null || turnID.isBlank()) {
                return;
            }
            activeTurnID = turnID;
            if (transcriptLog == null) {
                return;
            }
            transcriptLog.beginTurn(turnID);
            if (requestId == null || requestId.isBlank()) {
                return;
            }
            if (transcriptLog.adoptPendingUserMessage(requestId, turnID)) {
                notifyTranscriptFact();
            }
        } catch (Exception e) {
            LOG.debug("[Transcript] malformed turn-start fact: " + e.getMessage());
        }
    }

    private void handleRecord(String jsonContent) {
        if (transcriptLog == null || jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        try {
            JsonObject payload = com.google.gson.JsonParser.parseString(jsonContent.trim()).getAsJsonObject();
            JsonObject record = payload.has("record") && payload.get("record").isJsonObject()
                    ? payload.getAsJsonObject("record") : null;
            if (record == null) {
                return;
            }
            // The ledger attributes a record to the turn the engine named on
            // the envelope. The engine's own record body does not repeat it.
            if (!record.has("turnId") && engineTurnId > 0) {
                record.addProperty("turnId", engineTurnId);
            }
            String recordRole = stringOrNull(record, "role");
            String recordTurnID = stringOrNull(record, "turnID");
            if (recordTurnID == null && record.has("turnId") && !record.get("turnId").isJsonNull()) {
                recordTurnID = record.get("turnId").getAsString();
            }
            // Engines without `[TURN_START]` still get turn scoping: their
            // first streaming assistant row opens the turn.
            if ("assistant".equals(recordRole) && recordTurnID != null
                    && "streaming".equals(stringOrNull(record, "status"))) {
                transcriptLog.beginTurn(recordTurnID);
            }
            // The engine's first user record of a send retires the host's
            // provisional row. Chat is serial per tab, so it is the oldest
            // unconfirmed prompt; no text matching is involved.
            if ("user".equals(recordRole)) {
                String recordId = stringOrNull(record, "id");
                if (recordId != null) {
                    transcriptLog.confirmPendingUserMessage(recordId);
                }
            }
            transcriptLog.upsert(record);
            notifyTranscriptFact();
        } catch (Exception e) {
            LOG.debug("[Transcript] malformed record fact: " + e.getMessage());
        }
    }

    private void handlePart(String jsonContent) {
        if (transcriptLog == null || jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        try {
            JsonObject payload = com.google.gson.JsonParser.parseString(jsonContent.trim()).getAsJsonObject();
            JsonObject part = payload.has("part") && payload.get("part").isJsonObject()
                    ? payload.getAsJsonObject("part") : null;
            if (part == null) {
                return;
            }
            String owner = stringOrNull(payload, "messageID");
            if (owner == null) {
                owner = stringOrNull(part, "messageID");
            }
            if (owner == null) {
                return;
            }
            transcriptLog.mergePart(owner, part);
            notifyTranscriptFact();
        } catch (Exception e) {
            LOG.debug("[Transcript] malformed part fact: " + e.getMessage());
        }
    }

    private void handlePartDelta(String jsonContent) {
        if (transcriptLog == null || jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        try {
            JsonObject payload = com.google.gson.JsonParser.parseString(jsonContent.trim()).getAsJsonObject();
            String messageID = stringOrNull(payload, "messageID");
            if (messageID == null || messageID.isBlank()) {
                return;
            }
            String partID = stringOrNull(payload, "partID");
            String kind = stringOrNull(payload, "kind");
            String text = stringOrNull(payload, "text");
            if (text == null || text.isEmpty()) {
                return;
            }
            transcriptLog.appendDelta(messageID, partID, kind != null ? kind : "text", text);
            notifyTranscriptFact();
        } catch (Exception e) {
            LOG.debug("[Transcript] malformed part delta fact: " + e.getMessage());
        }
    }

    private void handleRecordRemoved(String jsonContent) {
        if (transcriptLog == null || jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        try {
            JsonObject payload = com.google.gson.JsonParser.parseString(jsonContent.trim()).getAsJsonObject();
            if (!payload.has("messageIDs") || !payload.get("messageIDs").isJsonArray()) {
                return;
            }
            JsonArray ids = payload.getAsJsonArray("messageIDs");
            Set<String> removed = new LinkedHashSet<>();
            for (JsonElement element : ids) {
                if (element.isJsonPrimitive()) {
                    removed.add(element.getAsString());
                }
            }
            transcriptLog.remove(removed);
            notifyTranscriptFact();
        } catch (Exception e) {
            LOG.debug("[Transcript] malformed removal fact: " + e.getMessage());
        }
    }

    /**
     * Shadow comparison: the ledger against the legacy list, keyed by the
     * engine's own message id.
     *
     * <p>Legacy tool results are synthetic user rows with no engine id, so they
     * are excluded here on purpose — the point is to compare engine messages,
     * not display rows.</p>
     */
    private void reportTranscriptDiff() {
        if (transcriptLog == null) {
            return;
        }
        try {
            Set<String> legacyIds = legacyEngineIds(state.getMessages());
            TranscriptLog.Diff diff = transcriptLog.compareIds(legacyIds);
            if (diff.isClean()) {
                LOG.debug("[TranscriptDiff] clean: " + diff.describe());
            } else {
                LOG.info("[TranscriptDiff] " + diff.describe()
                        + ", missingInLegacy=" + firstFew(diff.missingInLegacy())
                        + ", extraInLegacy=" + firstFew(diff.extraInLegacy())
                        + ", orphanHeaders=" + firstFew(diff.orphans()));
            }
        } catch (Exception e) {
            LOG.debug("[TranscriptDiff] comparison failed: " + e.getMessage());
        }
    }

    private static Set<String> legacyEngineIds(List<Message> messages) {
        Set<String> ids = new LinkedHashSet<>();
        if (messages == null) {
            return ids;
        }
        for (Message message : messages) {
            if (message == null || message.raw == null) {
                continue;
            }
            String id = stringOrNull(message.raw, "id");
            if (id == null || id.isBlank()) {
                id = stringOrNull(message.raw, "uuid");
            }
            if (id != null && !id.isBlank()) {
                ids.add(id);
            }
        }
        return ids;
    }

    private static String firstFew(Set<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return "[]";
        }
        StringBuilder out = new StringBuilder("[");
        int count = 0;
        for (String id : ids) {
            if (count > 0) {
                out.append(", ");
            }
            out.append(id);
            if (++count >= 5) {
                out.append(", …");
                break;
            }
        }
        return out.append("]").toString();
    }

    // ===== Message events =====

    private void handleAssistantMessage(String jsonContent) {
        try {
            com.google.gson.Gson gson = new com.google.gson.Gson();
            com.google.gson.JsonObject msgJson = gson.fromJson(jsonContent, com.google.gson.JsonObject.class);

            Message parsed = parseServerMessage(msgJson, Message.Type.ASSISTANT);
            if (parsed == null) {
                LOG.debug("OpenCode assistant message filtered out");
                return;
            }

            if (currentAssistantMessage != null) {
                com.google.gson.JsonObject mergedRaw = messageMerger.mergeAssistantMessage(
                        currentAssistantMessage.raw, parsed.raw);
                currentAssistantMessage.raw = mergedRaw;
                String fullText = extractMessageContent(mergedRaw);
                if (fullText != null && !fullText.isEmpty()) {
                    currentAssistantMessage.content = fullText;
                    assistantContent.setLength(0);
                    assistantContent.append(fullText);
                } else if (parsed.content != null && !parsed.content.isEmpty()) {
                    currentAssistantMessage.content = parsed.content;
                    assistantContent.setLength(0);
                    assistantContent.append(parsed.content);
                }
            } else {
                currentAssistantMessage = parsed;
                String fullText = extractMessageContent(parsed.raw);
                currentAssistantMessage.content = (fullText != null && !fullText.isEmpty())
                        ? fullText
                        : (parsed.content != null ? parsed.content : "");
                assistantContent.setLength(0);
                assistantContent.append(currentAssistantMessage.content);
                state.addMessage(parsed);
            }
            // The engine's current assistant is the draft of this turn. The
            // transport keeps it out of the confirmed window and sends it as
            // `live`, so the webview's streaming bubble is its only owner.
            state.setLiveAssistant(currentAssistantMessage);

            syncSegmentActivity(currentAssistantMessage.raw);

            callbackHandler.notifyMessageUpdate(state.getMessages());
        } catch (Exception e) {
            LOG.warn("Failed to parse assistant message: " + e.getMessage());
        }
    }

    private void handleUserMessage(String jsonContent) {
        try {
            com.google.gson.Gson gson = new com.google.gson.Gson();
            com.google.gson.JsonObject msgJson = gson.fromJson(jsonContent, com.google.gson.JsonObject.class);

            Message parsed = parseServerMessage(msgJson, Message.Type.USER);
            if (parsed == null) {
                LOG.debug("OpenCode user message filtered out");
                return;
            }

            if (!"[tool_result]".equals(parsed.content)) {
                resetStreamingAccumulator();
            } else {
                // tool_result closes any active text/thinking segment
                textSegmentActive = false;
                thinkingSegmentActive = false;
            }

            state.addMessage(parsed);
            callbackHandler.notifyMessageUpdate(state.getMessages());
        } catch (Exception e) {
            LOG.warn("Failed to parse user message: " + e.getMessage());
        }
    }

    private void handleSessionId(String sessionId) {
        if (sessionId != null && !sessionId.trim().isEmpty()) {
            state.setSessionId(sessionId.trim());
            callbackHandler.notifySessionIdReceived(sessionId.trim());
            LOG.info("Captured opencode session id: " + sessionId.trim());
        }
    }

    private void handleUsage(String jsonContent) {
        try {
            com.google.gson.Gson gson = new com.google.gson.Gson();
            com.google.gson.JsonObject usage = gson.fromJson(jsonContent, com.google.gson.JsonObject.class);
            if (usage == null) {
                return;
            }

            // opencode usage: {input_tokens, output_tokens, reasoning_tokens,
            // cache_read, cache_creation} — normalize to the Claude usage schema.
            int input = readInt(usage, "input_tokens");
            int output = readInt(usage, "output_tokens");
            int cacheRead = readInt(usage, "cache_read_input_tokens", "cache_read");
            int cacheCreation = readInt(usage, "cache_creation_input_tokens", "cache_creation");

            com.google.gson.JsonObject turnUsage = new com.google.gson.JsonObject();
            turnUsage.addProperty("input_tokens", input);
            turnUsage.addProperty("cache_creation_input_tokens", cacheCreation);
            turnUsage.addProperty("cache_read_input_tokens", cacheRead);
            turnUsage.addProperty("output_tokens", output + readInt(usage, "reasoning_tokens"));

            int usedTokens = input + cacheRead + cacheCreation;
            // Provider-aware lookup: the single-argument overload would skip the
            // user's custom windows and the live model catalog.
            int maxTokens = ModelProviderHandler.getModelContextLimit(
                    state.getProvider(), state.getModel());
            callbackHandler.notifyUsageUpdate(usedTokens, maxTokens);

            boolean updated = attachUsageToLastAssistant(turnUsage, usage);
            if (updated) {
                callbackHandler.notifyMessageUpdate(state.getMessages());
            } else {
                LOG.debug("OpenCode usage received but no assistant message to attach");
            }
        } catch (Exception e) {
            LOG.debug("Failed to parse OpenCode usage: " + e.getMessage());
        }
    }

    private boolean attachUsageToLastAssistant(com.google.gson.JsonObject turnUsage, com.google.gson.JsonObject usage) {
        java.util.List<Message> messages = state.getMessagesReference();
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message msg = messages.get(i);
            if (msg.type == Message.Type.ASSISTANT) {
                if (msg.raw == null) {
                    msg.raw = new com.google.gson.JsonObject();
                }
                msg.raw.add("turnUsage", turnUsage);
                if (usage != null && usage.has("cost") && !usage.get("cost").isJsonNull()) {
                    try {
                        double cost = usage.get("cost").getAsDouble();
                        if (cost > 0) {
                            msg.raw.addProperty("turnCostUsd", cost);
                        }
                    } catch (Exception ignored) {
                    }
                }
                if (!msg.raw.has("turnCostUsd")) {
                    Double turnCostUsd = UsageCostCalculator.calculateTurnCostUsd(
                            SessionProviderRouter.PROVIDER_ID, turnUsage, state.getModel());
                    if (turnCostUsd != null) {
                        msg.raw.addProperty("turnCostUsd", turnCostUsd);
                    }
                }
                return true;
            }
        }
        return false;
    }

    private static int readInt(JsonObject json, String... keys) {
        for (String key : keys) {
            if (json.has(key) && !json.get(key).isJsonNull()) {
                return Math.max(0, json.get(key).getAsInt());
            }
        }
        return 0;
    }

    // ===== opencode-specific events =====

    private void handlePermissionRequest(String jsonContent) {
        try {
            com.google.gson.Gson gson = new com.google.gson.Gson();
            JsonObject payload = gson.fromJson(jsonContent, JsonObject.class);
            if (payload == null) {
                return;
            }
            String permissionId = stringOrNull(payload, "permissionId");
            String toolName = stringOrNull(payload, "toolName");
            Map<String, Object> inputs = new HashMap<>();
            if (payload.has("inputs") && payload.get("inputs").isJsonObject()) {
                for (Map.Entry<String, com.google.gson.JsonElement> e
                        : payload.getAsJsonObject("inputs").entrySet()) {
                    if (e.getValue().isJsonPrimitive()) {
                        inputs.put(e.getKey(), e.getValue().getAsString());
                    }
                }
            }

            // opencode permission dialogs: permission ids (per_...) are consumed
            // by OpencodePermissionRegistry, keyed by the permissionId (channelId)
            // so the decision funnel in OpencodeSession can resolve the request.
            String channelId = permissionId != null ? permissionId : "";

            // The daemon maps opencode's {permission, patterns} onto
            // {tool: action, inputs: {command, patterns}}. The dialog's i18n
            // titles (permission.tools.*) use capitalized tool names like
            // "Read"/"Write", while opencode actions are lowercase like
            // "read"/"write". Without this mapping the title falls back to
            // "execute read" and the command box shows just the action word.
            Map<String, Object> dialogInputs = new HashMap<>(inputs);
            String dialogToolName = toolName;
            if (toolName != null) {
                String action = toolName.toLowerCase();
                if ("read".equals(action)) {
                    dialogToolName = "Read";
                } else if ("write".equals(action)) {
                    dialogToolName = "Write";
                } else if ("edit".equals(action)) {
                    dialogToolName = "Edit";
                } else if ("list".equals(action) || "glob".equals(action)) {
                    dialogToolName = "Glob";
                } else if ("grep".equals(action)) {
                    dialogToolName = "Grep";
                } else if ("bash".equals(action)) {
                    dialogToolName = "Bash";
                }
            }

            // The command box renders `command` (fallback: content/text); the
            // daemon put the action word there, which reads as "read". The
            // normalized payload's `description` is the joined resource
            // patterns (e.g. ".env" or a bash command) — the thing the user is
            // actually approving — so show that instead.
            String description = stringOrNull(payload, "description");
            if (description != null && !description.isBlank()) {
                dialogInputs.put("command", description);
            }

            // The session the prompt belongs to. Required: the dialog must be
            // shown for THIS session, never for whatever tab happens to be
            // active. Falls back to this handler's own session only because the
            // daemon may omit it in older payload shapes — and this handler is
            // already session-scoped, so that fallback cannot cross sessions.
            String payloadSessionId = stringOrNull(payload, "sessionId");
            String requestSessionId = (payloadSessionId != null && !payloadSessionId.isBlank())
                    ? payloadSessionId
                    : state.getSessionId();

            // Route through the shared permission pipeline: the callback adapter
            // forwards to PermissionHandler.showPermissionDialog, and the reply
            // is bridged back to opencode.replyPermission by the window.
            PermissionRequest request = new PermissionRequest(
                    channelId, requestSessionId, dialogToolName, dialogInputs, null, null);
            LOG.info("[OpenCode] permission requested: tool=" + toolName
                    + " permissionId=" + permissionId
                    + " session=" + (requestSessionId != null ? requestSessionId : "(none)"));

            // Capture the session/directory context for the reply — opencode's
            // reply endpoint is workspace-scoped, so the decision must be routed
            // with the directory that was active when the server asked.
            OpencodePermissionRegistry.register(
                    channelId,
                    requestSessionId,
                    state.getCwd());

            callbackHandler.notifyPermissionRequested(request);
        } catch (Exception e) {
            LOG.warn("Failed to parse permission request: " + e.getMessage());
        }
    }

    private void handlePermissionClosed(String jsonContent) {
        LOG.info("[OpenCode] permission closed: " + jsonContent);
        // Server resolved/aborted the request (timeout, session abort, another
        // client replied). Drop our registration so a late dialog decision
        // doesn't fire a reply at a dead request id.
        try {
            com.google.gson.Gson gson = new com.google.gson.Gson();
            JsonObject payload = gson.fromJson(jsonContent, JsonObject.class);
            if (payload != null) {
                OpencodePermissionRegistry.remove(stringOrNull(payload, "requestID"));
                OpencodePermissionRegistry.remove(stringOrNull(payload, "permissionId"));
            }
        } catch (Exception e) {
            LOG.warn("[OpenCode] permission closed parse failed: " + e.getMessage());
        }
        callbackHandler.notifyPromptClosed("permission", jsonContent);
    }

    private void handleQuestionRequest(String jsonContent) {
        LOG.info("[OpenCode] question requested (webview dialog): " + jsonContent);
        callbackHandler.notifyQuestionRequested(jsonContent);
    }

    private void handleQuestionClosed(String jsonContent) {
        LOG.info("[OpenCode] question closed: " + jsonContent);
        callbackHandler.notifyPromptClosed("question", jsonContent);
    }

    /**
     * The daemon's authoritative, session-scoped turn terminal ({@code [TURN_END]}).
     *
     * <p>Payload: {@code {"sessionId":"ses_…","turnId":1042,"reason":"…"}}.</p>
     *
     * <p>This is the signal that clears a session's running state, and it is
     * deliberately independent of "which session is on screen" and of whether a
     * {@code [STREAM_END]} ever arrived. Before it existed, the only guaranteed
     * terminal was the request's {@code done} ack — so an interrupted turn whose
     * server never replied left the spinner running for the full 180 s local
     * timeout, and a turn that ended while its tab was in the background could
     * not be cleared at all.</p>
     */
    private synchronized void handleTurnEnd(String jsonContent) {
        if (jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        try {
            JsonObject payload = com.google.gson.JsonParser.parseString(jsonContent.trim()).getAsJsonObject();
            String sessionId = stringOrNull(payload, "sessionId");
            String reason = stringOrNull(payload, "reason");
            String payloadTurnID = stringOrNull(payload, "turnID");
            Long daemonEngineTurnId = null;
            if (payload.has("turnId") && !payload.get("turnId").isJsonNull()) {
                if (payloadTurnID == null) {
                    payloadTurnID = payload.get("turnId").getAsString();
                }
                daemonEngineTurnId = parsePositiveLong(payload.get("turnId"));
            }
            String ownSessionId = state.getSessionId();
            // This handler already belongs to one session (it is fed by that
            // session's stream router), but the directory-scoped daemon stream
            // can carry a sibling session's terminal — never clear this one for it.
            if (sessionId != null && ownSessionId != null && !sessionId.equals(ownSessionId)) {
                LOG.debug("[OpenCode] Ignoring turn_end for another session: " + sessionId);
                return;
            }
            if (!acceptHostTerminal(daemonEngineTurnId)) {
                LOG.debug("[OpenCode] Ignoring duplicate/old turn_end: session=" + sessionId
                        + " turnId=" + daemonEngineTurnId + " reason=" + reason);
                return;
            }
            LOG.info("[OpenCode] turn ended: session=" + (sessionId != null ? sessionId : "(own)")
                    + " reason=" + (reason != null ? reason : "unknown")
                    + " turnId=" + (daemonEngineTurnId != null ? daemonEngineTurnId : "-"));

            // A terminal named `aborted` can also come from an abort issued
            // elsewhere (another client, a server-side cancel). Record it so
            // any late error echo for this turn is still suppressed.
            if ("aborted".equalsIgnoreCase(reason)) {
                state.markTurnAborted();
            }

            isStreaming = false;
            streamEndedThisTurn = true;
            state.setBusy(false);
            state.setLoading(false);
            state.updateLastModifiedTime();
            state.clearLiveAssistant();
            resetStreamingAccumulator();

            TranscriptRecord.Status settleStatus = settleStatusForReason(reason, state.getError());
            callbackHandler.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
            completeAcceptedTerminal(payloadTurnID, settleStatus, jsonContent);
        } catch (Exception e) {
            LOG.warn("[OpenCode] Failed to parse turn_end payload: " + jsonContent, e);
        }
    }

    private static Long parsePositiveLong(com.google.gson.JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return null;
        }
        try {
            long value = element.isJsonPrimitive()
                    ? Long.parseLong(element.getAsString().trim())
                    : -1L;
            return value > 0 ? value : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private void handleTodoUpdated(String jsonContent) {
        callbackHandler.notifyTodoUpdated(jsonContent);
    }

    /**
     * Canonical terminal state for a background subagent.
     *
     * <p>Core owns the child session lookup and the status decision (v1/v2
     * differences are already normalised there); this layer only forwards the
     * payload. The event belongs to the parent tab, so it is routed exactly like
     * a todo update.</p>
     */
    private void handleSubagentStatus(String jsonContent) {
        callbackHandler.notifySubagentStatus(jsonContent);
    }

    private void handleSessionTitle(String jsonContent) {
        if (jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        try {
            JsonObject obj = com.google.gson.JsonParser.parseString(jsonContent).getAsJsonObject();
            String sessionId = stringOrNull(obj, "sessionId");
            String title = stringOrNull(obj, "title");
            if (sessionId != null && !sessionId.isBlank() && title != null && !title.isBlank()) {
                callbackHandler.notifySessionTitleReceived(sessionId, title);
            }
        } catch (Exception e) {
            LOG.warn("OpenCodeMessageHandler: Failed to parse session_title payload: " + jsonContent, e);
        }
    }

    private void handleRevertState(String jsonContent) {
        LOG.debug("[OpenCode] revert state: " + jsonContent);
        if (jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        try {
            JsonObject payload = parseJsonObjectLeniently(jsonContent.trim());
            if (payload == null) {
                return;
            }
            boolean hasRevert = payload.has("hasRevert") && !payload.get("hasRevert").isJsonNull()
                    && payload.get("hasRevert").getAsBoolean();
            // Carries the opencode message id the revert is anchored to. The webview
            // needs it to slice the transcript at the right boundary; without it the
            // placeholder bar falls back to "last user message" and mis-anchors.
            String messageId = stringOrNull(payload, "messageId");
            if (hasRevert) {
                state.setRevertState(new SessionState.RevertState(messageId != null ? messageId : ""));
            } else {
                state.setRevertState(null);
            }
            callbackHandler.notifyRevertStateUpdate(hasRevert, messageId);
            callbackHandler.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
        } catch (Exception e) {
            LOG.warn("[OpenCode] Failed to parse revert_state: " + jsonContent, e);
        }
    }

    /**
     * Handle an authoritative server-side message deletion.
     *
     * <p>opencode's revert only writes a "void from here on" pointer. The real
     * deletion happens at the start of the next prompt, where
     * {@code SessionRevert.cleanup} drops every message from the revert point
     * onward and publishes one {@code message.removed} per message.</p>
     *
     * <p>Mirroring that removal here is what keeps the host in sync with the
     * server. Without it the host keeps carrying the voided messages, and the
     * snapshot it pushes on the next send re-injects them into the webview — the
     * "reverted messages come back to life" symptom.</p>
     */
    private void handleMessagesRemoved(String jsonContent) {
        if (jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        try {
            JsonObject payload = parseJsonObjectLeniently(jsonContent.trim());
            if (payload == null) {
                return;
            }
            // This daemon stream is scoped per directory, so a removal belonging to a
            // sibling session must not touch the active one.
            String sessionId = stringOrNull(payload, "sessionID");
            String currentSessionId = state.getSessionId();
            if (sessionId != null && currentSessionId != null && !sessionId.equals(currentSessionId)) {
                LOG.debug("[OpenCode] Ignoring message_removed for another session: " + sessionId);
                return;
            }
            String messageId = stringOrNull(payload, "messageID");
            if (messageId == null || messageId.isBlank()) {
                return;
            }
            java.util.List<String> ids = java.util.List.of(messageId);
            if (!state.removeMessagesByIds(ids)) {
                LOG.debug("[OpenCode] message_removed matched nothing in state: " + messageId);
                return;
            }
            LOG.info("[OpenCode] Removed reverted message from session state: " + messageId);
            // Order matters: tell the webview to drop it first, then push the
            // (already shorter) snapshot. The early removal keeps the webview's list
            // length in step with the snapshot so its shrink-protection does not
            // restore the voided tail.
            callbackHandler.notifyMessagesRemoved(ids);
            callbackHandler.notifyMessageUpdate(state.getMessages());
        } catch (Exception e) {
            LOG.warn("[OpenCode] Failed to parse message_removed: " + jsonContent, e);
        }
    }

    /**
     * Parse a marker payload that should be a JSON object, tolerating a legacy
     * double-encoded form (a JSON string literal wrapping the object). Returns
     * null when neither shape yields an object.
     */
    private static JsonObject parseJsonObjectLeniently(String raw) {
        try {
            return com.google.gson.JsonParser.parseString(raw).getAsJsonObject();
        } catch (Exception ignored) {
            // Fall through to the string-literal form.
        }
        try {
            String decoded = new com.google.gson.Gson().fromJson(raw, String.class);
            if (decoded == null || decoded.isBlank()) {
                return null;
            }
            return com.google.gson.JsonParser.parseString(decoded).getAsJsonObject();
        } catch (Exception ignored) {
            return null;
        }
    }

    private void handleSessionCompactResult(String jsonContent) {
        LOG.info("[OpenCode] session compact result: " + jsonContent);
    }

    private void handleCompactionStarted(String jsonContent) {
        if (jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        JsonObject payload = parseJsonObjectLeniently(jsonContent);
        if (payload == null || !isOwnCompaction(payload)) {
            return;
        }
        String reason = valueOf(payload, "reason");
        String messageID = valueOf(payload, "messageID");
        LOG.info("[OpenCode] compaction started: " + jsonContent);
        beginCompaction(reason.isEmpty() ? "auto" : reason, messageID);
    }

    private void handleCompactionDelta(String jsonContent) {
        // The terminal event carries the complete summary. Streaming it into
        // the card would only churn the transcript while it spins.
    }

    private void handleCompactionEnded(String jsonContent) {
        if (jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        JsonObject payload = parseJsonObjectLeniently(jsonContent);
        if (payload == null || !isOwnCompaction(payload)) {
            return;
        }
        boolean failed = payload.has("failed") && !payload.get("failed").isJsonNull()
                && payload.get("failed").getAsBoolean();
        LOG.info("[OpenCode] compaction ended: " + jsonContent);
        finishCompaction(
                failed ? "failed" : "completed",
                valueOf(payload, "messageID"),
                valueOf(payload, "summary"),
                compactionErrorText(payload.get("error")),
                payload.has("tokens") && payload.get("tokens").isJsonObject()
                        ? payload.getAsJsonObject("tokens") : null,
                valueOf(payload, "reason"),
                nullableLong(payload, "startedAt"));
    }

    private void handleCompactionFailed(String jsonContent) {
        if (jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        JsonObject payload = parseJsonObjectLeniently(jsonContent);
        if (payload == null || !isOwnCompaction(payload)) {
            return;
        }
        LOG.warn("[OpenCode] compaction failed: " + jsonContent);
        String error = compactionErrorText(payload.get("error"));
        finishCompaction(
                "failed",
                valueOf(payload, "messageID"),
                "",
                error == null || error.isBlank() ? "compact failed" : error,
                null,
                valueOf(payload, "reason"),
                nullableLong(payload, "startedAt"));
    }

    /** Start a manual compaction from the command plane (session domain entry). */
    public void beginCompaction(String reason, String engineId) {
        // Seal only when no record is running: a second `started` belongs to the
        // same compaction and the post-compaction segment may already exist.
        if (!state.hasActiveCompaction()) {
            resetStreamingAccumulator();
            compactionRecordID = "compaction-" + java.util.UUID.randomUUID();
        }
        Message message = state.beginCompaction(reason, engineId);
        publishCompactionChange(message);
    }

    /** Write a terminal state (engine event or command-plane RPC result). */
    public void finishCompaction(
            String status,
            String id,
            String summary,
            String error,
            JsonObject tokens,
            String reason,
            Long startedAt) {
        if (compactionRecordID == null) {
            compactionRecordID = "compaction-" + java.util.UUID.randomUUID();
        }
        Message message = state.finishCompaction(status, id, summary, error, tokens, reason, startedAt);
        publishCompactionChange(message);
    }

    private void publishCompactionChange(Message message) {
        state.updateLastModifiedTime();
        if (transcriptLog == null) {
            callbackHandler.notifyMessageUpdate(state.getMessages());
            callbackHandler.notifyFlushMessageUpdate();
            return;
        }
        if (message == null || compactionRecordID == null) {
            return;
        }
        JsonObject meta = message.compaction != null ? message.compaction : new JsonObject();
        String status = valueOf(meta, "status");
        boolean failed = "failed".equals(status);
        long startedAt = nullableLong(meta, "startedAt") != null
                ? nullableLong(meta, "startedAt") : message.timestamp;
        Long completedAt = nullableLong(meta, "completedAt");
        JsonObject record = new JsonObject();
        record.addProperty("id", compactionRecordID);
        record.addProperty("role", "compaction");
        record.addProperty("createdAt", startedAt);
        if (completedAt != null) {
            record.addProperty("completedAt", completedAt);
        }
        record.addProperty("status", failed ? "error"
                : "in_progress".equals(status) ? "streaming" : "complete");
        record.addProperty("summary", true);
        if (meta.has("tokens") && meta.get("tokens").isJsonObject()) {
            record.add("tokens", meta.getAsJsonObject("tokens").deepCopy());
        }
        JsonArray parts = new JsonArray();
        JsonObject part = new JsonObject();
        part.addProperty("id", compactionRecordID + ":summary");
        part.addProperty("type", "text");
        String text = failed ? valueOf(meta, "error") : (message.content == null ? "" : message.content);
        part.addProperty("text", text);
        parts.add(part);
        record.add("parts", parts);
        transcriptLog.upsert(record);
        notifyTranscriptFact();
    }

    private boolean isOwnCompaction(JsonObject payload) {
        String eventSessionId = valueOf(payload, "sessionID");
        if (eventSessionId.isEmpty()) {
            eventSessionId = valueOf(payload, "sessionId");
        }
        String ownSessionId = state.getSessionId();
        if (!eventSessionId.isEmpty() && ownSessionId != null && !ownSessionId.isEmpty()
                && !eventSessionId.equals(ownSessionId)) {
            LOG.debug("[OpenCode] ignoring compaction for another session: " + eventSessionId);
            return false;
        }
        return true;
    }

    private static String valueOf(JsonObject object, String key) {
        String value = stringOrNull(object, key);
        return value == null ? "" : value;
    }

    private static String compactionErrorText(com.google.gson.JsonElement value) {
        if (value == null || value.isJsonNull()) {
            return null;
        }
        if (value.isJsonPrimitive()) {
            String text = value.getAsString();
            return text == null || text.trim().isEmpty() ? null : text;
        }
        if (value.isJsonObject()) {
            String message = valueOf(value.getAsJsonObject(), "message");
            return message.isEmpty() ? null : message;
        }
        return null;
    }

    private static Long nullableLong(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
            return null;
        }
        try {
            return object.get(key).getAsLong();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * A rate-limit / quota retry reported by the server while a turn is still
     * running ({@code session.status} with {@code type=retry}).
     *
     * <p>This is the only signal that explains a turn that is "spinning" for
     * minutes: opencode is backing off because the free tier / account quota is
     * exhausted, and its {@code action} carries the human-readable reason plus a
     * subscribe/settings link. It used to be emitted by the daemon but never
     * parsed host-side, so the user only ever saw the generic local
     * timeout afterwards.</p>
     */
    private void handleRetryStatus(String jsonContent) {
        if (jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        LOG.info("[OpenCode] retry status: " + jsonContent);
        callbackHandler.notifyRetryStatus(jsonContent);
    }

    /**
     * A turn failure that arrived after a local timeout already reported one.
     *
     * <p>The daemon's fallback deletes the active turn, so the server's
     * late {@code session.error} has nothing left to settle it. It carries the
     * real reason, so it is surfaced as a correction of the generic timeout
     * message instead of being dropped (which is what routing it through the
     * compaction-result channel effectively did).</p>
     */
    private synchronized void handleTurnError(String jsonContent) {
        if (jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        String message = jsonContent;
        try {
            JsonObject payload = com.google.gson.JsonParser.parseString(jsonContent).getAsJsonObject();
            String extracted = stringOrNull(payload, "message");
            if (extracted != null && !extracted.isBlank()) {
                message = extracted;
            }
        } catch (Exception ignored) {
            // Not a JSON object — fall back to the raw payload as the message.
        }

        if (state.isTurnAborted() || isAbortSignal(message) || isAbortPayload(jsonContent)) {
            // The turn was stopped: this is the server echoing the abort, not a
            // failure. Ending silently is the whole point of the Stop button.
            LOG.info("[OpenCode] ignoring late turn error after user abort: " + message);
            finishAbortedTurn();
            return;
        }
        if (!acceptHostTerminal(null)) {
            LOG.debug("[OpenCode] ignoring duplicate/old turn_error: " + message);
            return;
        }

        LOG.info("[OpenCode] turn error (late): " + message);
        isStreaming = false;
        streamEndedThisTurn = true;
        state.setError(message);
        state.setBusy(false);
        state.setLoading(false);
        state.updateLastModifiedTime();
        state.replaceLastErrorMessage(message);
        state.clearLiveAssistant();
        resetStreamingAccumulator();
        callbackHandler.notifyStreamEnd();
        callbackHandler.notifyMessageUpdate(state.getMessages());
        callbackHandler.notifyStateChange(state.isBusy(), state.isLoading(), state.getError());
        completeAcceptedTerminal(null, TranscriptRecord.Status.ERROR, syntheticTerminalJson("error"));
    }

    // ===== Streaming =====

    private void handleContentDelta(String content) {
        if (content == null || content.isEmpty()) {
            return;
        }

        // Content output means thinking segment has ended
        thinkingSegmentActive = false;

        assistantContent.append(content);

        ensureCurrentAssistantMessageExists();
        currentAssistantMessage.content = assistantContent.toString();
        applyContentDeltaToRaw(content);

        callbackHandler.notifyContentDelta(content);
        callbackHandler.notifyMessageUpdate(state.getMessages());
    }

    private void handleThinkingDelta(String content) {
        if (content == null || content.isEmpty()) {
            return;
        }

        // Thinking delta means text segment has ended
        textSegmentActive = false;

        ensureCurrentAssistantMessageExists();
        applyThinkingDeltaToRaw(content);
        callbackHandler.notifyThinkingDelta(content);
        callbackHandler.notifyMessageUpdate(state.getMessages());
    }

    private void ensureCurrentAssistantMessageExists() {
        if (currentAssistantMessage == null) {
            com.google.gson.JsonObject raw = new com.google.gson.JsonObject();
            raw.addProperty("type", "assistant");
            com.google.gson.JsonObject messageObj = new com.google.gson.JsonObject();
            messageObj.add("content", new com.google.gson.JsonArray());
            raw.add("message", messageObj);
            currentAssistantMessage = new Message(Message.Type.ASSISTANT, "", raw);
            state.addMessage(currentAssistantMessage);
        }
        state.setLiveAssistant(currentAssistantMessage);
        if (currentAssistantMessage.raw == null) {
            com.google.gson.JsonObject raw = new com.google.gson.JsonObject();
            raw.addProperty("type", "assistant");
            com.google.gson.JsonObject messageObj = new com.google.gson.JsonObject();
            messageObj.add("content", new com.google.gson.JsonArray());
            raw.add("message", messageObj);
            currentAssistantMessage.raw = raw;
        }
    }

    private void applyThinkingDeltaToRaw(String delta) {
        com.google.gson.JsonObject raw = currentAssistantMessage.raw;
        com.google.gson.JsonObject message = raw.has("message") && raw.get("message").isJsonObject()
                ? raw.getAsJsonObject("message")
                : new com.google.gson.JsonObject();
        com.google.gson.JsonArray content = message.has("content") && message.get("content").isJsonArray()
                ? message.getAsJsonArray("content")
                : new com.google.gson.JsonArray();

        com.google.gson.JsonObject target = null;
        if (thinkingSegmentActive) {
            for (int i = content.size() - 1; i >= 0; i--) {
                com.google.gson.JsonElement el = content.get(i);
                if (el.isJsonObject()) {
                    com.google.gson.JsonObject block = el.getAsJsonObject();
                    if (block.has("type") && "thinking".equals(block.get("type").getAsString())) {
                        target = block;
                        break;
                    }
                }
            }
        }

        if (target == null) {
            target = new com.google.gson.JsonObject();
            target.addProperty("type", "thinking");
            target.addProperty("thinking", "");
            target.addProperty("text", "");
            content.add(target);
            thinkingSegmentActive = true;
            textSegmentActive = false;
        }

        String existing = target.has("thinking") && !target.get("thinking").isJsonNull()
                ? target.get("thinking").getAsString()
                : "";
        String next = existing + delta;
        target.addProperty("thinking", next);
        target.addProperty("text", next);

        message.add("content", content);
        raw.add("message", message);
        currentAssistantMessage.raw = raw;
    }

    private void applyContentDeltaToRaw(String delta) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        com.google.gson.JsonObject raw = currentAssistantMessage.raw;
        com.google.gson.JsonObject message = raw.has("message") && raw.get("message").isJsonObject()
                ? raw.getAsJsonObject("message")
                : new com.google.gson.JsonObject();
        com.google.gson.JsonArray content = message.has("content") && message.get("content").isJsonArray()
                ? message.getAsJsonArray("content")
                : new com.google.gson.JsonArray();

        com.google.gson.JsonObject target = null;
        if (textSegmentActive) {
            for (int i = content.size() - 1; i >= 0; i--) {
                com.google.gson.JsonElement el = content.get(i);
                if (el.isJsonObject()) {
                    com.google.gson.JsonObject block = el.getAsJsonObject();
                    if (block.has("type") && "text".equals(block.get("type").getAsString())) {
                        target = block;
                        break;
                    }
                }
            }
        }

        if (target == null) {
            target = new com.google.gson.JsonObject();
            target.addProperty("type", "text");
            target.addProperty("text", "");
            content.add(target);
            textSegmentActive = true;
            thinkingSegmentActive = false;
        }

        String existing = target.has("text") && !target.get("text").isJsonNull()
                ? target.get("text").getAsString()
                : "";
        target.addProperty("text", existing + delta);

        message.add("content", content);
        raw.add("message", message);
        currentAssistantMessage.raw = raw;
    }

    private void syncSegmentActivity(com.google.gson.JsonObject raw) {
        com.google.gson.JsonObject message = raw != null && raw.has("message") && raw.get("message").isJsonObject()
                ? raw.getAsJsonObject("message") : raw;
        if (message == null || !message.has("content") || !message.get("content").isJsonArray()) {
            textSegmentActive = false;
            thinkingSegmentActive = false;
            return;
        }

        com.google.gson.JsonArray contentArray = message.getAsJsonArray("content");
        for (int i = contentArray.size() - 1; i >= 0; i--) {
            if (!contentArray.get(i).isJsonObject()) {
                continue;
            }
            com.google.gson.JsonObject block = contentArray.get(i).getAsJsonObject();
            if (!block.has("type") || block.get("type").isJsonNull()) {
                continue;
            }
            String type = block.get("type").getAsString();
            textSegmentActive = "text".equals(type);
            thinkingSegmentActive = "thinking".equals(type);
            return;
        }
        textSegmentActive = false;
        thinkingSegmentActive = false;
    }

    private synchronized void handleStreamStart() {
        if (turnSettled) {
            // A stream marker for a new turn without a host begin (direct
            // marker harnesses): retire the old turn so its late terminal
            // cannot settle this one.
            rememberSettledEngineTurn(currentTurnEngineId);
            rememberSettledEngineTurn(engineTurnId);
            turnSettled = false;
            currentTurnEngineId = -1L;
        }
        isStreaming = true;
        streamEndedThisTurn = false;
        // A new turn must never inherit the previous turn's draft marker. Clearing
        // before turn.started means every event of this turn sees exactly one live
        // draft, and the previous assistant is already confirmed history.
        state.clearLiveAssistant();
        resetStreamingAccumulator();
        callbackHandler.notifyStreamStart();
    }

    private synchronized void handleStreamEnd() {
        if (!isStreaming && streamEndedThisTurn) {
            return;
        }

        isStreaming = false;
        streamEndedThisTurn = true;
        // The draft becomes part of the confirmed window in this final frame, so
        // the webview can pair it with its streaming bubble and stop rendering a
        // second copy. Clearing before notify makes the frame self-describing.
        state.clearLiveAssistant();
        // Data plane flush only: the ledger status and busy/loading flags settle
        // on the authoritative turn terminal, so the composer cannot flip to
        // idle before the final answer has arrived.
        callbackHandler.notifyMessageUpdate(state.getMessages());
        callbackHandler.notifyStreamEnd();
        resetStreamingAccumulator();
    }

    private void resetStreamingAccumulator() {
        assistantContent.setLength(0);
        currentAssistantMessage = null;
        textSegmentActive = false;
        thinkingSegmentActive = false;
    }

    // ===== Parsing helpers =====

    private Message parseServerMessage(com.google.gson.JsonObject msg, Message.Type messageType) {
        if (msg.has("isMeta") && msg.get("isMeta").getAsBoolean()) {
            return null;
        }

        String content = extractMessageContent(msg);
        if (messageType == Message.Type.USER) {
            return buildUserMessage(msg, content);
        }

        Message result = new Message(messageType, content != null ? content : "");
        result.raw = msg;
        return result;
    }

    private Message buildUserMessage(com.google.gson.JsonObject msg, String content) {
        if (content != null && content.equals("[tool_result]")) {
            Message result = new Message(Message.Type.USER, "[tool_result]");
            result.raw = msg;
            return result;
        }
        if (content == null || content.trim().isEmpty()) {
            if (containsToolResult(msg)) {
                Message result = new Message(Message.Type.USER, "[tool_result]");
                result.raw = msg;
                return result;
            }
            return null;
        }
        Message result = new Message(Message.Type.USER, content);
        result.raw = msg;
        return result;
    }

    private String extractMessageContent(com.google.gson.JsonObject msg) {
        if (!msg.has("message")) {
            if (msg.has("content")) {
                return extractContentFromElement(msg.get("content"));
            }
            return "";
        }

        com.google.gson.JsonObject message = msg.getAsJsonObject("message");
        if (!message.has("content") || message.get("content").isJsonNull()) {
            return "";
        }
        return extractContentFromElement(message.get("content"));
    }

    private String extractContentFromElement(com.google.gson.JsonElement contentElement) {
        if (contentElement.isJsonPrimitive()) {
            return contentElement.getAsString();
        }

        if (contentElement.isJsonArray()) {
            com.google.gson.JsonArray contentArray = contentElement.getAsJsonArray();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < contentArray.size(); i++) {
                com.google.gson.JsonElement element = contentArray.get(i);
                if (element.isJsonObject()) {
                    com.google.gson.JsonObject block = element.getAsJsonObject();
                    String blockType = (block.has("type") && !block.get("type").isJsonNull())
                            ? block.get("type").getAsString() : null;
                    if (("text".equals(blockType) || "input_text".equals(blockType) || "output_text".equals(blockType))
                            && block.has("text") && !block.get("text").isJsonNull()) {
                        String text = block.get("text").getAsString();
                        if (sb.length() > 0) {
                            sb.append("\n");
                        }
                        sb.append(text);
                    }
                    // tool_use / tool_result / thinking / image blocks: no plain text
                } else if (element.isJsonPrimitive()) {
                    String text = element.getAsString();
                    if (text != null && !text.trim().isEmpty()) {
                        if (sb.length() > 0) {
                            sb.append("\n");
                        }
                        sb.append(text);
                    }
                }
            }
            return sb.toString();
        }

        if (contentElement.isJsonObject()) {
            com.google.gson.JsonObject contentObj = contentElement.getAsJsonObject();
            if (contentObj.has("text") && !contentObj.get("text").isJsonNull()) {
                return contentObj.get("text").getAsString();
            }
        }

        return "";
    }

    private boolean containsToolResult(com.google.gson.JsonObject msg) {
        com.google.gson.JsonElement contentElement = getMessageContentElement(msg);
        if (contentElement == null || !contentElement.isJsonArray()) {
            return false;
        }
        for (int i = 0; i < contentElement.getAsJsonArray().size(); i++) {
            com.google.gson.JsonElement element = contentElement.getAsJsonArray().get(i);
            if (element.isJsonObject()) {
                com.google.gson.JsonObject block = element.getAsJsonObject();
                if (block.has("type") && "tool_result".equals(block.get("type").getAsString())) {
                    return true;
                }
            }
        }
        return false;
    }

    private com.google.gson.JsonElement getMessageContentElement(com.google.gson.JsonObject msg) {
        if (msg.has("message") && msg.get("message").isJsonObject()) {
            com.google.gson.JsonObject message = msg.getAsJsonObject("message");
            if (message.has("content") && !message.get("content").isJsonNull()) {
                return message.get("content");
            }
        }
        if (msg.has("content") && !msg.get("content").isJsonNull()) {
            return msg.get("content");
        }
        return null;
    }

    private static String stringOrNull(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : null;
    }
}
