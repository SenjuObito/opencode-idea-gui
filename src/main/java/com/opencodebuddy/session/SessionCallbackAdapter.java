package com.opencodebuddy.session;

import com.opencodebuddy.handler.PermissionHandler;
import com.opencodebuddy.permission.PermissionRequest;
import com.opencodebuddy.tab.TabEvent;
import com.opencodebuddy.tab.TabEventSink;
import com.google.gson.JsonObject;
import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.vfs.VirtualFileManager;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Named implementation of OpencodeSession.SessionCallback.
 * Replaces the large anonymous inner class in setupSessionCallbacks().
 * Delegates streaming events to StreamMessageCoalescer and UI events to JavaScript callbacks.
 */
public class SessionCallbackAdapter implements OpencodeSession.SessionCallback {

    private static final Logger LOG = Logger.getInstance(SessionCallbackAdapter.class);
    /** Throttle interval targeting ~30fps to balance responsiveness with UI thread load. */
    private static final int DELTA_THROTTLE_MS = 33;

    private final StreamMessageCoalescer streamCoalescer;
    private final TabEventSink eventSink;
    private final PermissionHandler permissionHandler;
    private final BooleanSupplier slashCommandsFetchedSupplier;
    private final Runnable streamEndCallback;
    private final StreamDeltaThrottler contentDeltaThrottler;
    private final StreamDeltaThrottler thinkingDeltaThrottler;
    /** Host turn owner; production binds this to the tab's {@link com.opencodebuddy.tab.TabRecord}. */
    private final com.opencodebuddy.tab.TabTurnGate turnGate;
    private volatile boolean active = true;
    /**
     * Identity used only when this adapter was built without a coalescer
     * (tests and legacy harnesses). In production the coalescer's
     * {@link com.opencodebuddy.tab.TabStreamRef} is the single source.
     */
    private volatile com.opencodebuddy.tab.TabStreamRef localRef =
            com.opencodebuddy.tab.TabStreamRef.EMPTY;
    /** Lock making deactivate() atomic with onMessageUpdate()'s active-check-then-enqueue. */
    private final Object lifecycleLock = new Object();
    /** Last terminal error text already pushed as `turn.error`, to avoid duplicate notices. */
    private volatile String lastTerminalError;
    /** One-shot warn when a call has to be dropped for lack of a session id. */
    private volatile boolean unattributedSessionWarned = false;

    /**
     * @param sessionId the opencode session this callback speaks for. It may be
     *     {@code null} only during the brief window before the daemon has
     *     reported the id of a brand-new session — and in that window every
     *     outgoing call is tagged with {@code null}, which the webview treats as
     *     "unattributable" and drops (with a counter). There is deliberately no
     *     default: an implicit {@code null} used to be indistinguishable from
     *     "we know the session is X", which is how output leaked into whatever
     *     tab happened to be active.
     */
    public SessionCallbackAdapter(
            String sessionId,
            StreamMessageCoalescer streamCoalescer,
            TabEventSink eventSink,
            PermissionHandler permissionHandler,
            BooleanSupplier slashCommandsFetchedSupplier,
            Runnable streamEndCallback
    ) {
        this(sessionId, streamCoalescer, eventSink, permissionHandler,
                slashCommandsFetchedSupplier, streamEndCallback, null, null);
    }

    public SessionCallbackAdapter(
            String sessionId,
            StreamMessageCoalescer streamCoalescer,
            TabEventSink eventSink,
            PermissionHandler permissionHandler,
            BooleanSupplier slashCommandsFetchedSupplier,
            Runnable streamEndCallback,
            String tabId
    ) {
        this(sessionId, streamCoalescer, eventSink, permissionHandler,
                slashCommandsFetchedSupplier, streamEndCallback, tabId, null);
    }

