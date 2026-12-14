package com.opencodebuddy.tab;

import com.opencodebuddy.session.OpencodeSession;
import com.opencodebuddy.transcript.TranscriptLog;

/**
 * One immutable snapshot of everything a transport needs to publish a frame.
 *
 * <p>The publish path used to read its address ({@code tabId}), its content
 * ({@code callbackTarget.getSession()}) and its version ({@code tabEpoch})
 * from three independent fields. Those fields could be updated at different
 * moments — or, worse, one of them could resolve through the *active* tab — so
 * a frame could be addressed to one tab while carrying another tab's ledger.</p>
 *
 * <p>A ref keeps the four facts together: they are captured from the owner
 * ({@link TabRecord}) in one read and handed to the transport as a value. The
 * transport never resolves identity itself.</p>
 */
public record TabStreamRef(
        String tabId,
        String sessionId,
        String engineEpoch,
        long tabEpoch,
        OpencodeSession session,
        TranscriptLog ledger
) {

    public static final TabStreamRef EMPTY = new TabStreamRef(null, null, "", 0L, null, null);

    public boolean hasTab() {
        return tabId != null && !tabId.isBlank();
    }

    public boolean hasSession() {
        return sessionId != null && !sessionId.isBlank();
    }

    /** The session id to stamp on a frame, or {@code null} when un-attributable. */
    public String routableSessionId() {
        return hasSession() ? sessionId : null;
    }

    public TabStreamRef withTabId(String value) {
        return new TabStreamRef(value, sessionId, engineEpoch, tabEpoch, session, ledger);
    }

    public TabStreamRef withSessionId(String value) {
        return new TabStreamRef(tabId, value, engineEpoch, tabEpoch, session, ledger);
    }

    public TabStreamRef withTabEpoch(long value) {
        return new TabStreamRef(tabId, sessionId, engineEpoch, value, session, ledger);
    }
}
