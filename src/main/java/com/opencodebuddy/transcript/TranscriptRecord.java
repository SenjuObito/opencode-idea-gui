package com.opencodebuddy.transcript;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/**
 * One engine message in a tab's transcript ledger.
 *
 * <p>This is the engine's own shape, not a flattened display row: an assistant
 * record owns its parts (text, reasoning, tool use/results), so a tool result
 * never becomes a second synthetic user message. The id is the row key.</p>
 *
 * <p>Mutable on purpose: a record is upserted several times during one turn
 * (header, parts, completion), and the ledger keeps the same object at the same
 * position instead of replacing it with a lookalike.</p>
 */
public final class TranscriptRecord {

    public enum Status {
        STREAMING, COMPLETE, ABORTED, ERROR
    }

    private final String id;
    private String role;
    private String parentId;
    /** Prompt identity shared by every assistant record of one user turn. */
    private String turnID;
    private long turnId;
    private long createdAt;
    private long completedAt;
    private Status status;
    private String model;
    private JsonObject tokens;
    private Double cost;
    private boolean summary;
    private String agent;
    private final List<JsonObject> parts = new ArrayList<>();
    /**
     * True when a part or delta arrived before the engine's record header.
     * The record still exists so the fact is not dropped, but its role/status
     * are unknown until the header lands.
     */
    private boolean orphan;

    public TranscriptRecord(String id) {
        this.id = id;
        this.role = "";
        this.status = Status.STREAMING;
        this.orphan = true;
    }

    public String id() {
        return id;
    }

    public String role() {
        return role;
    }

    public Status status() {
        return status;
    }

    public long turnId() {
        return turnId;
    }

    public String turnID() {
        return turnID;
    }

    /** Set by the ledger when a history page has to recover the prompt link. */
    void setTurnID(String value) {
        this.turnID = value;
    }

    public long createdAt() {
        return createdAt;
    }

    public long completedAt() {
        return completedAt;
    }

    public boolean isSummary() {
        return summary;
    }

    public boolean isOrphan() {
        return orphan;
    }

    /** Part id of the host's provisional prompt text, replaced by engine parts. */
    public static final String SYNTHETIC_PROMPT_PART_ID = "user-prompt";

    public List<JsonObject> parts() {
        return parts;
    }

    /** Reopen a row because its prompt turn is still running. */
    void forceStreaming() {
        this.status = Status.STREAMING;
        this.completedAt = 0;
    }

    /**
     * Apply the prompt turn's terminal fact to this assistant row.
     *
     * @return {@code true} when the row changed
     */
    boolean settle(Status nextStatus, long endAt) {
        boolean changed = false;
        if (this.status == Status.STREAMING
                || (nextStatus == Status.ABORTED && this.status != Status.ABORTED)
                || (nextStatus == Status.ERROR && this.status != Status.ERROR)) {
            this.status = nextStatus;
            changed = true;
        }
        if (this.completedAt == 0 && endAt > 0) {
            this.completedAt = endAt;
            changed = true;
        }
        return changed;
    }

