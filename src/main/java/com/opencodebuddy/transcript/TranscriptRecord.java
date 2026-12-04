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

    public List<JsonObject> parts() {
        return parts;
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
        if (record.has("turnId") && !record.get("turnId").isJsonNull()) {
            this.turnId = longOrZero(record, "turnId");
        }
        this.createdAt = longOrZero(record, "createdAt");
        this.completedAt = longOrZero(record, "completedAt");
        String nextStatus = stringOrNull(record, "status");
        if (nextStatus != null) {
            this.status = switch (nextStatus) {
                case "complete" -> Status.COMPLETE;
                case "aborted" -> Status.ABORTED;
                case "error" -> Status.ERROR;
                default -> Status.STREAMING;
            };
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
            for (JsonElement element : incoming) {
                if (element.isJsonObject()) {
                    mergePart(element.getAsJsonObject());
                }
            }
        }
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
        for (int i = 0; i < parts.size(); i++) {
            if (partId.equals(stringOrNull(parts.get(i), "id"))) {
                parts.set(i, part.deepCopy());
                return;
            }
        }
        parts.add(part.deepCopy());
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
        JsonObject target = null;
        if (partId != null) {
            for (JsonObject candidate : parts) {
                if (partId.equals(stringOrNull(candidate, "id"))) {
                    target = candidate;
                    break;
                }
            }
        } else {
            String wantedType = "reasoning".equals(kind) ? "reasoning" : "text";
            for (int i = parts.size() - 1; i >= 0; i--) {
                JsonObject candidate = parts.get(i);
                if (wantedType.equals(stringOrNull(candidate, "type"))) {
                    target = candidate;
                    break;
                }
            }
        }
        if (target == null) {
            target = new JsonObject();
            String newId = partId != null ? partId : id + ":implicit:" + kind;
            target.addProperty("id", newId);
            target.addProperty("type", "reasoning".equals(kind) ? "reasoning" : "text");
            target.addProperty("text", "");
            parts.add(target);
        }
        String field = "reasoning".equals(kind) ? "thinking" : "text";
        String current = stringOrEmpty(target, field);
        // Reasoning parts use `text` on the engine wire; keep the field the
        // engine used so a later full part update replaces it cleanly.
        if ("reasoning".equals(kind) && !target.has(field) && target.has("text")) {
            field = "text";
        }
        target.addProperty(field, current + text);
    }

    /** Deep-enough copy for a snapshot handed to another thread. */
    public TranscriptRecord copy() {
        TranscriptRecord copy = new TranscriptRecord(id);
        copy.role = role;
        copy.parentId = parentId;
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