    public SessionCallbackAdapter(
            String sessionId,
            StreamMessageCoalescer streamCoalescer,
            TabEventSink eventSink,
            PermissionHandler permissionHandler,
            BooleanSupplier slashCommandsFetchedSupplier,
            Runnable streamEndCallback,
            String tabId,
            com.opencodebuddy.tab.TabTurnGate turnGate
    ) {
        this.localRef = new com.opencodebuddy.tab.TabStreamRef(
                tabId, sessionId, "", 0L, null, null);
        this.streamCoalescer = streamCoalescer;
        // Propagate immediately: the coalescer stamps its own session id onto
        // every updateMessages it pushes, and an un-stamped snapshot is now
        // dropped by the frontend rather than adopted by the active tab.
        this.eventSink = eventSink;
        this.permissionHandler = permissionHandler;
        this.slashCommandsFetchedSupplier = slashCommandsFetchedSupplier;
        this.streamEndCallback = streamEndCallback;
        this.turnGate = turnGate != null ? turnGate : new LocalTurnGate();
        this.contentDeltaThrottler = new StreamDeltaThrottler(
                DELTA_THROTTLE_MS,
                delta -> {
                    if (!isInactive()) {
                        if (!hasRoute()) {
                            warnUnattributedOnce("content delta");
                            return;
                        }
                        publish("content.delta", getTargetSessionId(), b -> b.field("delta", delta));
                    }
                }
        );
        this.thinkingDeltaThrottler = new StreamDeltaThrottler(
                DELTA_THROTTLE_MS,
                delta -> {
                    if (!isInactive()) {
                        if (!hasRoute()) {
                            warnUnattributedOnce("thinking delta");
                            return;
                        }
                        publish("thinking.delta", getTargetSessionId(), b -> b.field("delta", delta));
                    }
                }
        );
    }

    /**
     * Fallback turn gate for legacy/harness adapters constructed without a
     * tab record. Production always passes the owning {@link com.opencodebuddy.tab.TabRecord}.
     */
    private static final class LocalTurnGate implements com.opencodebuddy.tab.TabTurnGate {
        private long nextTurnId = 0L;
        private Long activeTurnId;
        private final Map<Long, Boolean> settled = new LinkedHashMap<>();
        private final Deque<Long> order = new ArrayDeque<>();

        @Override
        public synchronized long beginTurn() {
            long id = ++nextTurnId;
            activeTurnId = id;
            return id;
        }

        @Override
        public synchronized boolean settleTurn(long turnId) {
            if (turnId <= 0 || activeTurnId == null || activeTurnId != turnId
                    || settled.containsKey(turnId)) {
                return false;
            }
            activeTurnId = null;
            settled.put(turnId, Boolean.TRUE);
            order.addLast(turnId);
            if (order.size() > 256) {
                settled.remove(order.removeFirst());
            }
            return true;
        }

        @Override
        public synchronized Long activeTurnId() {
            return activeTurnId;
        }
    }

    /** The one identity snapshot this adapter publishes with. */
    private com.opencodebuddy.tab.TabStreamRef identity() {
        return streamCoalescer != null ? streamCoalescer.getRef() : localRef;
    }

    public String getSessionId() {
        return identity().sessionId();
    }

    /**
     * Record the tab that owns this adapter.
     *
     * <p>Called when a session is bound to a tab: after that, every event this
     * adapter pushes names the tab it belongs to.</p>
     */
    public void setTabId(String tabId) {
        if (streamCoalescer != null) {
            streamCoalescer.setRef(streamCoalescer.getRef().withTabId(tabId));
        } else {
            localRef = localRef.withTabId(tabId);
        }
    }

    public String getTabId() {
        return identity().tabId();
    }

    /**
     * Publish one named event.
     *
     * <p>The event's identity (tab, session) is filled in here; the caller
     * only names the content.</p>
     */
    private void publish(String type, String sessionId, java.util.function.UnaryOperator<TabEvent.Builder> content) {
        if (eventSink == null) {
            return;
        }
        TabEvent.Builder builder = TabEvent.of(type)
                .session(sessionId)
                .tab(identity().tabId());
        eventSink.publish(content.apply(builder).build());
    }

    /**
     * The tab id as a bridge argument.
     *
     * <p>Empty when the adapter does not belong to a tab (legacy/session-only
     * paths); the webview then falls back to its session-based routing.</p>
     */
    private String tabIdArg() {
        String tabId = identity().tabId();
        return tabId != null ? tabId : "";
    }

    public void setSessionId(String sessionId) {
        if (streamCoalescer != null) {
            streamCoalescer.setRef(streamCoalescer.getRef().withSessionId(sessionId));
        } else {
            localRef = localRef.withSessionId(sessionId);
        }
    }