    /** Apply a header update. Null part lists must not wipe collected parts. */
    public void applyHeader(JsonObject record) {
        if (record == null) {
            return;
        }
        String nextRole = stringOrNull(record, "role");
        if (nextRole != null) {
            this.role = nextRole;
            this.orphan = false;
        }
        this.parentId = stringOrNull(record, "parentID");
        if (record.has("turnID")) {
            String nextTurnID = stringOrNull(record, "turnID");
            if (nextTurnID != null) {
                this.turnID = nextTurnID;
            }
        }
        if (record.has("turnId") && !record.get("turnId").isJsonNull()) {
            this.turnId = longOrZero(record, "turnId");
        }
        this.createdAt = longOrZero(record, "createdAt");
        // A late stateless header must not erase the terminal time the turn
        // settlement already wrote.
        if (record.has("completedAt")) {
            long nextCompletedAt = longOrZero(record, "completedAt");
            if (!(nextCompletedAt == 0 && this.completedAt > 0)) {
                this.completedAt = nextCompletedAt;
            }
        }
        String nextStatus = stringOrNull(record, "status");
        if (nextStatus != null) {
            Status parsed = switch (nextStatus) {
                case "complete" -> Status.COMPLETE;
                case "aborted" -> Status.ABORTED;
                case "error" -> Status.ERROR;
                default -> Status.STREAMING;
            };
            // Once a row is terminal, a late `streaming` header must not
            // reopen it.
            if (!(parsed == Status.STREAMING && this.status != Status.STREAMING)) {
                this.status = parsed;
            }
        }
        this.model = stringOrNull(record, "model");
        if (record.has("tokens") && record.get("tokens").isJsonObject()) {
            this.tokens = record.getAsJsonObject("tokens").deepCopy();
        }
        if (record.has("cost") && !record.get("cost").isJsonNull()) {
            try {
                this.cost = record.get("cost").getAsDouble();
            } catch (Exception ignored) {
                // A malformed cost must not fail the record.
            }
        }
        this.summary = record.has("summary") && record.get("summary").isJsonPrimitive()
                && record.get("summary").getAsBoolean();
        String nextAgent = stringOrNull(record, "agent");
        if (nextAgent != null) {
            this.agent = nextAgent;
        }
        if (record.has("parts") && record.get("parts").isJsonArray()) {
            JsonArray incoming = record.getAsJsonArray("parts");
            if (incoming.size() > 0) {
                // The engine's parts replace the host's provisional prompt text;
                // otherwise the same bubble would show the prompt twice.
                parts.removeIf(part -> SYNTHETIC_PROMPT_PART_ID.equals(stringOrNull(part, "id")));
            }
            for (JsonElement element : incoming) {
                if (element.isJsonObject()) {
                    mergePart(element.getAsJsonObject());
                }
            }
        }
    }

    /** Text/reasoning parts keep their content in one field: the engine's `text`. */
    private static final String TEXT_FIELD = "text";

    /**
     * Canonical type of a text-bearing part, or {@code null} for other parts.
     *
     * <p>The engine writes reasoning as {@code reasoning} with a {@code text}
     * field; some paths also use {@code thinking}. The ledger keeps a single
     * representation so a later full update and a delta always address the same
     * field.</p>
     */
    private static String textTypeOf(String type) {
        if ("reasoning".equals(type) || "thinking".equals(type)) {
            return "reasoning";
        }
        return "text".equals(type) ? "text" : null;
    }

    private static boolean isReasoningKind(String kind) {
        return "reasoning".equals(kind) || "thinking".equals(kind);
    }

    /** The visible text of a text/reasoning part. */
    private static String textOf(JsonObject part) {
        if (part == null) {
            return "";
        }
        String text = stringOrNull(part, TEXT_FIELD);
        if (text != null) {
            return text;
        }
        return stringOrEmpty(part, "thinking");
    }

    /**
     * Fold two versions of the same text without ever rolling it back.
     *
     * <p>Full part snapshots and deltas are two writers of one fact. The
     * snapshot is authoritative for structure, but a snapshot that lags the
     * deltas (a prefix of what is already shown) must not shorten the text.
     * Unrelated content means the engine replaced the part, so it wins.</p>
     */
    private static String mergeText(String existing, String incoming) {
        if (incoming == null || incoming.isEmpty()) {
            return existing != null ? existing : "";
        }
        if (existing == null || existing.isEmpty()) {
            return incoming;
        }
        if (incoming.startsWith(existing)) {
            return incoming;
        }
        if (existing.startsWith(incoming)) {
            return existing;
        }
        return incoming;
    }

