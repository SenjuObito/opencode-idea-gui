package com.opencodebuddy.session;

import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.ui.jcef.JBCefBrowser;
import com.opencodebuddy.handler.core.HandlerContext;
import com.opencodebuddy.tab.TabEvent;
import com.opencodebuddy.tab.TabEventSink;
import com.opencodebuddy.tab.TabStreamRef;
import com.opencodebuddy.transcript.TranscriptLog;
import org.jetbrains.annotations.NotNull;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/**
 * Stream-boundary and turn-settlement contract of {@link SessionCallbackAdapter}.
 *
 * <p>{@code onStreamEnd} only flushes buffered deltas. The single terminal is
 * {@code turn.ended}, driven by the tab turn owner on settlement, with the
 * final transcript stage published synchronously before the terminal.</p>
 */
public class SessionCallbackAdapterStreamEndTest {

    /** Records the named events the adapter/coalescer published. */
    private static final class RecordingJsTarget implements TabEventSink {
        final List<TabEvent> events = new ArrayList<>();
        final List<String> calls = new ArrayList<>();

        @Override
        public void publish(TabEvent event) {
            events.add(event);
            StringBuilder sb = new StringBuilder(event.getType());
            if (event.getSessionId() != null) {
                sb.append(':').append(event.getSessionId());
            }
            for (Object value : event.getPayload().values()) {
                sb.append(':').append(value);
            }
            calls.add(sb.toString());
        }
    }

    private static final StreamMessageCoalescer.JsCallbackTarget NO_BROWSER =
            new StreamMessageCoalescer.JsCallbackTarget() {
                @Override
                public JBCefBrowser getBrowser() {
                    return null;
                }

                @Override
                public boolean isDisposed() {
                    return false;
                }

                @Override
                public HandlerContext getHandlerContext() {
                    return null;
                }
            };

    @Test
    public void streamEndOnlyFlushesAndDoesNotPublishTheTerminal() {
        RecordingJsTarget target = new RecordingJsTarget();
        SessionCallbackAdapter adapter = new SessionCallbackAdapter(
                "ses_a", null, target, null, () -> true, null, "tab-a");

        long turnId = adapter.startTurn();
        assertTrue(turnId > 0);
        adapter.onStreamEnd();

        assertTrue(target.events.stream().anyMatch(e -> "turn.started".equals(e.getType())));
        assertFalse("stream_end must not settle the tab turn",
                target.events.stream().anyMatch(e -> "turn.ended".equals(e.getType())));

        assertTrue(adapter.finishActiveTurn("idle"));
        List<TabEvent> terminals = target.events.stream()
                .filter(e -> "turn.ended".equals(e.getType())).toList();
        assertEquals(1, terminals.size());
        assertEquals(Long.valueOf(turnId), terminals.get(0).getTurnId());
        assertFalse("duplicate terminal is rejected by the owner gate",
                adapter.finishActiveTurn("idle"));
        adapter.deactivate();
    }

    @Test
    public void finalTranscriptStageIsPublishedBeforeTurnEnded() {
        RecordingJsTarget target = new RecordingJsTarget();
        TranscriptLog ledger = new TranscriptLog();
        // Consume the initial full-reload flag so settlement publishes a stage.
        ledger.consumeFullReload();
        ledger.drainChanges();
        ledger.upsertUserMessage("u1", "final prompt");

        StreamMessageCoalescer coalescer =
                new StreamMessageCoalescer("ses_a", "tab-a", target, NO_BROWSER);
        coalescer.setRef(new TabStreamRef("tab-a", "ses_a", "", 1L, null, ledger));
        SessionCallbackAdapter adapter = new SessionCallbackAdapter(
                "ses_a", coalescer, target, null, () -> true, null, "tab-a");

        long turnId = adapter.startTurn();
        assertTrue(turnId > 0);
        adapter.onStreamEnd();
        assertTrue(adapter.finishTurn(turnId, "idle"));

        int stageIndex = -1;
        int terminalIndex = -1;
        for (int i = 0; i < target.events.size(); i++) {
            TabEvent event = target.events.get(i);
            if ("transcript.stage".equals(event.getType()) && stageIndex < 0) {
                stageIndex = i;
                assertEquals("tab-a", event.getTabId());
                assertEquals("ses_a", event.getSessionId());
            }
            if ("turn.ended".equals(event.getType()) && terminalIndex < 0) {
                terminalIndex = i;
                assertEquals(Long.valueOf(turnId), event.getTurnId());
            }
        }
        assertTrue("final transcript.stage must be published", stageIndex >= 0);
        assertTrue("turn.ended must be published", terminalIndex >= 0);
        assertTrue("final transcript.stage must precede turn.ended", stageIndex < terminalIndex);
        assertEquals("repeated finishTurn must not emit a second terminal", 1,
                target.events.stream().filter(e -> "turn.ended".equals(e.getType())).count());
        adapter.deactivate();
    }

