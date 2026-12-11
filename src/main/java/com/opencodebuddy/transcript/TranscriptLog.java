package com.opencodebuddy.transcript;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * One tab's transcript ledger: an id-keyed row table plus a version.
 *
 * <p>This is the host-side source of truth for a tab's conversation. It only
 * accepts three kinds of write — upsert a record, merge a part/append a delta,
 * and remove by id — so "replace the whole list" has no representation here.
 * That is deliberate: a lossy server projection can never overwrite it.</p>
 *
 * <p>Order is the engine's order (creation time, then arrival for ties), never
 * "the order the host happened to see". A reload or a replayed page therefore
 * cannot reorder the conversation.</p>
 */
public final class TranscriptLog {

    private final Map<String, TranscriptRecord> byId = new LinkedHashMap<>();
    private final List<String> order = new ArrayList<>();
    /** Records changed since the last drain (upsert direction). */
    private final Set<String> dirtyUpserts = new LinkedHashSet<>();
    /** Records removed since the last drain. */
    private final Set<String> dirtyRemovals = new LinkedHashSet<>();
    /**
     * Turns the engine has started but not settled yet.
     *
     * <p>A record's own status only says that one engine message finished, not
     * that the prompt turn is over. While a turn is open, its assistant rows are
     * kept streaming so the view cannot project a final duration from an
     * intermediate tool step.</p>
     */
    private final Set<String> openTurns = new LinkedHashSet<>();
    /** A cold start (or a full snapshot) must be sent instead of a stage. */
    private boolean fullReloadPending = true;
    /**
     * Prompt rows the host wrote before the engine named them.
     *
     * <p>Chat is serial per tab, so the oldest unconfirmed prompt pairs with the
     * next engine user record. The queue is identity, not text: no content
     * matching is involved.</p>
     */
    private final Deque<String> pendingPromptIds = new ArrayDeque<>();
    /**
     * Exact send request → provisional prompt row. The request id is the link
     * the daemon names on `[TURN_START]`; the queue above remains only for the
     * legacy engine-echo path and is never used to guess a v2 prompt.
     */
    private final Map<String, String> pendingPromptByRequestId = new HashMap<>();
    /** A past page waiting to be delivered as its own `pull` frame. */
    private List<JsonObject> pendingPull = null;
    private boolean pendingPullEarlier;
    private long revision;
    /** The revision the view is known to have (updated on every drain). */
    private long deliveredRevision;
    /** How many newest records the ledger currently covers (paging boundary). */
    private int loadedFrom;
    private boolean hasEarlier;

    public synchronized long revision() {
        return revision;
    }

    public synchronized int size() {
        return order.size();
    }

    public synchronized int loadedFrom() {
        return loadedFrom;
    }

    public synchronized boolean hasEarlier() {
        return hasEarlier;
    }

    public synchronized boolean isEmpty() {
        return order.isEmpty();
    }

    public synchronized TranscriptRecord get(String id) {
        return byId.get(id);
    }

    public synchronized List<TranscriptRecord> records() {
        List<TranscriptRecord> copy = new ArrayList<>(order.size());
        for (String id : order) {
            TranscriptRecord record = byId.get(id);
            if (record != null) {
                copy.add(record.copy());
            }
        }
        return copy;
    }

    public synchronized Set<String> ids() {
        return new LinkedHashSet<>(order);
    }

    /**
     * Mark one prompt turn as open. Its assistant rows stay streaming even if
     * the engine finishes an intermediate message first.
     */
    public synchronized void beginTurn(String turnID) {
        if (turnID != null && !turnID.isBlank()) {
            openTurns.add(turnID);
        }
    }