    /** Upsert one part by its id; unknown parts are appended in engine order. */
    public void mergePart(JsonObject part) {
        if (part == null) {
            return;
        }
        String partId = stringOrNull(part, "id");
        if (partId == null) {
            parts.add(part.deepCopy());
            return;
        }
        String type = textTypeOf(stringOrNull(part, "type"));
        // A delta may have opened an implicit accumulator for this part before
        // the engine's own part arrived (`partId` is unknown at delta time).
        // Replace it with the engine part, keeping the longer text so a delta
        // that is ahead of the part update never rolls the visible reply back.
        if (type != null) {
            for (int i = parts.size() - 1; i >= 0; i--) {
                JsonObject candidate = parts.get(i);
                String candidateId = stringOrNull(candidate, "id");
                if (candidateId == null || !candidateId.contains(":implicit:")) {
                    continue;
                }
                if (!type.equals(textTypeOf(stringOrNull(candidate, "type")))) {
                    continue;
                }
                part = part.deepCopy();
                part.addProperty(TEXT_FIELD, mergeText(textOf(candidate), textOf(part)));
                part.remove("thinking");
                parts.remove(i);
            }
        }
        JsonObject incoming = type != null ? part.deepCopy() : part;
        if (type != null) {
            // Keep one representation of the text: the engine's `text`.
            if (!incoming.has(TEXT_FIELD) && incoming.has("thinking")) {
                incoming.addProperty(TEXT_FIELD, stringOrEmpty(incoming, "thinking"));
            }
            incoming.remove("thinking");
        }
        for (int i = 0; i < parts.size(); i++) {
            JsonObject existing = parts.get(i);
            if (!partId.equals(stringOrNull(existing, "id"))) {
                continue;
            }
            if (type != null && type.equals(textTypeOf(stringOrNull(existing, "type")))) {
                incoming.addProperty(TEXT_FIELD, mergeText(textOf(existing), textOf(incoming)));
            }
            parts.set(i, incoming);
            return;
        }
        parts.add(incoming);
    }

    /**
     * Append delta text to the named part.
     *
     * @param partId engine part id, or {@code null} for the compatibility delta
     *               events that only name the message; those append to the
     *               newest part of the same kind, which is the only part that
     *               can still be growing.
     */
    public void appendDelta(String partId, String kind, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        String wantedType = isReasoningKind(kind) ? "reasoning" : "text";
        JsonObject target = null;
        if (partId != null) {
            for (JsonObject candidate : parts) {
                if (partId.equals(stringOrNull(candidate, "id"))) {
                    target = candidate;
                    break;
                }
            }
        } else {
            for (int i = parts.size() - 1; i >= 0; i--) {
                JsonObject candidate = parts.get(i);
                if (wantedType.equals(textTypeOf(stringOrNull(candidate, "type")))) {
                    target = candidate;
                    break;
                }
            }
        }
        if (target == null) {
            target = new JsonObject();
            String newId = partId != null ? partId : id + ":implicit:" + kind;
            target.addProperty("id", newId);
            target.addProperty("type", wantedType);
            target.addProperty(TEXT_FIELD, "");
            parts.add(target);
        }
        // Append to the field the engine actually wrote. Reading the field
        // BEFORE deciding it (the previous code read `thinking` for a reasoning
        // part whose content lives in `text`) made every delta overwrite the
        // accumulated text instead of extending it.
        target.addProperty(TEXT_FIELD, textOf(target) + text);
        target.remove("thinking");
    }

