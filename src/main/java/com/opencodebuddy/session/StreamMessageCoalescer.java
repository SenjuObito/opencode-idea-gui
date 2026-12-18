package com.opencodebuddy.session;

import com.opencodebuddy.handler.core.HandlerContext;
import com.opencodebuddy.transcript.TranscriptLog;
import com.opencodebuddy.util.MessageJsonConverter;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.opencodebuddy.tab.TabEvent;
import com.opencodebuddy.tab.TabEventSink;
import com.intellij.ui.jcef.JBCefBrowser;
import com.intellij.util.Alarm;

import java.util.List;
import java.util.function.LongConsumer;

/**
 * Coalesces streaming message updates to throttle webview pushes.
 * Batches rapid onMessageUpdate callbacks into periodic UI refreshes
 * to avoid overwhelming the JCEF browser.
 */
public class StreamMessageCoalescer {

    private static final Logger LOG = Logger.getInstance(StreamMessageCoalescer.class);
    private static final int UPDATE_INTERVAL_MS = 50;
    private static final int LARGE_UPDATE_PAYLOAD_CHARS = 150_000;
    private static final long SLOW_PAYLOAD_BUILD_MS = 25L;

    // FIX: Adaptive throttling to prevent JCEF IPC saturation during long streams.
    // When the full message JSON is large, V8 must parse the entire string literal
    // on every executeJavaScript call.  At 50ms intervals with 200KB+ payloads,
    // the renderer thread falls behind and enters a death spiral where IPC messages
    // pile up and ALL JavaScript calls (including onContentDelta) are blocked.
    //
    // Strategy: during active streaming, scale the coalescing interval based on the
    // last observed payload size.  Content updates still arrive via onContentDelta
    // (tiny payloads, <1KB), so the user sees streaming text.  Only the full message
    // list refresh (updateMessages) is throttled.
    private static final int LARGE_PAYLOAD_THRESHOLD = 100_000;   // 100KB
    private static final int MEDIUM_INTERVAL_MS = 500;             // 100-200KB
    private static final int LARGE_INTERVAL_MS = 2_000;            // 200-500KB
    private static final int XLARGE_INTERVAL_MS = 5_000;           // >500KB

    // During streaming, delta channel (onContentDelta/onThinkingDelta) provides
    // real-time character-by-character updates.  updateMessages carries authoritative
    // raw blocks (tool_use, tool_result, etc.) and is the ONLY channel that can
    // surface structural changes to the frontend.  Keep this minimum tight so that
    // newly-arrived tool_use / tool_result blocks show up promptly instead of
    // appearing to "stick" at the bottom while the user waits for an answer.
    // The adaptive thresholds above will still scale up for large payloads.
    private static final int STREAMING_MIN_INTERVAL_MS = 150;

    // FIX: Heartbeat interval during streaming.  During tool execution phases
    // (command execution, file operations, etc.), no content deltas or message
    // updates arrive from the SDK.  Without a heartbeat, the frontend stall
    // watchdog may falsely trigger and prematurely end the streaming state.
    // This lightweight signal keeps the frontend watchdog alive.
    private static final int HEARTBEAT_INTERVAL_MS = 10_000;       // 10s

    /**
     * Identity + version + content, captured together by the owning
     * {@link com.opencodebuddy.tab.TabRecord}.
     *
     * <p>Never split this back into separate fields: the bug this replaced
     * was a frame addressed to one tab while carrying another tab's ledger.</p>
     */
    private volatile com.opencodebuddy.tab.TabStreamRef ref =
            com.opencodebuddy.tab.TabStreamRef.EMPTY;