    /**
     * Settle a prompt turn and write its terminal status/time into every
     * assistant row that belongs to it.
     *
     * <p>This is the host-side fact the view projects its duration from. A
     * missing turn id falls back to the last still-streaming assistant row so
     * engines that do not emit {@code [TURN_START]} settle on their own stream
     * end.</p>
     */
    public synchronized void settleTurn(String turnID, TranscriptRecord.Status status, long completedAt) {
        String target = turnID == null ? "" : turnID.trim();
        if (target.isEmpty()) {
            for (int i = order.size() - 1; i >= 0; i--) {
                TranscriptRecord record = byId.get(order.get(i));
                if (record != null && "assistant".equals(record.role())
                        && record.status() == TranscriptRecord.Status.STREAMING) {
                    target = record.turnID() != null ? record.turnID() : record.id();
                    break;
                }
            }
        }
        if (target.isEmpty()) {
            return;
        }

        long endAt = Math.max(0, completedAt);
        boolean changed = false;
        for (String id : order) {
            TranscriptRecord record = byId.get(id);
            if (record == null || !"assistant".equals(record.role())) {
                continue;
            }
            boolean ownsTurn = target.equals(record.turnID())
                    || target.equals(record.id())
                    || (record.turnId() > 0 && target.equals(String.valueOf(record.turnId())));
            if (!ownsTurn) {
                continue;
            }
            if (record.turnID() != null) {
                openTurns.remove(record.turnID());
            }
            if (record.settle(status, endAt)) {
                dirtyRemovals.remove(id);
                dirtyUpserts.add(id);
                changed = true;
            }
        }
        openTurns.remove(target);
        if (changed) {
            revision++;
        }
    }

    /**
     * Upsert one record. A header-only update ({@code parts == null}) keeps the
     * parts already collected; an explicit empty array clears them.
     */
    public synchronized void upsert(JsonObject record) {
        String id = TranscriptRecord.stringOrNull(record, "id");
        if (id == null || id.isBlank()) {
            return;
        }
        TranscriptRecord existing = byId.get(id);
        String headerTurnID = TranscriptRecord.stringOrNull(record, "turnID");
        if (headerTurnID == null && existing != null) {
            headerTurnID = existing.turnID();
        }
        String headerRole = TranscriptRecord.stringOrNull(record, "role");
        if (headerRole == null && existing != null) {
            headerRole = existing.role();
        }
        boolean openAssistant = "assistant".equals(headerRole)
                && headerTurnID != null && !headerTurnID.isBlank()
                && openTurns.contains(headerTurnID);
        // One engine message finishing is not one prompt turn finishing. While
        // the turn is open, keep its assistant rows streaming so the view never
        // projects a final duration from an intermediate tool step.
        JsonObject header = openAssistant ? record.deepCopy() : record;
        if (openAssistant) {
            header.addProperty("status", "streaming");
            header.addProperty("completedAt", 0);
        }
        TranscriptRecord target;
        if (existing == null) {
            target = new TranscriptRecord(id);
            target.applyHeader(header);
            byId.put(id, target);
            insertInEngineOrder(target);
        } else {
            target = existing;
            if (openAssistant) {
                target.forceStreaming();
            }
            target.applyHeader(header);
        }
        dirtyRemovals.remove(id);
        dirtyUpserts.add(id);
        revision++;
    }

    /**
     * Record the prompt the daemon just named.
     *
     * <p>The daemon returns the user message id; this is the one authoritative
     * row for that prompt. It is upserted immediately so the record stream —
     * not a view-side pending copy — owns the bubble.</p>
     */
    public synchronized void upsertUserMessage(String messageId, String content) {
        if (messageId == null || messageId.isBlank()) {
            return;
        }
        JsonObject record = new JsonObject();
        record.addProperty("id", messageId);
        record.addProperty("role", "user");
        record.addProperty("createdAt", System.currentTimeMillis());
        record.addProperty("status", "complete");
        JsonArray parts = new JsonArray();
        JsonObject part = new JsonObject();
        part.addProperty("id", TranscriptRecord.SYNTHETIC_PROMPT_PART_ID);
        part.addProperty("type", "text");
        part.addProperty("text", content == null ? "" : content);
        parts.add(part);
        record.add("parts", parts);
        upsert(record);
    }

    /**
     * Write a prompt row before the engine names it.
     *
     * <p>The view renders the ledger, so a prompt must enter it when it is
     * sent. The engine's later user record replaces this row by identity, in
     * send order; if the engine never echoes, the prompt still keeps its place.</p>
     */
    public synchronized void beginPendingUserMessage(String id, String content) {
        beginPendingUserMessage(null, id, content);
    }

    public synchronized void beginPendingUserMessage(String requestId, String id, String content) {
        if (id == null || id.isBlank()) {
            return;
        }
        pendingPromptIds.addLast(id);
        if (requestId != null && !requestId.isBlank()) {
            pendingPromptByRequestId.put(requestId, id);
        }
        upsertUserMessage(id, content);
    }

