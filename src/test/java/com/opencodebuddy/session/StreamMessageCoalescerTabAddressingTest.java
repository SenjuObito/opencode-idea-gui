package com.opencodebuddy.session;

import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.opencodebuddy.handler.core.HandlerContext;
import com.opencodebuddy.tab.TabEvent;
import com.opencodebuddy.tab.TabStreamRef;
import com.intellij.ui.jcef.JBCefBrowser;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The first send of a tab happens before the daemon has reported a session id.
 * Its snapshot is still the truth about that tab's conversation, so a
 * tab-addressed coalescer must publish it; only a frame that names neither a
 * tab nor a session is unattributable.
 */
public class StreamMessageCoalescerTabAddressingTest {

    private static Application previousApplication;

    @BeforeClass
    public static void installSynchronousApplication() {
        previousApplication = ApplicationManager.getApplication();
        ApplicationManager.setApplication(synchronousApplication());
    }

    @Before
    public void ensureSynchronousApplication() {
        if (ApplicationManager.getApplication() == null) {
            ApplicationManager.setApplication(synchronousApplication());
        }
    }

    @AfterClass
    public static void restoreApplication() {
        ApplicationManager.setApplication(previousApplication);
    }

    /** Runs the coalescer's pooled work inline so the assertions are deterministic. */
    private static Application synchronousApplication() {
        return (Application) Proxy.newProxyInstance(
                Application.class.getClassLoader(),
                new Class<?>[]{Application.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "executeOnPooledThread":
                        case "invokeLater":
                            if (args != null && args.length >= 1 && args[0] instanceof Runnable) {
                                ((Runnable) args[0]).run();
                            }
                            return null;
                        case "isDispatchThread":
                            return Boolean.TRUE;
                        case "isWriteThread":
                        case "isReadAccessAllowed":
                        case "hasWriteAction":
                        case "isDisposed":
                        case "isUnitTestMode":
                        case "isHeadlessEnvironment":
                        case "isInternal":
                        case "isEAP":
                            return Boolean.FALSE;
                        case "getAnyModalityState":
                        case "getDefaultModalityState":
                        case "getCurrentModalityState":
                        case "getNoneModalityState":
                            return ModalityState.NON_MODAL;
                        default:
                            return null;
                    }
                });
    }

    private static final class NoopTarget implements StreamMessageCoalescer.JsCallbackTarget {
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
    }

    private static List<OpencodeSession.Message> userMessages(String text) {
        return List.of(new OpencodeSession.Message(OpencodeSession.Message.Type.USER, text));
    }

    @Test
    public void tabAddressedSnapshotIsPublishedBeforeSessionId() {
        List<TabEvent> published = new ArrayList<>();
        StreamMessageCoalescer coalescer = new StreamMessageCoalescer(
                null, "tab-1", published::add, new NoopTarget());
        try {
            coalescer.enqueue(userMessages("first"));
            coalescer.flush(null);

            assertEquals("the pre-session snapshot must not be dropped", 1, published.size());
            TabEvent event = published.get(0);
            assertTrue(event.getType().startsWith("transcript.")
                    || "message.snapshot".equals(event.getType()));
            assertEquals("tab-1", event.getTabId());
            assertTrue("no canonical session id exists yet", event.getSessionId() == null);
        } finally {
            coalescer.dispose();
        }
    }

    @Test
    public void unattributedSnapshotIsDropped() {
        List<TabEvent> published = new ArrayList<>();
        StreamMessageCoalescer coalescer = new StreamMessageCoalescer(
                null, null, published::add, new NoopTarget());
        try {
            coalescer.enqueue(userMessages("first"));
            coalescer.flush(null);

            assertTrue("a frame with neither identity must not reach a tab", published.isEmpty());
        } finally {
            coalescer.dispose();
        }
    }

    /**
     * A target whose "active session" is a different tab's session.
     *
     * <p>This is the shape that produced the cross-tab publish: a window-level
     * callback resolves whichever session is active, so a background tab's
     * frame could be stamped with the foreground tab's identity. Identity must
     * come from the captured ref, never from this lookup.</p>
     */
    private static final class ActiveSessionTarget
            implements StreamMessageCoalescer.JsCallbackTarget {
        private OpencodeSession active;

        ActiveSessionTarget(OpencodeSession active) {
            this.active = active;
        }

        @Override
        public com.intellij.ui.jcef.JBCefBrowser getBrowser() {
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

        @Override
        public OpencodeSession getSession() {
            return active;
        }
    }

    private static TabStreamRef refFor(
            String tabId, String sessionId, String engineEpoch, long tabEpoch, OpencodeSession session) {
        return new TabStreamRef(
                tabId, sessionId, engineEpoch, tabEpoch, session, session.getTranscriptLog());
    }

    @Test
    public void framesKeepTheCapturedTabWhenAnotherSessionIsActive() {
        OpencodeSession ownerA = new OpencodeSession(null, null);
        OpencodeSession activeB = new OpencodeSession(null, null);
        ActiveSessionTarget target = new ActiveSessionTarget(activeB);
        List<TabEvent> published = new ArrayList<>();
        StreamMessageCoalescer coalescer = new StreamMessageCoalescer(
                null, null, published::add, target);
        try {
            coalescer.setRef(refFor("tab-a", "ses_a", "engine-a", 7L, ownerA));
            coalescer.enqueue(userMessages("hi"));
            coalescer.flush(null);

            assertTrue("tab A must publish even though tab B is active", !published.isEmpty());
            for (TabEvent event : published) {
                assertTrue("unexpected frame " + event.getType(),
                        event.getType().startsWith("transcript.")
                                || "message.snapshot".equals(event.getType()));
                assertEquals("tab-a", event.getTabId());
                assertEquals("ses_a", event.getSessionId());
            }

            // The foreground tab changes: nothing about tab A's identity may
            // follow it.
            target.active = ownerA;
            coalescer.setRef(refFor("tab-a", "ses_a", "engine-a", 7L, ownerA));
            published.clear();
            coalescer.enqueue(userMessages("hi again"));
            coalescer.flush(null);
            for (TabEvent event : published) {
                assertEquals("tab-a", event.getTabId());
                assertEquals("ses_a", event.getSessionId());
            }
        } finally {
            coalescer.dispose();
        }
    }

    @Test
    public void openAndStageAgreeOnEpochAndRevision() {
        OpencodeSession owner = new OpencodeSession(null, null);
        List<TabEvent> published = new ArrayList<>();
        StreamMessageCoalescer coalescer = new StreamMessageCoalescer(
                null, null, published::add, new NoopTarget());
        try {
            coalescer.setRef(refFor("tab-a", "ses_a", "engine-a", 7L, owner));
            coalescer.enqueue(userMessages("hi"));
            coalescer.flush(null);

            TabEvent open = null;
            for (TabEvent event : published) {
                if ("transcript.open".equals(event.getType())) {
                    open = event;
                }
            }
            assertTrue("the first publish is a full copy", open != null);
            assertEquals("engine-a", String.valueOf(open.getPayload().get("engineEpoch")));
            assertEquals(7L, ((Number) open.getPayload().get("tabEpoch")).longValue());

            published.clear();
            coalescer.enqueue(userMessages("hi"));
            coalescer.flush(null);
            TabEvent stage = null;
            for (TabEvent event : published) {
                if ("transcript.stage".equals(event.getType())) {
                    stage = event;
                }
            }
            assertTrue("a follow-up publish is a stage", stage != null);
            assertEquals("stage must carry the same incarnation", 7L,
                    ((Number) stage.getPayload().get("tabEpoch")).longValue());
            assertEquals("engine-a", String.valueOf(stage.getPayload().get("engineEpoch")));
            assertEquals("tab-a", stage.getTabId());
            assertEquals("ses_a", stage.getSessionId());
            long stageBase = ((Number) stage.getPayload().get("baseRevision")).longValue();
            long stageRevision = ((Number) stage.getPayload().get("revision")).longValue();
            assertEquals("a stage continues the opened document", stageBase, stageRevision);
        } finally {
            coalescer.dispose();
        }
    }
}