    private final Object lock = new Object();
    private final Alarm updateAlarm = new Alarm(Alarm.ThreadToUse.SWING_THREAD);
    private final Alarm heartbeatAlarm = new Alarm(Alarm.ThreadToUse.SWING_THREAD);
    private final Alarm transcriptAlarm = new Alarm(Alarm.ThreadToUse.SWING_THREAD);
    private volatile boolean streamActive = false;
    private volatile boolean updateScheduled = false;
    private volatile boolean transcriptPublishScheduled = false;
    private volatile long lastUpdateAtMs = 0L;
    private volatile long updateSequence = 0L;
    // Written from the pooled thread in sendToWebView, read from EDT/schedulePush via
    // effectiveIntervalMs().  Volatile guarantees visibility but not atomicity with the
    // lock-protected fields.  This is intentional: a one-cycle stale read only means the
    // interval adapts one push later — acceptable for a best-effort throttling heuristic.
    private volatile int lastPayloadChars = 0;
    // Highest sequence actually handed to the webview. Ordering is enforced against THIS,
    // not against updateSequence: updateSequence only means "newer data is queued", which
    // is not a reason to drop the in-flight frame. See sendToWebView for why that matters.
    private volatile long lastPushedSequence = 0L;
    private volatile List<OpencodeSession.Message> pendingMessages = null;
    private volatile List<OpencodeSession.Message> lastSnapshot = null;

    private final JsCallbackTarget callbackTarget;
    /** Where the coalescer's named events go. */
    private final TabEventSink eventSink;

    /**
     * Callback interface to push data to the webview.
     */
    public interface JsCallbackTarget {
        JBCefBrowser getBrowser();
        boolean isDisposed();
        HandlerContext getHandlerContext();

        /**
         * Legacy metadata source for targets that do not carry a session in
         * their {@link com.opencodebuddy.tab.TabStreamRef}.
         *
         * <p>Never used for identity, routing or ledger selection: those come
         * from the ref only. It exists for harnesses and for the tab-less
         * window channel, where the provider/model and live assistant have to
         * be read from somewhere. Defaults to {@code null}.</p>
         */
        default OpencodeSession getSession() {
            return null;
        }

        /**
         * Fired when the stream transitions to inactive (end of a turn's
         * streaming segment). Lets the host run work that was deferred while the
         * stream was active — e.g. a session_updated reload held back so it does
         * not disturb the streaming bubble or race SessionState mutations.
         * Default no-op so existing targets need not implement it.
         */
        default void onStreamEnded() {}
    }

    /** The confirmed window as it is sent: the whole list, never a suffix. */
    record MessageTransport(List<OpencodeSession.Message> messages) {}

    public StreamMessageCoalescer(TabEventSink eventSink, JsCallbackTarget callbackTarget) {
        this(null, null, eventSink, callbackTarget);
    }

    public StreamMessageCoalescer(String sessionId, TabEventSink eventSink, JsCallbackTarget callbackTarget) {
        this(sessionId, null, eventSink, callbackTarget);
    }

    public StreamMessageCoalescer(
            String sessionId,
            String tabId,
            TabEventSink eventSink,
            JsCallbackTarget callbackTarget
    ) {
        this.ref = new com.opencodebuddy.tab.TabStreamRef(
                tabId, sessionId, "", 0L, null, null);
        this.eventSink = eventSink;
        this.callbackTarget = callbackTarget;
    }

    /** The immutable snapshot every frame is built from. */
    public com.opencodebuddy.tab.TabStreamRef getRef() {
        return ref;
    }

    public void setRef(com.opencodebuddy.tab.TabStreamRef next) {
        this.ref = next != null ? next : com.opencodebuddy.tab.TabStreamRef.EMPTY;
    }

    public String getSessionId() {
        return ref.sessionId();
    }

    /**
     * The tab this coalescer belongs to.
     *
     * <p>The tab id is the stable identity of the conversation; the session id
     * only exists once the daemon has answered. Every snapshot therefore
     * carries both, so the webview can route it to exactly one tab instead of
     * looking the owner up by session id.</p>
     */
    public String getTabId() {
        return ref.tabId();
    }

    /** The epoch stamped on every transcript frame this coalescer publishes. */
    public long getTabEpoch() {
        return ref.tabEpoch();
    }