    /**
     * Alias the daemon's control-plane request id to the prompt row written by
     * the host. The webview request id and the daemon request id are different
     * allocations; `[TURN_START]` carries the latter. The host may pass either
     * its request id or the prompt row's id.
     */
    public synchronized void aliasPendingRequest(String daemonRequestId, String hostRequestId) {
        if (daemonRequestId == null || daemonRequestId.isBlank()
                || hostRequestId == null || hostRequestId.isBlank()) {
            return;
        }
        String pendingId = pendingPromptByRequestId.get(hostRequestId);
        if (pendingId == null && byId.containsKey(hostRequestId)) {
            pendingId = hostRequestId;
        }
        if (pendingId == null) {
            pendingId = "local-" + hostRequestId;
        }
        if (byId.containsKey(pendingId)) {
            pendingPromptByRequestId.put(daemonRequestId, pendingId);
        }
    }

    /**
     * The daemon named the prompt's turn before the engine answered.
     *
     * <p>The host owns the prompt row; this moves that row's identity to the
     * engine id while preserving its parts and timestamps. No second user
     * record is created and no send-order guessing is involved.</p>
     *
     * @return true when a provisional row was adopted
     */
    public synchronized boolean adoptPendingUserMessage(String requestId, String turnID) {
        if (requestId == null || requestId.isBlank() || turnID == null || turnID.isBlank()) {
            return false;
        }
        String pendingId = pendingPromptByRequestId.remove(requestId);
        if (pendingId == null) {
            pendingId = "local-" + requestId;
        }
        TranscriptRecord pending = byId.get(pendingId);
        if (pending == null) {
            return false;
        }
        // Remove every alias pointing at this row (daemon id and host id).
        pendingPromptByRequestId.values().removeIf(pendingId::equals);
        pendingPromptIds.remove(pendingId);
        if (pendingId.equals(turnID)) {
            JsonObject header = new JsonObject();
            header.addProperty("id", turnID);
            header.addProperty("role", "user");
            header.addProperty("turnID", turnID);
            header.addProperty("status", "complete");
            upsert(header);
            return true;
        }
        // If the engine already wrote the authoritative row, keep it and retire
        // the provisional copy. This is the idempotent repeated-header case.
        if (byId.containsKey(turnID)) {
            remove(Set.of(pendingId));
            return true;
        }
        JsonObject adopted = pending.toJson();
        adopted.addProperty("id", turnID);
        adopted.addProperty("role", "user");
        adopted.addProperty("turnID", turnID);
        adopted.addProperty("status", "complete");
        remove(Set.of(pendingId));
        upsert(adopted);
        return true;
    }

    /**
     * The engine echoed a user record: retire the oldest host prompt row.
     *
     * <p>Only the row identity moves; the engine record is upserted by the
     * caller with its own id. A prompt already carrying the engine id is left
     * alone so a repeated header cannot drop it.</p>
     */
    public synchronized void confirmPendingUserMessage(String engineId) {
        if (engineId == null || pendingPromptIds.isEmpty()) {
            return;
        }
        // A repeated header for a row the ledger already holds cannot be the
        // echo of this send; consuming the prompt would drop its bubble.
        if (byId.containsKey(engineId)) {
            return;
        }
        String pendingId = pendingPromptIds.pollFirst();
        if (pendingId == null || pendingId.equals(engineId)) {
            return;
        }
        pendingPromptByRequestId.values().removeIf(pendingId::equals);
        remove(Set.of(pendingId));
    }

    /** Merge one part into its record, creating an orphan holder if needed. */
    public synchronized void mergePart(String messageId, JsonObject part) {
        if (messageId == null || messageId.isBlank() || part == null) {
            return;
        }
        TranscriptRecord record = ensureRecord(messageId);
        record.mergePart(part);
        dirtyRemovals.remove(messageId);
        dirtyUpserts.add(messageId);
        revision++;
    }

    /** Append delta text to one part of one record. */
    public synchronized void appendDelta(String messageId, String partId, String kind, String text) {
        if (messageId == null || messageId.isBlank() || text == null || text.isEmpty()) {
            return;
        }
        TranscriptRecord record = ensureRecord(messageId);
        record.appendDelta(partId, kind, text);
        dirtyRemovals.remove(messageId);
        dirtyUpserts.add(messageId);
        revision++;
    }

    /** Remove records by id. The only deletion channel. */
    public synchronized void remove(Set<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        boolean changed = false;
        for (String id : ids) {
            if (byId.remove(id) != null) {
                order.remove(id);
                dirtyUpserts.remove(id);
                dirtyRemovals.add(id);
                changed = true;
            }
        }
        if (changed) {
            revision++;
        }
    }

