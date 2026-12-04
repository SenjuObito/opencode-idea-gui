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
    public void revisionAdvancesOnEveryWrite() {        TranscriptLog log = new TranscriptLog();
        long start = log.revision();
        log.upsert(record("m1", "user", 10));
        log.mergePart("m1", textPart("p1", "x", "m1"));
        log.appendDelta("m1", "p1", "text", "y");
        log.remove(Set.of("m1"));

        Assert.assertTrue(log.revision() > start);
    }
}