    /**
     * Publish a named event to the webview.
     *
     * <p>The coalescer knows what the event means (a snapshot, a tail, a
     * heartbeat); the sink knows where it goes.</p>
     */
    private void publish(String type, java.util.function.UnaryOperator<TabEvent.Builder> content) {
        if (eventSink == null) {
            return;
        }
        eventSink.publish(content.apply(TabEvent.of(type)).build());
    }

    /**
     * The session id stamped on every snapshot this coalescer pushes.
     *
     * <p>{@code null} means un-attributable. It is deliberately not coerced to
     * {@code ""}: an empty id is what the frontend used to read as "the session
     * currently on screen", so a snapshot from a session whose id had not been
     * reported yet silently overwrote the active tab's messages.</p>
     *
     * @return the session id, or {@code null} before it has been resolved
     */
    private String getTargetSessionId() {
        return ref.routableSessionId();
    }

    /** One-shot warning so a frame with no identity is visible instead of silent. */
    private volatile boolean unattributedWarned = false;

    /**
     * Report (once) a frame that can name neither its tab nor its session.
     *
     * <p>Such a frame is the only one that has to be dropped: it has no honest
     * destination. A frame that knows its tab is routable even before the
     * daemon has reported the session id.</p>
     */
    private void warnUnattributedOnce() {
        if (unattributedWarned) {
            return;
        }
        unattributedWarned = true;
        LOG.warn("StreamMessageCoalescer has neither a tab id nor a session id; snapshots are dropped");
    }

    /**
     * Enqueue a message update for coalesced delivery.
     */
    public void enqueue(List<OpencodeSession.Message> messages) {
        if (callbackTarget.isDisposed()) {
            return;
        }
        // Defensive copy: the caller's list may be mutated on another thread,
        // so we snapshot it here to guarantee a consistent read in sendToWebView.
        final List<OpencodeSession.Message> snapshot = List.copyOf(messages);
        synchronized (lock) {
            pendingMessages = snapshot;
        }
        schedulePush();
        // Restart heartbeat timer: real data just arrived, so the next heartbeat
        // should fire HEARTBEAT_INTERVAL_MS from now, not from the last heartbeat.
        if (streamActive) {
            startHeartbeat();
        }
    }

    /**
     * Notify that a stream has started.
     */
    public void onStreamStart() {
        synchronized (lock) {
            streamActive = true;
        }
        startHeartbeat();
    }

    /**
     * Notify that a stream has ended.
     */
    public void onStreamEnd() {
        heartbeatAlarm.cancelAllRequests();
        synchronized (lock) {
            streamActive = false;
            lastPayloadChars = 0;  // Reset so post-stream flush uses normal interval
        }
        // Notify the host that the stream went inactive, so it can drain work
        // deferred during streaming (e.g. a background session_updated reload).
        // Done outside the lock: the host may synchronously schedule EDT work,
        // and holding `lock` across a foreign callback risks lock-ordering issues.
        callbackTarget.onStreamEnded();
    }

    /**
     * Reset stream state (e.g., on new session creation).
     *
     * @return the post-reset update sequence, to be forwarded to the frontend as
     *     a "sequence barrier". Any stale updateMessages from the previous
     *     session that were already dispatched to JS (and are queued in the JCEF
     *     IPC channel) carry a strictly smaller sequence, so the frontend's
     *     {@code __minAcceptedUpdateSequence} guard rejects them. This closes the
     *     race where a delayed old snapshot repopulates a list that "new session"
     *     just cleared.
     */
    public long resetStreamState() {
        updateAlarm.cancelAllRequests();
        heartbeatAlarm.cancelAllRequests();
        synchronized (lock) {
            streamActive = false;
            updateScheduled = false;
            pendingMessages = null;
            lastSnapshot = null;
            lastUpdateAtMs = 0L;
            lastPayloadChars = 0;
            // Raise the ordering floor as well: frames still in flight from the previous
            // session carry a smaller sequence and must not repopulate the list we cleared.
            lastPushedSequence = ++updateSequence;
            return lastPushedSequence;
        }
    }