    /**
     * Drop a revert boundary and every record after it.
     *
     * <p>The engine deletes the reverted tail when a staged v2 revert is
     * committed or when a v1 prompt starts. Applying that fact only to the
     * legacy message list leaves the ledger (the view's render source) holding
     * the voided rows, so clearing the boundary makes the old cards reappear.
     * A boundary that is not in this ledger is a no-op: the authoritative
     * {@code message.removed} or a full document will correct the view.</p>
     *
     * @return {@code true} when the boundary was present and rows were removed
     */
    public synchronized boolean trimFrom(String boundaryId) {
        if (boundaryId == null || boundaryId.isBlank()) {
            return false;
        }
        int index = order.indexOf(boundaryId);
        if (index < 0) {
            return false;
        }
        remove(new LinkedHashSet<>(order.subList(index, order.size())));
        return true;
    }

    /** Prepend an older page of engine entries ({@code {info, parts}}). */
    public synchronized int prependEngineEntries(List<JsonObject> entries, boolean earlier) {
        if (entries == null || entries.isEmpty()) {
            hasEarlier = earlier;
            return 0;
        }
        List<TranscriptRecord> fresh = new ArrayList<>();
        for (JsonObject entry : entries) {
            TranscriptRecord record = TranscriptRecord.fromEngineEntry(entry);
            if (record == null || byId.containsKey(record.id())) {
                continue;
            }
            fresh.add(record);
        }
        if (fresh.isEmpty()) {
            hasEarlier = earlier;
            return 0;
        }
        fresh.sort((left, right) -> {
            long a = left.createdAt() > 0 ? left.createdAt() : Long.MAX_VALUE;
            long b = right.createdAt() > 0 ? right.createdAt() : Long.MAX_VALUE;
            return Long.compare(a, b);
        });
        applyTurnIDs(fresh);
        for (TranscriptRecord record : fresh) {
            byId.put(record.id(), record);
        }
        order.addAll(0, fresh.stream().map(TranscriptRecord::id).toList());
        loadedFrom += fresh.size();
        hasEarlier = earlier;
        pendingPull = new ArrayList<>(fresh.size());
        for (TranscriptRecord record : fresh) {
            pendingPull.add(record.toJson());
        }
        pendingPullEarlier = earlier;
        revision++;
        return fresh.size();
    }

    /**
     * Mirror the session's terminal error into the ledger.
     *
     * <p>The old snapshot was the only carrier of this row; with snapshots
     * retired the error has to be a record like everything else. A blank error
     * removes the row, so a recovered turn does not leave a stale notice.</p>
     */
    public synchronized void syncError(String text) {
        boolean present = text != null && !text.isBlank();
        TranscriptRecord existing = byId.get("session-error");
        if (!present) {
            if (existing != null) {
                remove(java.util.Set.of("session-error"));
            }
            return;
        }
        if (existing != null) {
            String current = existing.parts().isEmpty()
                    ? "" : TranscriptRecord.stringOrEmpty(existing.parts().get(0), "text");
            if (text.equals(current)) {
                return;
            }
        }
        JsonObject record = new JsonObject();
        record.addProperty("id", "session-error");
        record.addProperty("role", "error");
        record.addProperty("status", "complete");
        record.addProperty("createdAt", existing != null ? existing.createdAt() : System.currentTimeMillis());
        JsonArray parts = new JsonArray();
        JsonObject part = new JsonObject();
        part.addProperty("id", "session-error:text");
        part.addProperty("type", "text");
        part.addProperty("text", text);
        parts.add(part);
        record.add("parts", parts);
        upsert(record);
    }

    /** Take the past page that must travel as its own `pull` frame. */
    public synchronized Pull consumePull() {
        if (pendingPull == null) {
            return null;
        }
        Pull pull = new Pull(revision, pendingPull, loadedFrom, pendingPullEarlier);
        pendingPull = null;
        return pull;
    }

    public record Pull(long revision, List<JsonObject> records, int loadedFrom, boolean hasEarlier) {}

    /** Prepend an older page; already-known ids are skipped. */
    public synchronized int prepend(List<JsonObject> records, boolean earlier) {
        if (records == null || records.isEmpty()) {
            return 0;
        }
        List<TranscriptRecord> fresh = new ArrayList<>();
        for (JsonObject json : records) {
            String id = TranscriptRecord.stringOrNull(json, "id");
            if (id == null || id.isBlank() || byId.containsKey(id)) {
                continue;
            }
            TranscriptRecord record = new TranscriptRecord(id);
            record.applyHeader(json);
            fresh.add(record);
        }
        if (fresh.isEmpty()) {
            this.hasEarlier = earlier;
            return 0;
        }
        for (TranscriptRecord record : fresh) {
            byId.put(record.id(), record);
            dirtyUpserts.add(record.id());
        }
        order.addAll(0, fresh.stream().map(TranscriptRecord::id).toList());
        loadedFrom += fresh.size();
        this.hasEarlier = earlier;
        revision++;
        return fresh.size();
    }