    /**
     * Regression: block boundaries now fire mid-response (one per content-block
     * edge), so deltas still buffered in the delta throttlers when onBlockReset
     * runs belong to the ending block. The adapter must flush them to the
     * frontend BEFORE resetting; a bare reset() silently drops the buffered tail
     * and forces the frontend onto updateMessages snapshot rendering (visible as
     * thinking text jumping in chunks instead of streaming).
     *
     * <p>Exercised through the real SessionCallbackAdapter with test-friendly
     * collaborators; the throttlers' default constructor flushes synchronously
     * via flushNow(), so no IntelliJ Application is needed — the headless
     * invokeLater in onBlockReset happens after the ordering under test.
     */
    @Test
    public void blockResetFlushesBufferedDeltasBeforeClearing() throws Exception {
        RecordingJsTarget jsTarget = new RecordingJsTarget();
        SessionCallbackAdapter adapter = new SessionCallbackAdapter(
                "ses_test",
                null,
                jsTarget,
                null,
                () -> true,
                null
        );

        // Deltas arrive and sit in the throttlers' 33ms window...
        adapter.onContentDelta("text-tail");
        adapter.onThinkingDelta("thinking-tail");

        // onBlockReset dispatches its JS notification via invokeLater, which has
        // no Application in headless tests. The flush-before-reset ordering under
        // test completes before that call, so a benign proxy stub suffices.
        // Not restored afterwards: setApplication(null, ...) is rejected by the
        // platform's @NotNull contract, and each Gradle test fork owns its JVM.
        ApplicationManager.setApplication(invokeLaterInlineApplication());
        adapter.onBlockReset();

        // Every session-level event names its tab as the last argument; an
        // adapter without a tab sends an empty one and the webview falls back
        // to its session-based routing.
        assertTrue(jsTarget.calls.stream().anyMatch(c -> c.startsWith("content.delta:") && c.contains("text-tail")));
        assertTrue(jsTarget.calls.stream().anyMatch(c -> c.startsWith("thinking.delta:") && c.contains("thinking-tail")));
        adapter.deactivate();
    }

    /**
     * Headless Application stub whose invokeLater runs the runnable inline — the
     * adapter only needs a non-null application for its EDT dispatch.
     */
    private static @NotNull Application invokeLaterInlineApplication() {
        return (Application) Proxy.newProxyInstance(
                Application.class.getClassLoader(),
                new Class<?>[] { Application.class },
                (proxy, method, args) -> {
                    if ("invokeLater".equals(method.getName()) && args != null && args.length >= 1) {
                        ((Runnable) args[0]).run();
                        return null;
                    }
                    if (method.getName().equals("isDispatchThread")) {
                        return Boolean.TRUE;
                    }
                    // Unimplemented platform calls are irrelevant to this test;
                    // returning defaults keeps the stub minimal.
                    Class<?> type = method.getReturnType();
                    if (type == boolean.class) {
                        return Boolean.FALSE;
                    }
                    if (ModalityState.class.isAssignableFrom(type)) {
                        return ModalityState.NON_MODAL;
                    }
                    return null;
                }
        );
    }
}