    public boolean isStreamActive() {
        return streamActive;
    }

    /**
     * Flush any pending messages immediately and optionally run a callback afterwards.
     */
    public void flush(LongConsumer afterFlushOnEdt) {
        if (callbackTarget.isDisposed()) {
            return;
        }

        final List<OpencodeSession.Message> snapshot;
        final long sequence;
        synchronized (lock) {
            updateAlarm.cancelAllRequests();
            updateScheduled = false;
            snapshot = pendingMessages != null ? pendingMessages : lastSnapshot;
            pendingMessages = null;
            sequence = ++updateSequence;
        }

        if (snapshot == null) {
            if (afterFlushOnEdt != null) {
                final long finalSequence = sequence;
                ApplicationManager.getApplication().invokeLater(() -> afterFlushOnEdt.accept(finalSequence));
            }
            return;
        }

        sendToWebView(snapshot, sequence, afterFlushOnEdt);
    }

    /**
     * Dispose internal resources.
     */
    public void dispose() {
        try {
            updateAlarm.cancelAllRequests();
            updateAlarm.dispose();
        } catch (Exception e) {
            LOG.warn("Failed to dispose stream message update alarm: " + e.getMessage());
        }
        try {
            heartbeatAlarm.cancelAllRequests();
            heartbeatAlarm.dispose();
        } catch (Exception e) {
            LOG.warn("Failed to dispose heartbeat alarm: " + e.getMessage());
        }
        try {
            transcriptAlarm.cancelAllRequests();
            transcriptAlarm.dispose();
        } catch (Exception e) {
            LOG.warn("Failed to dispose transcript publish alarm: " + e.getMessage());
        }
    }

    /**
     * Compute the effective coalescing interval.  During streaming, scale the
     * interval based on the last observed payload size to prevent JCEF overload.
     */
    private int effectiveIntervalMs() {
        if (!streamActive) {
            return UPDATE_INTERVAL_MS;
        }
        int chars = lastPayloadChars;
        int interval;
        if (chars > 500_000) {
            interval = XLARGE_INTERVAL_MS;
        } else if (chars > 200_000) {
            interval = LARGE_INTERVAL_MS;
        } else if (chars > LARGE_PAYLOAD_THRESHOLD) {
            interval = MEDIUM_INTERVAL_MS;
        } else {
            return STREAMING_MIN_INTERVAL_MS;
        }
        if (LOG.isDebugEnabled()) {
            LOG.debug("[AdaptiveThrottle] payload=" + chars + " chars → interval=" + interval + "ms");
        }
        return interval;
    }

    private void schedulePush() {
        if (callbackTarget.isDisposed()) {
            return;
        }

        final int delayMs;
        synchronized (lock) {
            if (updateScheduled) {
                return;
            }
            int intervalMs = effectiveIntervalMs();
            long elapsed = System.currentTimeMillis() - lastUpdateAtMs;
            delayMs = (int) Math.max(0L, intervalMs - elapsed);
            updateScheduled = true;
            ++updateSequence;
        }

        updateAlarm.addRequest(() -> {
            final List<OpencodeSession.Message> snapshot;
            final long sequence;
            synchronized (lock) {
                updateScheduled = false;
                lastUpdateAtMs = System.currentTimeMillis();
                snapshot = pendingMessages;
                pendingMessages = null;
                sequence = updateSequence;
            }

            if (callbackTarget.isDisposed()) {
                return;
            }

            if (snapshot != null) {
                sendToWebView(snapshot, sequence, null);
            }

            boolean hasPending;
            synchronized (lock) {
                hasPending = pendingMessages != null;
            }
            if (hasPending && !callbackTarget.isDisposed()) {
                schedulePush();
            }
        }, delayMs);
    }