    /**
     * Load a history page from the engine's own entries ({@code {info, parts}}).
     *
     * <p>This is the one legitimate "cold start": the ledger is empty and the
     * engine page is the only source. After it lands, the ledger is the
     * authority and only the live facts extend it.</p>
     */
    public synchronized void resetFromEngineEntries(List<JsonObject> entries, boolean earlier) {
        byId.clear();
        order.clear();
        dirtyUpserts.clear();
        dirtyRemovals.clear();
        pendingPromptIds.clear();
        pendingPromptByRequestId.clear();
        openTurns.clear();
        loadedFrom = 0;
        List<TranscriptRecord> parsed = new ArrayList<>();
        if (entries != null) {
            for (JsonObject entry : entries) {
                TranscriptRecord record = TranscriptRecord.fromEngineEntry(entry);
                if (record == null || byId.containsKey(record.id())) {
                    continue;
                }
                byId.put(record.id(), record);
                parsed.add(record);
            }
        }
        parsed.sort((left, right) -> {
            long a = left.createdAt() > 0 ? left.createdAt() : Long.MAX_VALUE;
            long b = right.createdAt() > 0 ? right.createdAt() : Long.MAX_VALUE;
            return Long.compare(a, b);
        });
        applyTurnIDs(parsed);
        for (TranscriptRecord record : parsed) {
            order.add(record.id());
        }
        loadedFrom = order.size();
        hasEarlier = earlier;
        fullReloadPending = true;
        revision++;
        // The next delivery is a full document, so this revision is already
        // what the view will adopt; a stage built against an older one would
        // be rejected by the view, which is the intended behaviour.
        deliveredRevision = revision;
    }

    /** Replace the whole ledger (cold start only). */
    public synchronized void reset(List<JsonObject> records, boolean earlier) {        byId.clear();
        order.clear();
        loadedFrom = 0;
        pendingPromptIds.clear();
        openTurns.clear();
        if (records != null) {
            for (JsonObject json : records) {
                String id = TranscriptRecord.stringOrNull(json, "id");
                if (id == null || id.isBlank() || byId.containsKey(id)) {
                    continue;
                }
                TranscriptRecord record = new TranscriptRecord(id);
                record.applyHeader(json);
                byId.put(id, record);
                order.add(id);
            }
            loadedFrom = order.size();
        }
        hasEarlier = earlier;
        fullReloadPending = true;
        dirtyUpserts.clear();
        dirtyRemovals.clear();
        revision++;
    }

    /**
     * Take the pending changes.
     *
     * <p>`revision` is the ledger version the changes produce, not a delta of
     * one write: a drain may fold several writes. The view accepts any strictly
     * newer version, which is why one stage can cover them.</p>
     */
    public synchronized Changes drainChanges() {
        long baseRevision = deliveredRevision;
        List<JsonObject> upserts = new ArrayList<>(dirtyUpserts.size());
        for (String id : dirtyUpserts) {
            TranscriptRecord record = byId.get(id);
            if (record != null) {
                upserts.add(record.toJson());
            }
        }
        List<String> removed = List.copyOf(dirtyRemovals);
        dirtyUpserts.clear();
        dirtyRemovals.clear();
        deliveredRevision = revision;
        return new Changes(baseRevision, revision, upserts, removed);
    }

    /** True once, when the view needs a full document instead of a stage. */
    public synchronized boolean consumeFullReload() {
        boolean pending = fullReloadPending;
        fullReloadPending = false;
        return pending;
    }

    /** Mark that the next delivery must be a full document. */
    public synchronized void requireFullReload() {
        fullReloadPending = true;
    }

    public record Changes(long baseRevision, long revision, List<JsonObject> upserts, List<String> removed) {
        public boolean isEmpty() {
            return upserts.isEmpty() && removed.isEmpty();
        }
    }

    /** The whole ledger as transport JSON. */
    public synchronized List<JsonObject> toJson() {
        List<JsonObject> out = new ArrayList<>(order.size());
        for (String id : order) {
            TranscriptRecord record = byId.get(id);
            if (record != null) {
                out.add(record.toJson());
            }
        }
        return out;
    }