    /**
     * This adapter's session identity — the tag on every outgoing call.
     *
     * <p>Never coerced to an empty string. The receiver distinguishes "unknown"
     * from "empty" and refuses to attribute output it cannot place; coercing to
     * {@code ""} here is precisely what made an un-attributable write land
     * silently in the active session.</p>
     *
     * @return the session id, or {@code null} before it has been resolved
     */
    /**
     * Whether this adapter can attribute its output to a session.
     *
     * <p>Un-attributable writes are <b>dropped</b> rather than delivered with a
     * blank id. A blank id used to be read by the frontend as "the session that
     * is currently on screen", so any output arriving before the id was known —
     * or after the owning session had been closed — landed in whichever tab
     * happened to be active. Dropping is the only behaviour that cannot
     * mis-route; the single warning makes the drop visible instead of silent.</p>
     */
    private boolean hasIdentity() {
        return identity().routableSessionId() != null;
    }

    /**
     * Whether this adapter can place its output somewhere.
     *
     * <p>The session id is the precise address; the tab id is the durable one.
     * Before the daemon reports the session id, the tab that owns the
     * conversation is already known, and an event stamped with it reaches
     * exactly that tab. Only an adapter that knows neither is un-attributable
     * — dropping output in that case is still the only behaviour that cannot
     * mis-route, but dropping a tab-addressed event threw away data that had a
     * perfectly good destination.</p>
     */
    private boolean hasRoute() {
        return hasIdentity() || identity().hasTab();
    }

    private void warnUnattributedOnce(String what) {
        if (!unattributedSessionWarned) {
            unattributedSessionWarned = true;
            LOG.warn("Dropping " + what + ": SessionCallbackAdapter has no session id yet, "
                    + "and guessing the active session is what caused cross-session leakage");
        }
    }

    private String getTargetSessionId() {
        if (!hasIdentity()) {
            warnUnattributedOnce("session-scoped callback");
            return null;
        }
        return identity().routableSessionId();
    }

    public void deactivate() {
        synchronized (lifecycleLock) {
            active = false;
        }
        contentDeltaThrottler.dispose();
        thinkingDeltaThrottler.dispose();
    }

    private boolean isInactive() {
        return !active;
    }

    @Override
    public void onMessageUpdate(List<OpencodeSession.Message> messages) {
        // Atomic vs deactivate(): a stale-session reload landing mid-transition
        // must not enqueue with a post-barrier sequence and resurrect the cleared list.
        synchronized (lifecycleLock) {
            if (!active) {
                return;
            }
            streamCoalescer.enqueue(messages);
        }
    }