    /**
     * Write the prompt's record as soon as the daemon names it.
     *
     * <p>The daemon already returns the user message id. Waiting for a second
     * record fact, or reconstructing a local bubble in the view, creates a
     * second source and a text-matching cleanup. This upserts the authoritative
     * row and publishes its stage in the same turn.</p>
     */
    public void recordUserMessage(String messageId, String content) {
        TranscriptLog log = ref.ledger();
        if (log == null) {
            return;
        }
        log.upsertUserMessage(messageId, content);
        requestTranscriptPublish();
    }

    /**
     * Publish ledger changes without waiting for a legacy snapshot.
     *
     * <p>Record facts update the ledger on their own. The stage must follow the
     * fact, not the old `updateMessages` cadence: a user prompt has no live
     * assistant row to carry it, so coupling the two is what made a sent bubble
     * wait for an answer that might never come.</p>
     */
    public void requestTranscriptPublish() {
        if (callbackTarget.isDisposed()) {
            return;
        }
        synchronized (lock) {
            if (transcriptPublishScheduled) {
                return;
            }
            transcriptPublishScheduled = true;
        }
        // Capture the owning tab's snapshot when the publish is requested. A
        // later rebind must not retroactively change which tab/ledger this
        // frame belongs to.
        final com.opencodebuddy.tab.TabStreamRef snapshot = ref;
        transcriptAlarm.addRequest(() -> {
            synchronized (lock) {
                transcriptPublishScheduled = false;
            }
            publishTranscript(snapshot);
        }, 50);
    }

    /**
     * Publish the ledger's pending changes synchronously, cancelling a delayed
     * stage request.
     *
     * <p>Used by the tab turn owner when settling: the view must receive the
     * final record changes before it receives {@code turn.ended}, and that
     * ordering belongs to the settlement, not to a 50 ms timer racing the
     * terminal event. The terminal event is enqueued through the same per-tab
     * lane right after this call returns.</p>
     */
    public void flushTranscriptNow() {
        if (callbackTarget.isDisposed()) {
            return;
        }
        final com.opencodebuddy.tab.TabStreamRef snapshot = ref;
        synchronized (lock) {
            transcriptAlarm.cancelAllRequests();
            transcriptPublishScheduled = false;
        }
        publishTranscript(snapshot);
    }