    /**
     * A shadow-mode comparison against the legacy state, by engine message id.
     *
     * <p>Used only while the ledger runs beside the old state: it must not
     * affect behaviour, only expose differences.</p>
     */
    public synchronized Diff compareIds(Set<String> legacyIds) {
        Set<String> ledgerIds = new LinkedHashSet<>(order);
        Set<String> missingInLegacy = new LinkedHashSet<>(ledgerIds);
        missingInLegacy.removeAll(legacyIds);
        Set<String> extraInLegacy = new LinkedHashSet<>(legacyIds);
        extraInLegacy.removeAll(ledgerIds);
        Set<String> orphans = new LinkedHashSet<>();
        for (TranscriptRecord record : byId.values()) {
            if (record.isOrphan()) {
                orphans.add(record.id());
            }
        }
        return new Diff(ledgerIds.size(), legacyIds.size(), missingInLegacy, extraInLegacy, orphans);
    }

    public record Diff(
            int ledgerCount,
            int legacyCount,
            Set<String> missingInLegacy,
            Set<String> extraInLegacy,
            Set<String> orphans
    ) {
        public boolean isClean() {
            return missingInLegacy.isEmpty() && extraInLegacy.isEmpty() && orphans.isEmpty();
        }

        public String describe() {
            return "ledger=" + ledgerCount + ", legacy=" + legacyCount
                    + ", missingInLegacy=" + missingInLegacy.size()
                    + ", extraInLegacy=" + extraInLegacy.size()
                    + ", orphanHeaders=" + orphans.size();
        }
    }

    private TranscriptRecord ensureRecord(String id) {
        TranscriptRecord existing = byId.get(id);
        if (existing != null) {
            return existing;
        }
        TranscriptRecord fresh = new TranscriptRecord(id);
        byId.put(id, fresh);
        // An orphan has no engine creation time yet; the arrival order is the
        // best available position until its header lands.
        order.add(id);
        return fresh;
    }

    /**
     * Insert a freshly headed record at the engine's position.
     *
     * <p>Engine time is authoritative; records without one (orphans that just
     * received their header late) are placed by arrival. This keeps the list
     * stable across reloads instead of trusting "what arrived when".</p>
     */
    private void insertInEngineOrder(TranscriptRecord record) {
        long created = record.createdAt();
        if (created <= 0 || order.isEmpty()) {
            order.add(record.id());
            return;
        }
        int index = order.size();
        for (int i = order.size() - 1; i >= 0; i--) {
            TranscriptRecord candidate = byId.get(order.get(i));
            if (candidate != null && candidate.createdAt() > 0 && candidate.createdAt() <= created) {
                index = i + 1;
                break;
            }
            index = i;
        }
        order.add(index, record.id());
    }

    /**
     * Recover the prompt link for a history page.
     *
     * <p>The engine's v2 history has no explicit turn id, but it does have a
     * flat ordered user/assistant stream. The user prompt's message id is the
     * turn identity, so one deterministic pass stamps every following
     * assistant row until the next real user prompt. Tool-result-only user
     * rows are part of the same turn and must not reset it.</p>
     */
    private static void applyTurnIDs(List<TranscriptRecord> records) {
        String current = null;
        for (TranscriptRecord record : records) {
            if ("user".equals(record.role()) && !isToolResultOnly(record)) {
                current = record.turnID() != null ? record.turnID() : record.id();
                record.setTurnID(current);
                continue;
            }
            if ("assistant".equals(record.role()) && current != null && record.turnID() == null) {
                record.setTurnID(current);
            }
        }
    }

    private static boolean isToolResultOnly(TranscriptRecord record) {
        if (!"user".equals(record.role()) || record.parts().isEmpty()) {
            return false;
        }
        for (JsonObject part : record.parts()) {
            String type = TranscriptRecord.stringOrNull(part, "type");
            if (!"tool".equals(type) && !"tool_result".equals(type)) {
                return false;
            }
        }
        return true;
    }

    /** Convenience for diagnostics: ids that exist only in the ledger. */
    public synchronized Map<String, Object> debugState() {
        Map<String, Object> state = new HashMap<>();
        state.put("revision", revision);
        state.put("records", order.size());
        state.put("loadedFrom", loadedFrom);
        state.put("hasEarlier", hasEarlier);
        return state;
    }
}