    /**
     * Build a record from one engine transcript entry ({@code {info, parts}}).
     *
     * <p>Used when a session is opened from history: the engine's page is the
     * only source, and it must land in the ledger in the same shape the live
     * stream produces, so a later stage continues it instead of looking like a
     * different conversation.</p>
     */
    public static TranscriptRecord fromEngineEntry(JsonObject entry) {
        if (entry == null) {
            return null;
        }
        JsonObject info = entry.has("info") && entry.get("info").isJsonObject()
                ? entry.getAsJsonObject("info") : new JsonObject();
        String id = stringOrNull(info, "id");
        if (id == null || id.isBlank()) {
            return null;
        }
        JsonObject header = new JsonObject();
        header.addProperty("id", id);
        String role = stringOrNull(info, "role");
        if (role == null || role.isBlank()) {
            role = stringOrNull(info, "type");
        }
        // A shell message is the user's command row. Normalize it at the
        // history boundary so turn recovery and the view only see user rows.
        if ("shell".equals(role)) {
            role = "user";
        }
        header.addProperty("role", role == null ? "" : role);
        String parentID = stringOrNull(info, "parentID");
        if (parentID != null) {
            header.addProperty("parentID", parentID);
        }
        String turnID = stringOrNull(info, "turnID");
        if (turnID != null) {
            header.addProperty("turnID", turnID);
        }
        long created = 0L;
        long completed = 0L;
        if (info.has("time") && info.get("time").isJsonObject()) {
            JsonObject time = info.getAsJsonObject("time");
            created = longOrZero(time, "created");
            completed = longOrZero(time, "completed");
        }
        header.addProperty("createdAt", created);
        header.addProperty("completedAt", completed);
        header.addProperty("status", completed > 0 ? "complete" : "streaming");
        String model = stringOrNull(info, "modelID");
        if (model != null) {
            header.addProperty("model", model);
        }
        if (info.has("tokens") && info.get("tokens").isJsonObject()) {
            header.add("tokens", info.getAsJsonObject("tokens").deepCopy());
        }
        if (info.has("cost") && info.get("cost").isJsonPrimitive()) {
            try {
                header.addProperty("cost", info.get("cost").getAsDouble());
            } catch (Exception ignored) {
                // A malformed cost must not fail the record.
            }
        }
        header.addProperty("summary", info.has("summary") && info.get("summary").isJsonPrimitive()
                && info.get("summary").getAsBoolean());
        String agent = stringOrNull(info, "agent");
        if (agent != null) {
            header.addProperty("agent", agent);
        }
        if (entry.has("parts") && entry.get("parts").isJsonArray()) {
            header.add("parts", entry.getAsJsonArray("parts").deepCopy());
        }
        TranscriptRecord record = new TranscriptRecord(id);
        record.applyHeader(header);
        return record;
    }

    /** Deep-enough copy for a snapshot handed to another thread. */
    public TranscriptRecord copy() {
        TranscriptRecord copy = new TranscriptRecord(id);
        copy.role = role;
        copy.parentId = parentId;
        copy.turnID = turnID;
        copy.turnId = turnId;
        copy.createdAt = createdAt;
        copy.completedAt = completedAt;
        copy.status = status;
        copy.model = model;
        copy.tokens = tokens != null ? tokens.deepCopy() : null;
        copy.cost = cost;
        copy.summary = summary;
        copy.agent = agent;
        copy.orphan = orphan;
        for (JsonObject part : parts) {
            copy.parts.add(part.deepCopy());
        }
        return copy;
    }

    public JsonObject toJson() {
        JsonObject json = new JsonObject();
        json.addProperty("id", id);
        json.addProperty("role", role);
        if (parentId != null) {
            json.addProperty("parentID", parentId);
        }
        if (turnID != null) {
            json.addProperty("turnID", turnID);
        }
        json.addProperty("turnId", turnId);
        json.addProperty("createdAt", createdAt);
        json.addProperty("completedAt", completedAt);
        json.addProperty("status", switch (status) {
            case COMPLETE -> "complete";
            case ABORTED -> "aborted";
            case ERROR -> "error";
            default -> "streaming";
        });
        if (model != null) {
            json.addProperty("model", model);
        }
        if (tokens != null) {
            json.add("tokens", tokens.deepCopy());
        }
        if (cost != null) {
            json.addProperty("cost", cost);
        }
        json.addProperty("summary", summary);
        if (agent != null) {
            json.addProperty("agent", agent);
        }
        JsonArray partsArray = new JsonArray();
        for (JsonObject part : parts) {
            partsArray.add(part.deepCopy());
        }
        json.add("parts", partsArray);
        return json;
    }

    static String stringOrNull(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
            return null;
        }
        JsonElement element = object.get(key);
        return element.isJsonPrimitive() ? element.getAsString() : null;
    }

    static String stringOrEmpty(JsonObject object, String key) {
        String value = stringOrNull(object, key);
        return value != null ? value : "";
    }

    static long longOrZero(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
            return 0L;
        }
        try {
            return object.get(key).getAsLong();
        } catch (Exception ignored) {
            return 0L;
        }
    }
}