    /**
     * Dual-write the record-level transcript beside the legacy snapshot.
     *
     * <p>`transcript.open` replaces a view's document; `transcript.stage` folds
     * one drain of facts into it. A view that has a strictly older revision
     * applies the stage; a view that has none (or an older epoch) asks for an
     * open. There is no "assume the client has it" path.</p>
     */
    private void publishTranscript(com.opencodebuddy.tab.TabStreamRef snapshot) {
        final com.opencodebuddy.tab.TabStreamRef captured = snapshot != null ? snapshot : ref;
        TranscriptLog log = captured.ledger();
        if (log == null) {
            return;
        }
        OpencodeSession owner = captured.session();
        if (owner != null) {
            log.syncError(currentErrorText(owner));
        }
        boolean full = log.consumeFullReload();
        TranscriptLog.Changes changes = log.drainChanges();
        final String tab = captured.tabId();
        final String targetSession = captured.routableSessionId();
        final String engineEpoch = captured.engineEpoch();
        final long tabEpoch = captured.tabEpoch();
        if (full) {
            final java.util.List<com.google.gson.JsonObject> allRecords = log.toJson();
            final String fullJson = new com.google.gson.Gson().toJson(allRecords);
            final long revision = log.revision();
            final int loadedFrom = log.loadedFrom();
            final boolean hasEarlier = log.hasEarlier();
            final int chunkSize = 200;
            if (fullJson.length() > 256_000 && allRecords.size() > chunkSize) {
                final int total = (allRecords.size() + chunkSize - 1) / chunkSize;
                for (int i = 0; i < total; i++) {
                    final int index = i;
                    final int from = i * chunkSize;
                    final int to = Math.min(allRecords.size(), from + chunkSize);
                    final String chunkJson = new com.google.gson.Gson().toJson(allRecords.subList(from, to));
                    publish("transcript.open", b -> b
                            .session(targetSession)
                            .tab(tab)
                            .field("engineEpoch", engineEpoch)
                            .field("tabEpoch", tabEpoch)
                            .field("revision", revision)
                            .field("loadedFrom", loadedFrom)
                            .field("hasEarlier", hasEarlier)
                            .field("chunkIndex", index)
                            .field("chunkTotal", total)
                            .field("records", chunkJson));
                }
                return;
            }
            publish("transcript.open", b -> b
                    .session(targetSession)
                    .tab(tab)
                    .field("engineEpoch", engineEpoch)
                    .field("tabEpoch", tabEpoch)
                    .field("revision", revision)
                    .field("loadedFrom", loadedFrom)
                    .field("hasEarlier", hasEarlier)
                    .field("records", fullJson));
            return;
        }
        TranscriptLog.Pull pull = log.consumePull();
        if (pull != null) {
            final String pullJson = new com.google.gson.Gson().toJson(pull.records());
            final long pullRevision = pull.revision();
            final int pullLoadedFrom = pull.loadedFrom();
            final boolean pullHasEarlier = pull.hasEarlier();
            publish("transcript.pull", b -> b
                    .session(targetSession)
                    .tab(tab)
                    .field("engineEpoch", engineEpoch)
                    .field("tabEpoch", tabEpoch)
                    .field("revision", pullRevision)
                    .field("loadedFrom", pullLoadedFrom)
                    .field("hasEarlier", pullHasEarlier)
                    .field("records", pullJson));
        }
        com.google.gson.JsonArray ops = new com.google.gson.JsonArray();
        for (com.google.gson.JsonObject record : changes.upserts()) {
            com.google.gson.JsonObject op = new com.google.gson.JsonObject();
            op.addProperty("op", "upsert");
            op.add("record", record);
            ops.add(op);
        }
        for (String id : changes.removed()) {
            com.google.gson.JsonObject op = new com.google.gson.JsonObject();
            op.addProperty("op", "drop");
            op.addProperty("id", id);
            ops.add(op);
        }
        final String opsJson = new com.google.gson.Gson().toJson(ops);
        final long revision = changes.revision();
        final long baseRevision = changes.baseRevision();
        publish("transcript.stage", b -> b
                .session(targetSession)
                .tab(tab)
                .field("engineEpoch", engineEpoch)
                .field("tabEpoch", tabEpoch)
                .field("baseRevision", baseRevision)
                .field("revision", revision)
                .field("ops", opsJson));
    }