    @Override
    public void onStateChange(boolean busy, boolean loading, String error) {
        if (isInactive()) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            if (!hasIdentity()) {
                warnUnattributedOnce("loading state");
                return;
            }
            // `session.loading` is the history/recovery loading projection. A
            // running turn is represented by turn.started/turn.ended instead:
            // sending sets busy+loading together, so only the non-busy loading
            // state is a real history/restore load. Keeping the two domains
            // separate is what stops the composer's stop button from inheriting
            // a loading flag that belongs to another lifecycle.
            boolean historyLoading = loading && !busy;
            if (historyLoading || (!busy && !loading)) {
                publish("session.loading", getTargetSessionId(), b -> b.field("loading", historyLoading));
            }
            if (error != null && !error.isBlank()) {
                if (!error.equals(lastTerminalError)) {
                    lastTerminalError = error;
                    // Terminal provider errors are semantic events, not message-
                    // snapshot state. Publishing them separately keeps the quota
                    // notice alive even if a later shorter snapshot loses the row.
                    publish("turn.error", getTargetSessionId(), b -> b.field("error", error));
                }
            } else {
                lastTerminalError = null;
            }
            // The primary error display is the ERROR message in chat list and StatusNoticeBar banner.
            // Do not call updateStatus here to avoid redundant notifications/toasts.
            if (!busy && !loading) {
                VirtualFileManager.getInstance().asyncRefresh(null);
            }
        });
    }

    @Override
    public void onStatusMessage(String message) {
        if (isInactive() || message == null || message.trim().isEmpty()) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive() || !hasIdentity()) {
                if (!isInactive()) {
                    warnUnattributedOnce("status message");
                }
                return;
            }
            publish("status.updated", getTargetSessionId(), b -> b.field("status", message));
        });
    }

    @Override
    public void onRetryStatus(String jsonContent) {
        if (isInactive() || jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            // Dedicated channel (not updateStatus): a retry notice persists and
            // carries a clickable action link, whereas updateStatus is a
            // fire-and-forget toast that cannot render one.
            publish("turn.retry", getTargetSessionId(), b -> b.json("retry", jsonContent));
        });
    }

    @Override
    public void onSessionIdReceived(String sessionId) {
        if (isInactive()) {
            return;
        }
        String oldSessionId = getSessionId();
        setSessionId(sessionId);
        LOG.info("Session ID: " + sessionId + " (prev: " + oldSessionId + ")");
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            publish("session.bound", sessionId, b -> b
                    .field("previousSessionId", oldSessionId != null ? oldSessionId : "")
                    .field("sessionId", sessionId));
        });
    }

    @Override
    public void onSessionTitleReceived(String sessionId, String title) {
        // Title events are addressed by session, not by adapter liveness. A tab
        // switch can replace this adapter between the engine event and its
        // delivery; dropping on isInactive() lost exactly those titles. The
        // publish choke point re-addresses to the tab that holds the session,
        // and a closed tab is filtered there.
        if (sessionId == null || title == null || title.isBlank()) {
            return;
        }
        // The engine's placeholder is not a conversation name: keep the tab's
        // localized label until the engine generates the real title.
        if (SessionTitles.isEnginePlaceholder(title)) {
            return;
        }
        LOG.info("Session Title update: " + sessionId + " -> " + title);
        ApplicationManager.getApplication().invokeLater(() -> {
            publish("tab.title.changed", sessionId, b -> b.field("title", title));
        });
    }

    @Override
    public void onPermissionRequested(PermissionRequest request) {
        if (isInactive()) {
            return;
        }
        // Prefer the session carried by the request itself: it came off the wire
        // with the prompt, so it is correct even if this adapter's identity has
        // not caught up. Only fall back to our own id — never to "the active
        // session" — when the payload genuinely omits it.
        String requestSessionId = request != null ? request.getSessionId() : null;
        final String targetSessionId = (requestSessionId != null && !requestSessionId.isBlank())
                ? requestSessionId
                : getTargetSessionId();
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            permissionHandler.showPermissionDialog(request, targetSessionId);
        });
    }

    @Override
    public void onThinkingStatusChanged(boolean isThinking) {
        if (isInactive()) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive() || !hasIdentity()) {
                if (!isInactive()) {
                    warnUnattributedOnce("thinking status");
                }
                return;
            }
            publish("thinking.status", getTargetSessionId(), b -> b.field("thinking", isThinking));
            LOG.debug("Thinking status changed: " + isThinking);
        });
    }

    @Override
    public void onSlashCommandsReceived(List<String> slashCommands) {
        // No longer send old-format (string array) commands to the frontend.
        // Reasons:
        // 1. The full command list (with descriptions) was already fetched from getSlashCommands() during init.
        // 2. The commands received here are in old format (names only, no descriptions).
        // 3. Sending to frontend would overwrite the full command list, losing descriptions.
        int incomingCount = slashCommands != null ? slashCommands.size() : 0;
        LOG.debug("onSlashCommandsReceived called (old format, ignored). incoming=" + incomingCount);

        if (slashCommands != null && !slashCommands.isEmpty() && !slashCommandsFetchedSupplier.getAsBoolean()) {
            LOG.debug("Received " + incomingCount + " slash commands (old format), but keeping existing commands with descriptions");
        }
    }

    @Override
    public void onSummaryReceived(String summary) {
        LOG.debug("Summary received: " + (summary != null ? summary.substring(0, Math.min(50, summary.length())) : "null"));
        if (isInactive() || summary == null || summary.trim().isEmpty()) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive() || !hasIdentity()) {
                if (!isInactive()) {
                    warnUnattributedOnce("summary");
                }
                return;
            }
            publish("session.summary", getTargetSessionId(), b -> b.field("summary", summary));
        });
    }

    @Override
    public void onNodeLog(String log) {
        LOG.debug("Node log: " + (log != null ? log.substring(0, Math.min(100, log.length())) : "null"));
    }

    // ===== Streaming callback methods =====

    /**
     * Start the protocol turn on this tab.
     *
     * <p>Called when the host accepts a send, before the daemon has produced
     * any stream event. The tab owns the turn identity; this adapter only
     * publishes {@code turn.started} with that id.</p>
     */
    public long startTurn() {
        if (isInactive()) {
            return -1L;
        }
        final long turnId = turnGate.beginTurn();
        if (turnId <= 0) {
            return -1L;
        }
        if (!hasRoute()) {
            warnUnattributedOnce("turn start");
            return turnId;
        }
        publish("turn.started", identity().routableSessionId(), b -> b.turn(turnId));
        return turnId;
    }

    @Override
    public void onStreamStart() {
        if (isInactive()) {
            return;
        }
        contentDeltaThrottler.reset();
        thinkingDeltaThrottler.reset();
        if (streamCoalescer != null) {
            streamCoalescer.onStreamStart();
        }
        // Production starts the turn when the send is accepted. Direct
        // harnesses/tests that only drive stream markers still get a turn; the
        // TabRecord gate makes the extra call a no-op if a turn already runs.
        if (turnGate.activeTurnId() == null) {
            startTurn();
        }
    }

    /**
     * Close the data stream boundary.
     *
     * <p>This is not the turn terminal: it only flushes the remaining deltas
     * and legacy snapshot. The tab turn owner settles the turn from the
     * authoritative terminal signal, so the view cannot flip back to idle
     * while a turn still exists.</p>
     */
    @Override
    public void onStreamEnd() {
        if (isInactive()) {
            return;
        }
        safeRun("contentDeltaThrottler.flushNow", contentDeltaThrottler::flushNow);
        safeRun("thinkingDeltaThrottler.flushNow", thinkingDeltaThrottler::flushNow);
        if (streamCoalescer != null) {
            safeRun("streamCoalescer.onStreamEnd", streamCoalescer::onStreamEnd);
            safeRun("streamCoalescer.flush", () -> streamCoalescer.flush(null));
        }
    }

    /**
     * Settle the active host turn and publish the one terminal event.
     *
     * <p>The tab gate is the first-wins authority: a duplicate or stale
     * terminal is dropped before any transcript or event is emitted. The final
     * transcript stage is published synchronously before {@code turn.ended},
     * and both travel through the same per-tab event lane in that order.</p>
     */
    public boolean finishTurn(long turnId, String reason) {
        if (isInactive() || !hasRoute()) {
            return false;
        }
        if (!turnGate.settleTurn(turnId)) {
            return false;
        }
        if (streamCoalescer != null) {
            safeRun("flushTranscriptNow", streamCoalescer::flushTranscriptNow);
        }
        final String normalizedReason = reason != null && !reason.isBlank() ? reason : "idle";
        publish("turn.ended", identity().routableSessionId(), b -> b
                .turn(turnId)
                .field("reason", normalizedReason));
        if (streamEndCallback != null) {
            safeRun("streamEndCallback", streamEndCallback);
        }
        return true;
    }

    /** Settle whichever host turn is active on this tab. */
    public boolean finishActiveTurn(String reason) {
        if (isInactive()) {
            return false;
        }
        Long active = turnGate.activeTurnId();
        if (active == null) {
            return false;
        }
        return finishTurn(active, reason);
    }

    private static void safeRun(String label, Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            LOG.warn(label + " failed: " + e.getMessage(), e);
        }
    }

    private static void runOnEdt(Runnable action) {
        Application application = ApplicationManager.getApplication();
        if (application == null || application.isDispatchThread()) {
            action.run();
            return;
        }
        application.invokeLater(action);
    }

    /**
     * Forward the daemon's session-scoped turn terminal to the tab owner.
     *
     * <p>The payload's daemon turn id is used for ledger grouping only; the
     * protocol turn id is the host-allocated one captured before scheduling.
     * That keeps a late terminal from another turn from settling a newer turn
     * even when it arrives on the same session.</p>
     */
    @Override
    public void onTurnEnd(String jsonContent) {
        if (isInactive() || jsonContent == null || jsonContent.isBlank()) {
            return;
        }
        if (!hasRoute()) {
            warnUnattributedOnce("turn terminal");
            return;
        }
        final Long targetTurnId = turnGate.activeTurnId();
        if (targetTurnId == null) {
            return;
        }
        final String reason = parseTerminalReason(jsonContent);
        runOnEdt(() -> {
            if (isInactive()) {
                return;
            }
            finishTurn(targetTurnId, reason);
        });
    }

    private static String parseTerminalReason(String jsonContent) {
        try {
            JsonObject payload = com.google.gson.JsonParser.parseString(jsonContent.trim()).getAsJsonObject();
            if (payload.has("reason") && !payload.get("reason").isJsonNull()) {
                String reason = payload.get("reason").getAsString();
                if (reason != null && !reason.isBlank()) {
                    return reason;
                }
            }
        } catch (RuntimeException ignored) {
            // Not JSON — fall through to the neutral reason.
        }
        return "idle";
    }

    @Override
    public void onContentDelta(String delta) {
        if (isInactive()) {
            return;
        }
        contentDeltaThrottler.append(delta);
    }

    @Override
    public void onThinkingDelta(String delta) {
        if (isInactive()) {
            return;
        }
        thinkingDeltaThrottler.append(delta);
    }

    @Override
    public void onBlockReset() {
        if (isInactive()) {
            return;
        }
        // Flush BEFORE resetting: block boundaries now fire mid-response (one per
        // content-block edge, not just per tool-loop turn), so deltas buffered in
        // the throttlers belong to the ending block. reset() alone would silently
        // drop them and force the frontend to fall back to updateMessages snapshots.
        contentDeltaThrottler.flushNow();
        thinkingDeltaThrottler.flushNow();
        contentDeltaThrottler.reset();
        thinkingDeltaThrottler.reset();
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            publish("message.block.reset", getTargetSessionId(), b -> b);
            LOG.debug("Block reset sent to frontend - streaming refs cleared");
        });
    }

    @Override
    public void onUsageUpdate(int usedTokens, int maxTokens) {
        if (isInactive()) {
            return;
        }
        if (!hasRoute()) {
            warnUnattributedOnce("usage update");
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive() || !hasRoute()) {
                return;
            }
            int safeUsedTokens = normalizeUsageValue(usedTokens);
            int safeMaxTokens = normalizeUsageValue(maxTokens);
            double percentage = calculateUsagePercentage(safeUsedTokens, safeMaxTokens);
            // 用 Gson 而不是 String.format("%.2f")：后者按默认 locale 渲染，逗号小数点
            // 的地区（de/fr/ru…）会产出 {"percentage":12,34} 这种非法 JSON，前端
            // JSON.parse 抛错后整条推送被丢弃，用量环就永远停在 0%。对应 vscode
            // SessionCallbackAdapter 里的 JSON.stringify。
            JsonObject payload = new JsonObject();
            payload.addProperty("percentage", percentage);
            payload.addProperty("usedTokens", safeUsedTokens);
            payload.addProperty("maxTokens", safeMaxTokens);
            String json = payload.toString();
            publish("usage.updated", getTargetSessionId(), b -> b.json("usage", json));
            LOG.debug("Usage update sent to frontend: " + safeUsedTokens + "/" + safeMaxTokens);
        });
    }

    /**
     * Keep usage counters non-negative before they cross the JavaScript bridge.
     * Malformed or incomplete SDK usage payloads must not produce negative values
     * in the context tooltip.
     */
    static int normalizeUsageValue(int value) {
        return Math.max(0, value);
    }

    /**
     * Calculate a bounded usage percentage for the context indicator.
     */
    static double calculateUsagePercentage(int usedTokens, int maxTokens) {
        if (maxTokens <= 0) {
            return 0.0;
        }
        double percentage = usedTokens * 100.0 / maxTokens;
        return Math.max(0.0, Math.min(100.0, percentage));
    }

    @Override
    public void onUserMessageUuidPatched(String content, String uuid) {
        if (isInactive()) {
            return;
        }
        // The daemon has just named the prompt's record. Write it into the one
        // authoritative ledger immediately; the view must not keep a second
        // copy or match prompts by text.
        streamCoalescer.recordUserMessage(uuid, content);
    }

    @Override
    public void onTaskEvent(String eventJson) {
        if (isInactive() || eventJson == null || eventJson.trim().isEmpty()) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            publish("task.event", getTargetSessionId(), b -> b.json("event", eventJson));
        });
    }

    @Override
    public void onTodoUpdated(String jsonContent) {
        if (isInactive() || jsonContent == null || jsonContent.trim().isEmpty()) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            publish("todos.updated", getTargetSessionId(), b -> b.json("todos", jsonContent));
        });
    }

    @Override
    public void onSubagentStatus(String jsonContent) {
        if (isInactive() || jsonContent == null || jsonContent.trim().isEmpty()) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            // Always routed to the parent tab: core tags the marker with the
            // parent session, and `publish` uses this adapter's own session.
            publish("subagent.status", getTargetSessionId(), b -> b.json("subagent", jsonContent));
        });
    }

    @Override
    public void onQuestionRequested(String jsonContent) {
        if (isInactive() || jsonContent == null || jsonContent.trim().isEmpty()) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            permissionHandler.onQuestionRequested(jsonContent, getTargetSessionId());
        });
    }

    @Override
    public void onPromptClosed(String kind, String jsonContent) {
        if (isInactive() || jsonContent == null || jsonContent.trim().isEmpty()) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            permissionHandler.onPromptClosed(kind, jsonContent);
        });
    }

    @Override
    public void onRevertStateUpdate(boolean hasRevert, String messageId) {
        if (isInactive()) {
            return;
        }
        com.google.gson.JsonObject payload = new com.google.gson.JsonObject();
        payload.addProperty("hasRevert", hasRevert);
        if (messageId != null && !messageId.isBlank()) {
            payload.addProperty("messageId", messageId);
        } else {
            payload.add("messageId", com.google.gson.JsonNull.INSTANCE);
        }
        final String jsonStr = payload.toString();
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            publish("revert.changed", getTargetSessionId(), b -> b.json("state", jsonStr));
        });
    }

    /**
     * Forward a server-side message deletion to the webview.
     *
     * <p>The payload is a bare JSON array of opencode message ids, matching the
     * shape the webview's {@code onMessagesRemoved} handler parses. It is sent
     * BEFORE the follow-up {@code updateMessages} snapshot, so the webview's list
     * has already shrunk by the time the (also shorter) snapshot lands — which is
     * what stops its shrink-protection from restoring the voided tail.</p>
     */
    @Override
    public void onMessagesRemoved(java.util.List<String> messageIds) {
        if (isInactive() || messageIds == null || messageIds.isEmpty()) {
            return;
        }
        com.google.gson.JsonArray payload = new com.google.gson.JsonArray();
        for (String id : messageIds) {
            if (id != null && !id.isBlank()) {
                payload.add(id);
            }
        }
        if (payload.isEmpty()) {
            return;
        }
        final String jsonStr = payload.toString();
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            publish("message.removed", getTargetSessionId(), b -> b.json("removed", jsonStr));
        });
    }

    /**
     * One older history page was prepended to this session's transcript.
     *
     * <p>Named event: the transcript belongs to a tab, so there is no
     * window-level meaning. The payload is the same message array a snapshot
     * carries, and the webview prepends it by message identity (the page and
     * the transcript overlap at the boundary).</p>
     */
    @Override
    public void onMessagesPrepended(String messagesJson) {
        if (isInactive() || messagesJson == null || messagesJson.isBlank()) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            publish("message.prepended", getTargetSessionId(), b -> b.json("messages", messagesJson));
        });
    }

    /** This tab's transcript paging window ({@code history.window}). */
    @Override
    public void onHistoryWindow(String json) {
        if (isInactive() || json == null || json.isBlank()) {
            return;
        }
        com.google.gson.JsonObject snapshot;
        try {
            snapshot = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException e) {
            LOG.warn("Ignoring malformed history window payload: " + e.getMessage());
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (isInactive()) {
                return;
            }
            publish("history.window", getTargetSessionId(), b -> {
                for (java.util.Map.Entry<String, com.google.gson.JsonElement> entry : snapshot.entrySet()) {
                    b.field(entry.getKey(), entry.getValue());
                }
                return b;
            });
        });
    }

    @Override
    public void onFlushMessageUpdate() {
        if (isInactive()) {
            return;
        }
        streamCoalescer.flush(null);
    }

    /**
     * Dispose internal resources. Call when the parent window is disposed.
     */
    public void dispose() {
        deactivate();
    }
}
