package com.opencodebuddy.tab;

/**
 * The tab-owned gate for the host turn lifecycle.
 *
 * <p>The tab actor owns the identity of a running turn and is the single place
 * that decides whether a terminal signal still belongs to the current turn.
 * The protocol adapter only forwards facts and emits events after this gate
 * accepts a transition; it never keeps a second copy of the active turn.</p>
 */
public interface TabTurnGate {

    /**
     * Start a turn on this tab and return its host-allocated identity.
     *
     * @return the positive host turn id, or {@code -1} when the tab is closed
     */
    long beginTurn();

    /**
     * Settle the running turn.
     *
     * <p>First wins. A terminal addressed to another turn, or a repeat of an
     * already settled turn, is refused without touching the tab state.</p>
     *
     * @return {@code true} when this call transitioned the turn
     */
    boolean settleTurn(long turnId);

    /** The host id of the turn currently running, or {@code null}. */
    Long activeTurnId();
}