    /** The terminal error this session should show, from either carrier. */
    private static String currentErrorText(OpencodeSession owner) {
        String error = owner.getState().getError();
        if (error != null && !error.isBlank()) {
            return error;
        }
        java.util.List<OpencodeSession.Message> messages = owner.getState().getMessages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            OpencodeSession.Message message = messages.get(i);
            if (message != null && message.type == OpencodeSession.Message.Type.ERROR) {
                return message.content;
            }
        }
        return null;
    }

    private void sendToWebView(
            List<OpencodeSession.Message> messages,
            long sequence,
            LongConsumer afterSendOnEdt
    ) {        // Keep the snapshot for potential re-flush after webview reload/recreate.
        synchronized (lock) {
            lastSnapshot = messages;
        }

        // Confirmed history and the draft are different facts. The draft is
        // read at serialization time (the final frame clears it, which is how
        // the webview learns the draft has been committed).
        //
        // Identity, version and ledger come from `ref` alone. The fallback to
        // the callback target is only for legacy metadata (live assistant and
        // provider/model) when a harness constructs a coalescer without a
        // session object; it can never change which tab or ledger is published.
        final com.opencodebuddy.tab.TabStreamRef snapshot = ref;
        OpencodeSession refOwner = snapshot.session();
        final OpencodeSession owner = refOwner != null ? refOwner : callbackTarget.getSession();
        OpencodeSession.Message candidateLive = owner != null ? owner.getState().getLiveAssistant() : null;
        SessionState.MessageWindow window = SessionState.projectWindow(messages, candidateLive);
        final List<OpencodeSession.Message> confirmed = window.confirmed();
        final OpencodeSession.Message live = window.live();

        final List<OpencodeSession.Message> transportMessages =
                selectMessageTransport(confirmed).messages();

        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            final int payloadChars;
            final long payloadBuildMs;
            final String messagesJson;
            final String liveJson;
            try {
                long buildStartedAt = System.nanoTime();
                messagesJson = MessageJsonConverter.convertMessagesToJson(transportMessages);
                liveJson = live != null ? MessageJsonConverter.convertMessageToJson(live) : null;
                payloadChars = messagesJson.length() + (liveJson != null ? liveJson.length() : 0);
                payloadBuildMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - buildStartedAt);

                // FIX: Record payload size for adaptive throttling
                lastPayloadChars = payloadChars;

                if (payloadChars >= LARGE_UPDATE_PAYLOAD_CHARS || payloadBuildMs >= SLOW_PAYLOAD_BUILD_MS) {
                    LOG.info("[WebviewTransport] updateMessages payload chars=" + payloadChars
                            + ", messages=" + messages.size()
                            + ", transportedMessages=" + transportMessages.size()
                            + ", live=" + (live != null)
                            + ", buildMs=" + payloadBuildMs
                            + ", sequence=" + sequence);
                } else if (LOG.isDebugEnabled()) {
                    LOG.debug("[WebviewTransport] updateMessages payload chars=" + payloadChars
                            + ", messages=" + messages.size()
                            + ", transportedMessages=" + transportMessages.size()
                            + ", live=" + (live != null)
                            + ", buildMs=" + payloadBuildMs
                            + ", sequence=" + sequence);
                }
            } catch (Exception e) {
                LOG.warn("Failed to serialize messages for streaming update: " + e.getMessage(), e);
                if (afterSendOnEdt != null) {
                    final long finalSequence = sequence;
                    ApplicationManager.getApplication().invokeLater(() -> afterSendOnEdt.accept(finalSequence));
                }
                return;
            }

            ApplicationManager.getApplication().invokeLater(() -> {
                if (callbackTarget.isDisposed()) {
                    // FIX: Still run afterSendOnEdt even when disposed, so that
                    // onStreamEnd/showLoading(false) callbacks execute and clear
                    // streaming state. Without this, a dispose race leaves the
                    // frontend permanently stuck in "responding" state.
                    if (afterSendOnEdt != null) {
                        afterSendOnEdt.accept(sequence);
                    }
                    return;
                }

                final long pushSequence;
                synchronized (lock) {
                    // Drop ONLY genuinely out-of-order frames: a snapshot whose
                    // (large-payload-delayed) invokeLater lands after a newer one already
                    // reached the webview would roll the list backwards.
                    //
                    // A frame that is merely older than `updateSequence` is NOT stale.
                    // Snapshots grow monotonically within a turn, so a frame whose
                    // sequence is >= the last pushed one carries content that is a
                    // superset of whatever the webview already shows — pushing it is
                    // forward progress, never a regression, even if a newer one is still
                    // queued. The previous `sequence != updateSequence` check treated
                    // "newer data is queued" as "this frame is obsolete" and dropped it.
                    // Because the payload serializes off-EDT, any enqueue arriving in
                    // that window advanced updateSequence, so frame after frame was
                    // discarded during dense streaming and structural blocks
                    // (tool_use / tool_result) never reached the frontend until the
                    // stream-end flush. Meanwhile onContentDelta kept flowing, so text
                    // was appended to whichever assistant message the frontend last knew
                    // about.
                    //
                    // The frontend's __minAcceptedUpdateSequence guard applies the same
                    // ordering rule on its side, so this is not the only line of defence.
                    if (sequence < lastPushedSequence) {
                        if (afterSendOnEdt != null) {
                            afterSendOnEdt.accept(sequence);
                        }
                        return;
                    }
                    pushSequence = sequence;
                    lastPushedSequence = sequence;
                }

                // FIX: Wrap callJavaScript in try-catch so that a JCEF failure
                // (e.g., large payload rejection, disposed browser race) does not
                // prevent afterSendOnEdt from running.  When afterSendOnEdt carries
                // the onStreamEnd signal, failing to run it permanently freezes the UI.
                try {
                    // Address the frame by tab whenever the tab is known, and by
                    // session otherwise. A snapshot that arrives before the daemon
                    // has reported the session id is still the truth about *this*
                    // tab's conversation: dropping it left the user's just-sent
                    // message represented only by the frontend's optimistic bubble,
                    // which vanished as soon as the assistant placeholder landed.
                    // Only a frame that can name neither a tab nor a session is
                    // unattributable, and only that one is dropped.
                    final String targetSession = snapshot.routableSessionId();
                    final boolean hasTab = snapshot.hasTab();
                    if (targetSession == null && !hasTab) {
                        warnUnattributedOnce();
                        if (afterSendOnEdt != null) {
                            afterSendOnEdt.accept(sequence);
                        }
                        return;
                    }
                    String usageSessionId = targetSession;
                    if (usageSessionId == null && owner != null) {
                        usageSessionId = owner.getSessionId();
                    }
                    MessageJsonConverter.pushUsageUpdateFromMessages(
                            messages,
                            usageSessionId,
                            owner != null ? owner.getProvider() : null,
                            owner != null ? owner.getModel() : null,
                            callbackTarget.getHandlerContext()
                    );
                    // Dual-write the record-level transcript beside the legacy
                    // snapshot/tail. The view keeps both during the migration;
                    // `open` resets a view, `stage` folds one drain of facts.
                    if (snapshot.ledger() != null) {
                        publishTranscript(snapshot);
                    } else {
                        // No ledger (legacy harness/bootstrap): keep the old frame
                        // so the caller still sees the window.
                        publish("message.snapshot", b -> b
                                .session(targetSession)
                                .tab(snapshot.tabId())
                                .field("messages", messagesJson)
                                .json("live", liveJson)
                                .field("sequence", pushSequence));
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to push updateMessages to webview (payload chars="
                            + messagesJson.length() + "): " + e.getMessage(), e);
                }

                if (afterSendOnEdt != null) {
                    afterSendOnEdt.accept(pushSequence);
                }
            });
        });
    }

    static MessageTransport selectMessageTransport(List<OpencodeSession.Message> messages) {
        return new MessageTransport(messages);
    }

    // ===== Streaming heartbeat =====

    /**
     * Start (or restart) the periodic heartbeat during streaming.
     * Sends a lightweight JS signal to the frontend to prevent the stall
     * watchdog from falsely triggering during tool execution phases where
     * no content deltas or message updates arrive from the SDK.
     */
    private void startHeartbeat() {
        heartbeatAlarm.cancelAllRequests();
        scheduleHeartbeat();
    }

    private void scheduleHeartbeat() {
        if (!streamActive || callbackTarget.isDisposed()) {
            return;
        }
        heartbeatAlarm.addRequest(() -> {
            if (!streamActive || callbackTarget.isDisposed()) {
                return;
            }
            try {
                publish("turn.heartbeat", b -> b.session(getTargetSessionId()).tab(ref.tabId()));
                if (LOG.isDebugEnabled()) {
                    LOG.debug("[Heartbeat] Sent streaming heartbeat to frontend");
                }
            } catch (Exception e) {
                LOG.warn("[Heartbeat] Failed to send heartbeat: " + e.getMessage());
            }
            // Schedule next heartbeat
            scheduleHeartbeat();
        }, HEARTBEAT_INTERVAL_MS);
    }
}
