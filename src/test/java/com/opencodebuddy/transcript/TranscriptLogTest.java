package com.opencodebuddy.transcript;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.Assert;
import org.junit.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The ledger must be a pure id-keyed row table: only upsert / merge / remove,
 * engine order, and no way for a later update to drop earlier rows. These
 * tests pin the invariants the transcript contract relies on.
 */
public class TranscriptLogTest {

    private static JsonObject record(String id, String role, long created) {
        JsonObject json = new JsonObject();
        json.addProperty("id", id);
        json.addProperty("role", role);
        json.addProperty("status", role.equals("assistant") ? "streaming" : "complete");
        json.addProperty("createdAt", created);
        json.addProperty("completedAt", 0L);
        return json;
    }

    private static JsonObject textPart(String id, String text, String messageId) {
        JsonObject part = new JsonObject();
        part.addProperty("id", id);
        part.addProperty("type", "text");
        part.addProperty("text", text);
        if (messageId != null) {
            part.addProperty("messageID", messageId);
        }
        return part;
    }

    @Test
    public void upsertingTheSameIdKeepsOneRowAtItsOriginalPosition() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "user", 10));
        log.upsert(record("m2", "assistant", 20));

        JsonObject update = record("m1", "user", 10);
        update.addProperty("status", "complete");
        log.upsert(update);

        Assert.assertEquals(2, log.size());
        Assert.assertEquals(List.of("m1", "m2"), List.copyOf(log.ids()));
    }

    @Test
    public void headerOnlyUpdateKeepsCollectedParts() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "assistant", 10));
        log.mergePart("m1", textPart("p1", "hello", "m1"));

        // The engine often sends a header-only `message.updated` while the
        // parts are still being produced.
        JsonObject header = record("m1", "assistant", 10);
        header.add("parts", null);
        log.upsert(header);

        TranscriptRecord stored = log.get("m1");
        Assert.assertNotNull(stored);
        Assert.assertEquals(1, stored.parts().size());
        Assert.assertEquals("hello", stored.parts().get(0).get("text").getAsString());
    }

    @Test
    public void aFullRecordUpdateReplacesItsParts() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "assistant", 10));
        log.mergePart("m1", textPart("p1", "old", "m1"));

        JsonObject full = record("m1", "assistant", 10);
        JsonArray parts = new JsonArray();
        parts.add(textPart("p1", "new", "m1"));
        full.add("parts", parts);
        log.upsert(full);

        Assert.assertEquals("new", log.get("m1").parts().get(0).get("text").getAsString());
    }

    @Test
    public void aPartWithoutAnOwnerHeaderStillExistsAsAnOrphan() {
        TranscriptLog log = new TranscriptLog();
        log.mergePart("m9", textPart("p9", "early", "m9"));

        Assert.assertEquals(1, log.size());
        Assert.assertTrue(log.get("m9").isOrphan());

        log.upsert(record("m9", "assistant", 30));
        Assert.assertFalse(log.get("m9").isOrphan());
        Assert.assertEquals(1, log.get("m9").parts().size());
    }

    @Test
    public void deltaAppendsToTheNamedPart() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "assistant", 10));
        log.mergePart("m1", textPart("p1", "a", "m1"));

        log.appendDelta("m1", "p1", "text", "b");
        log.appendDelta("m1", "p1", "text", "c");

        Assert.assertEquals("abc", log.get("m1").parts().get(0).get("text").getAsString());
    }

    private static JsonObject reasoningPart(String id, String text, String messageId) {
        JsonObject part = new JsonObject();
        part.addProperty("id", id);
        part.addProperty("type", "reasoning");
        part.addProperty("text", text);
        if (messageId != null) {
            part.addProperty("messageID", messageId);
        }
        return part;
    }

    @Test
    public void reasoningDeltaAppendsToTheEngineTextField() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "assistant", 10));
        log.mergePart("m1", reasoningPart("r1", "first ", "m1"));

        log.appendDelta("m1", "r1", "reasoning", "second");

        JsonObject stored = log.get("m1").parts().get(0);
        Assert.assertEquals("first second", stored.get("text").getAsString());
        // The ledger keeps a single representation: no parallel `thinking`.
        Assert.assertFalse(stored.has("thinking"));
    }

    @Test
    public void aReasoningSnapshotBehindTheDeltaDoesNotRollBack() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "assistant", 10));
        log.mergePart("m1", reasoningPart("r1", "step one", "m1"));
        log.appendDelta("m1", "r1", "reasoning", ", step two");

        // The next full snapshot lags the delta channel and must not shorten it.
        log.mergePart("m1", reasoningPart("r1", "step one", "m1"));

        Assert.assertEquals(
                "step one, step two",
                log.get("m1").parts().get(0).get("text").getAsString());
    }

    @Test
    public void aBareReasoningDeltaAccumulatesIntoTheReasoningPart() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "assistant", 10));

        log.appendDelta("m1", null, "reasoning", "a");
        log.appendDelta("m1", null, "reasoning", "b");

        JsonObject stored = log.get("m1").parts().get(0);
        Assert.assertEquals("reasoning", stored.get("type").getAsString());
        Assert.assertEquals("ab", stored.get("text").getAsString());
    }

    @Test
    public void aLegacyThinkingPartIsNormalizedToText() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "assistant", 10));
        JsonObject legacy = new JsonObject();
        legacy.addProperty("id", "r1");
        legacy.addProperty("type", "thinking");
        legacy.addProperty("thinking", "legacy");
        log.mergePart("m1", legacy);

        log.appendDelta("m1", "r1", "reasoning", " text");

        JsonObject stored = log.get("m1").parts().get(0);
        Assert.assertEquals("legacy text", stored.get("text").getAsString());
        Assert.assertFalse(stored.has("thinking"));
    }

    @Test
    public void aBareDeltaAppendsToTheNewestPartOfItsKind() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "assistant", 10));
        log.mergePart("m1", textPart("p1", "first", "m1"));
        log.mergePart("m1", textPart("p2", "second", "m1"));

        // The compatibility delta events only name the message, not the part.
        log.appendDelta("m1", null, "text", "-more");

        Assert.assertEquals("second-more", log.get("m1").parts().get(1).get("text").getAsString());
    }

    @Test
    public void removeDropsExactlyTheNamedIds() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "user", 10));
        log.upsert(record("m2", "assistant", 20));
        log.upsert(record("m3", "user", 30));

        Set<String> doomed = new LinkedHashSet<>(List.of("m2"));
        log.remove(doomed);

        Assert.assertEquals(2, log.size());
        Assert.assertEquals(List.of("m1", "m3"), List.copyOf(log.ids()));
    }

    @Test
    public void prependAddsOlderRecordsInFrontAndSkipsKnownIds() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m5", "user", 50));
        log.upsert(record("m6", "assistant", 60));

        JsonObject older = record("m4", "user", 40);
        JsonObject overlap = record("m5", "user", 50);
        int added = log.prepend(List.of(older, overlap), true);

        Assert.assertEquals(1, added);
        Assert.assertEquals(List.of("m4", "m5", "m6"), List.copyOf(log.ids()));
        Assert.assertTrue(log.hasEarlier());
    }

    @Test
    public void engineCreationTimeDecidesOrderEvenWhenArrivalIsOutOfOrder() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("late", "assistant", 200));
        log.upsert(record("early", "user", 100));

        Assert.assertEquals(List.of("early", "late"), List.copyOf(log.ids()));
    }

    @Test
    public void comparisonNamesTheMissingIdsInsteadOfGuessing() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "user", 10));
        log.upsert(record("m2", "assistant", 20));

        Set<String> legacy = new LinkedHashSet<>(List.of("m1", "m3"));
        TranscriptLog.Diff diff = log.compareIds(legacy);

        Assert.assertFalse(diff.isClean());
        Assert.assertEquals(Set.of("m2"), diff.missingInLegacy());
        Assert.assertEquals(Set.of("m3"), diff.extraInLegacy());
    }

    @Test
    public void anEnginePartReplacesTheImplicitDeltaAccumulator() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "assistant", 10));
        // A delta with no part id opens an implicit accumulator.
        log.appendDelta("m1", null, "text", "hello ");
        log.appendDelta("m1", null, "text", "world");

        // The engine's own part for the same text arrives later.
        JsonObject enginePart = textPart("p1", "hello world", "m1");
        log.mergePart("m1", enginePart);

        TranscriptRecord stored = log.get("m1");
        Assert.assertEquals(1, stored.parts().size());
        Assert.assertEquals("p1", stored.parts().get(0).get("id").getAsString());
        Assert.assertEquals("hello world", stored.parts().get(0).get("text").getAsString());
    }

    @Test
    public void anEnginePartBehindTheDeltaKeepsTheLongerText() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "assistant", 10));
        log.appendDelta("m1", null, "text", "hello world");

        JsonObject enginePart = textPart("p1", "hello", "m1");
        log.mergePart("m1", enginePart);

        Assert.assertEquals("hello world", log.get("m1").parts().get(0).get("text").getAsString());
    }

    @Test
    public void turnIdIsPreservedFromTheRecordHeader() {
        TranscriptLog log = new TranscriptLog();
        JsonObject json = record("m1", "assistant", 10);
        json.addProperty("turnId", 42L);
        log.upsert(json);

        Assert.assertEquals(42L, log.get("m1").turnId());
    }

    @Test
    public void historyPageRecoversThePromptTurnIdForEveryAssistant() {
        TranscriptLog log = new TranscriptLog();
        JsonObject user = engineEntry("u1", "user", 10);
        JsonObject assistantOne = engineEntry("a1", "assistant", 20);
        JsonObject assistantTwo = engineEntry("a2", "assistant", 30);
        JsonObject nextUser = engineEntry("u2", "user", 40);
        JsonObject nextAssistant = engineEntry("a3", "assistant", 50);

        log.resetFromEngineEntries(List.of(user, assistantOne, assistantTwo, nextUser, nextAssistant), false);

        Assert.assertEquals("u1", log.get("u1").turnID());
        Assert.assertEquals("u1", log.get("a1").turnID());
        Assert.assertEquals("u1", log.get("a2").turnID());
        Assert.assertEquals("u2", log.get("u2").turnID());
        Assert.assertEquals("u2", log.get("a3").turnID());
    }

    @Test
    public void aToolResultOnlyUserRowDoesNotStartANewTurn() {
        TranscriptLog log = new TranscriptLog();
        JsonObject user = engineEntry("u1", "user", 10);
        JsonObject assistantOne = engineEntry("a1", "assistant", 20);
        JsonObject toolResult = engineEntry("tool_result", "user", 30);
        JsonArray parts = new JsonArray();
        JsonObject toolPart = new JsonObject();
        toolPart.addProperty("id", "tool-1");
        toolPart.addProperty("type", "tool");
        toolPart.addProperty("callID", "tool-1");
        parts.add(toolPart);
        toolResult.add("parts", parts);
        JsonObject assistantTwo = engineEntry("a2", "assistant", 40);

        log.resetFromEngineEntries(List.of(user, assistantOne, toolResult, assistantTwo), false);

        Assert.assertEquals("u1", log.get("a1").turnID());
        Assert.assertEquals("u1", log.get("a2").turnID());
    }

    private static JsonObject engineEntry(String id, String role, long created) {
        JsonObject info = new JsonObject();
        info.addProperty("id", id);
        info.addProperty("role", role);
        JsonObject time = new JsonObject();
        time.addProperty("created", created);
        info.add("time", time);
        JsonObject entry = new JsonObject();
        entry.add("info", info);
        JsonArray parts = new JsonArray();
        parts.add(textPart(id + "-text", id, id));
        entry.add("parts", parts);
        return entry;
    }

    @Test
    public void shellHistoryRowBecomesTheUserTurnBoundary() {
        TranscriptLog log = new TranscriptLog();
        JsonObject shell = engineEntry("sh1", "shell", 10);
        JsonObject assistant = engineEntry("a1", "assistant", 20);

        log.resetFromEngineEntries(List.of(shell, assistant), false);

        Assert.assertEquals("user", log.get("sh1").role());
        Assert.assertEquals("sh1", log.get("sh1").turnID());
        Assert.assertEquals("sh1", log.get("a1").turnID());
    }

    @Test
    public void revisionAdvancesOnEveryWrite() {        TranscriptLog log = new TranscriptLog();
        long start = log.revision();
        log.upsert(record("m1", "user", 10));
        log.mergePart("m1", textPart("p1", "x", "m1"));
        log.appendDelta("m1", "p1", "text", "y");
        log.remove(Set.of("m1"));

        Assert.assertTrue(log.revision() > start);
    }

    @Test
    public void enginePartsReplaceTheSyntheticPromptText() {
        TranscriptLog log = new TranscriptLog();
        log.upsertUserMessage("m1", "hi");
        Assert.assertEquals(1, log.get("m1").parts().size());
        Assert.assertEquals(
                TranscriptRecord.SYNTHETIC_PROMPT_PART_ID,
                log.get("m1").parts().get(0).get("id").getAsString());

        JsonObject update = record("m1", "user", 10);
        JsonArray parts = new JsonArray();
        parts.add(textPart("p1", "hi", "m1"));
        update.add("parts", parts);
        log.upsert(update);

        Assert.assertEquals(1, log.get("m1").parts().size());
        Assert.assertEquals("p1", log.get("m1").parts().get(0).get("id").getAsString());
    }

    @Test
    public void turnStartMovesThePendingPromptToTheEngineIdentity() {
        TranscriptLog log = new TranscriptLog();
        log.beginPendingUserMessage("req-1", "local-req-1", "hi");
        long createdAt = log.get("local-req-1").createdAt();

        Assert.assertTrue(log.adoptPendingUserMessage("req-1", "msg_prompt"));

        Assert.assertEquals(List.of("msg_prompt"), List.copyOf(log.ids()));
        TranscriptRecord adopted = log.get("msg_prompt");
        Assert.assertNotNull(adopted);
        Assert.assertEquals("user", adopted.role());
        Assert.assertEquals("msg_prompt", adopted.turnID());
        Assert.assertEquals(createdAt, adopted.createdAt());
        Assert.assertEquals("hi", adopted.parts().get(0).get("text").getAsString());
        Assert.assertNull(log.get("local-req-1"));
    }

    @Test
    public void daemonRequestIdIsAliasedToTheHostPromptRow() {
        TranscriptLog log = new TranscriptLog();
        log.beginPendingUserMessage("queue-1", "local-queue-1", "hi");
        log.aliasPendingRequest("1", "queue-1");

        Assert.assertTrue(log.adoptPendingUserMessage("1", "msg_prompt"));

        Assert.assertEquals(List.of("msg_prompt"), List.copyOf(log.ids()));
        Assert.assertEquals("hi", log.get("msg_prompt").parts().get(0).get("text").getAsString());
    }

    @Test
    public void daemonRequestIdIsAliasedToTheHostRecordId() {
        TranscriptLog log = new TranscriptLog();
        log.beginPendingUserMessage("queue-1", "local-queue-1", "hi");
        log.aliasPendingRequest("2", "local-queue-1");

        Assert.assertTrue(log.adoptPendingUserMessage("2", "msg_prompt"));

        Assert.assertEquals(List.of("msg_prompt"), List.copyOf(log.ids()));
        Assert.assertEquals("hi", log.get("msg_prompt").parts().get(0).get("text").getAsString());
    }

    @Test
    public void turnStartUsesTheRequestIdInsteadOfTheOldestPendingPrompt() {
        TranscriptLog log = new TranscriptLog();
        log.beginPendingUserMessage("req-a", "local-a", "first");
        log.beginPendingUserMessage("req-b", "local-b", "second");

        Assert.assertTrue(log.adoptPendingUserMessage("req-b", "msg_b"));

        Assert.assertNotNull(log.get("local-a"));
        Assert.assertNotNull(log.get("msg_b"));
        Assert.assertNull(log.get("local-b"));
        Assert.assertEquals("second", log.get("msg_b").parts().get(0).get("text").getAsString());
    }

    @Test
    public void engineUserRecordReplacesThePendingPromptByIdentity() {
        TranscriptLog log = new TranscriptLog();
        log.beginPendingUserMessage("local-1", "hi");
        Assert.assertEquals(List.of("local-1"), List.copyOf(log.ids()));

        JsonObject update = record("m1", "user", 20);
        JsonArray parts = new JsonArray();
        parts.add(textPart("p1", "hi", "m1"));
        update.add("parts", parts);
        log.confirmPendingUserMessage("m1");
        log.upsert(update);

        Assert.assertEquals(List.of("m1"), List.copyOf(log.ids()));
        Assert.assertNull(log.get("local-1"));
    }

    @Test
    public void anOpenTurnKeepsAssistantRowsStreamingUntilSettlement() {
        TranscriptLog log = new TranscriptLog();
        JsonObject user = record("u1", "user", 10);
        user.addProperty("turnID", "turn-1");
        log.upsert(user);
        log.beginTurn("turn-1");

        JsonObject assistant = record("a1", "assistant", 20);
        assistant.addProperty("turnID", "turn-1");
        assistant.addProperty("status", "complete");
        assistant.addProperty("completedAt", 30L);
        log.upsert(assistant);

        Assert.assertEquals(TranscriptRecord.Status.STREAMING, log.get("a1").status());
        Assert.assertEquals(0L, log.get("a1").completedAt());

        log.settleTurn("turn-1", TranscriptRecord.Status.COMPLETE, 40L);
        Assert.assertEquals(TranscriptRecord.Status.COMPLETE, log.get("a1").status());
        Assert.assertEquals(40L, log.get("a1").completedAt());
    }

    @Test
    public void aLateStreamingHeaderDoesNotReopenASettledTurn() {
        TranscriptLog log = new TranscriptLog();
        log.beginTurn("turn-1");
        JsonObject assistant = record("a1", "assistant", 20);
        assistant.addProperty("turnID", "turn-1");
        log.upsert(assistant);
        log.settleTurn("turn-1", TranscriptRecord.Status.COMPLETE, 40L);

        JsonObject lateHeader = record("a1", "assistant", 20);
        lateHeader.addProperty("turnID", "turn-1");
        lateHeader.addProperty("status", "streaming");
        lateHeader.addProperty("completedAt", 0L);
        log.upsert(lateHeader);

        Assert.assertEquals(TranscriptRecord.Status.COMPLETE, log.get("a1").status());
        Assert.assertEquals(40L, log.get("a1").completedAt());
    }

    @Test
    public void trimFromDropsTheBoundaryAndEveryLaterRecord() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "user", 10));
        log.upsert(record("m2", "assistant", 20));
        log.upsert(record("m3", "user", 30));
        log.upsert(record("m4", "assistant", 40));
        log.drainChanges();

        Assert.assertTrue(log.trimFrom("m3"));
        Assert.assertEquals(List.of("m1", "m2"), List.copyOf(log.ids()));

        TranscriptLog.Changes changes = log.drainChanges();
        Assert.assertEquals(List.of("m3", "m4"), changes.removed());
    }

    @Test
    public void trimFromAnUnknownBoundaryIsANoOp() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "user", 10));
        log.drainChanges();

        Assert.assertFalse(log.trimFrom("missing"));
        Assert.assertFalse(log.trimFrom(""));
        Assert.assertFalse(log.trimFrom(null));
        Assert.assertEquals(List.of("m1"), List.copyOf(log.ids()));
    }

    @Test
    public void aPromptWrittenAfterTheTrimSurvivesTheRevertCleanup() {
        TranscriptLog log = new TranscriptLog();
        log.upsert(record("m1", "user", 10));
        log.upsert(record("m2", "assistant", 20));
        log.upsert(record("m3", "user", 30));
        log.drainChanges();

        Assert.assertTrue(log.trimFrom("m3"));
        log.beginPendingUserMessage("req-1", "local-req-1", "hi");

        Assert.assertEquals(List.of("m1", "m2", "local-req-1"), List.copyOf(log.ids()));
    }
}
