/**
 * streamingCallbacks.ts
 *
 * Registers window bridge callbacks for streaming:
 * onStreamStart, onContentDelta, onThinkingDelta, onStreamEnd, onPermissionDenied.
 */

import type { UseWindowCallbacksOptions } from '../../useWindowCallbacks';
import type { ClaudeMessage } from '../../../types';
import { sendWindowCommand } from '../../../utils/bridge';
import { registerHostEvents } from '../../../utils/hostEventRegistry';
import { isSessionTransitioning, owningTabIdForSession } from '../tabTransition';
import { readJson, type HostEventEnvelope, type HostEventPayload } from '../../../utils/hostEventTypes';
import { THROTTLE_INTERVAL } from '../../useStreamingMessages';
import { parseSequence, advanceMinAcceptedSequence } from '../sequenceBarrier';
import { getStreamEndHandlingMode } from '../messageSync';
import { resolveSessionId } from '../../../utils/sessionIdentity';
import { getTabStore } from '../../../store/tabStore';
import { messagesFromRecordDoc } from '../../../store/recordDocAdapter';

/**
 * Per-session turn start timestamp registry to prevent cross-session timer pollution
 * when users switch tabs during streaming.
 */
const sessionTurnStartTimes = new Map<string, number>();

/** Parse a host-assigned positive turn id from an envelope/payload value. */
function parseHostTurnId(value: unknown): number | null {
  if (typeof value === 'number' && Number.isSafeInteger(value) && value > 0) {
    return value;
  }
  if (typeof value === 'string' && /^\d+$/.test(value.trim())) {
    const parsed = Number(value.trim());
    return Number.isSafeInteger(parsed) && parsed > 0 ? parsed : null;
  }
  return null;
}

/**
 * Pour every tool_use_id carried by tool_result blocks inside one message's raw
 * into the supplied accumulator.
 *
 * Writing into a caller-provided Set (instead of returning a fresh one) lets
 * {@link collectUnresolvedToolUseIds} fold every message into a single pass
 * without per-message intermediate allocations. A no-op when the message has
 * no usable raw or no tool_result blocks.
 */
const harvestToolResultIdsInto = (
  message: ClaudeMessage | undefined,
  target: Set<string>,
): void => {
  if (!message?.raw) return;
  const rawObj = typeof message.raw === 'string' ? JSON.parse(message.raw) : message.raw;
  const content = rawObj?.content ?? rawObj?.message?.content;
  if (!Array.isArray(content)) return;
  for (const block of content as Array<{ type?: string; tool_use_id?: string }>) {
    if (block?.type === 'tool_result' && block.tool_use_id) {
      target.add(block.tool_use_id);
    }
  }
};

/**
 * Scans assistant messages containing tool_use blocks and returns IDs that have
 * no matching tool_result anywhere in the conversation.
 *
 * scope: 'lastTurn'  — only inspect the most recent assistant tool_use group and
 *                       every consecutive user message trailing it (default;
 *                       used by onPermissionDenied + onStreamEnd, where only the
 *                       active turn can have stragglers). The trailing sweep
 *                       stops at the first non-user message so results from a
 *                       later turn never leak into this turn's resolution set.
 * scope: 'all'       — collect every tool_use ID across the whole message list
 *                       and check against every tool_result block anywhere.
 *                       Required by historyLoadComplete because a replayed
 *                       Codex session may contain multiple aborted turns whose
 *                       missing results would otherwise be invisible to the
 *                       lastTurn heuristic.
 *
 * Without this, tool blocks like BashToolGroupBlock keep rendering pending
 * spinners forever because parseBashItem treats `result == null` as "still
 * running".
 */
export function collectUnresolvedToolUseIds(
  messages: ClaudeMessage[],
  scope: 'lastTurn' | 'all' = 'lastTurn',
): string[] {
  const idsToAdd: string[] = [];
  try {
    if (scope === 'all') {
      // Pass 1: gather every tool_result id present anywhere in the conversation.
      const resolvedIds = new Set<string>();
      for (const msg of messages) {
        harvestToolResultIdsInto(msg, resolvedIds);
      }
      // Pass 2: flag every assistant tool_use without a matching result.
      for (const msg of messages) {
        if (msg.type !== 'assistant' || !msg.raw) continue;
        const rawObj = typeof msg.raw === 'string' ? JSON.parse(msg.raw) : msg.raw;
        const content = rawObj?.content ?? rawObj?.message?.content;
        if (!Array.isArray(content)) continue;
        for (const block of content as Array<{ type?: string; id?: string }>) {
          if (block?.type === 'tool_use' && block.id
              && !resolvedIds.has(block.id)
              && !window.__deniedToolIds?.has(block.id)) {
            idsToAdd.push(block.id);
          }
        }
      }
      return idsToAdd;
    }

    // scope === 'lastTurn'
    for (let i = messages.length - 1; i >= 0; i--) {
      const msg = messages[i];
      if (msg.type !== 'assistant' || !msg.raw) continue;
      const rawObj = typeof msg.raw === 'string' ? JSON.parse(msg.raw) : msg.raw;
      const content = rawObj.content || rawObj.message?.content;
      if (!Array.isArray(content)) continue;

      const toolUses = content.filter(
        (block: { type?: string; id?: string }) =>
          block.type === 'tool_use' && block.id,
      ) as Array<{ type: string; id: string; name?: string }>;
      if (toolUses.length === 0) continue;

      // Collect tool_result ids from EVERY user message trailing this assistant,
      // not just messages[i + 1]. The backend (ClaudeMessageHandler.handleToolResult)
      // emits one user message per tool_result, so N parallel tool_use fan out into
      // N consecutive user messages. Stopping at the first result message would
      // strand the remaining tool_use ids and mark them as interrupted (red badge)
      // even though their results are present further down the list. The sweep
      // halts at the first non-user message (e.g. the next assistant) so results
      // belonging to a later turn never leak into this turn's resolution set.
      const existingResultIds = new Set<string>();
      for (let j = i + 1; j < messages.length; j++) {
        const follower = messages[j];
        if (follower?.type !== 'user') break;
        harvestToolResultIdsInto(follower, existingResultIds);
      }

      for (const tu of toolUses) {
        if (!existingResultIds.has(tu.id) && !window.__deniedToolIds?.has(tu.id)) {
          let resolvedElsewhere = false;
          for (const m of messages) {
            harvestToolResultIdsInto(m, existingResultIds);
            if (existingResultIds.has(tu.id)) {
              resolvedElsewhere = true;
              break;
            }
          }
          if (!resolvedElsewhere) {
            idsToAdd.push(tu.id);
          }
        }
      }
      break;
    }
  } catch (e) {
    console.error('[Frontend] Error in collectUnresolvedToolUseIds:', e);
  }
  return idsToAdd;
}

export function registerStreamingCallbacks(options: UseWindowCallbacksOptions): void {
  /**
   * The tab an event belongs to: the named tab, else the session's binding
   * (including a tab that is still switching to that session).
   */
  const ownerTabFor = (
    targetTabId: string | null | undefined,
    targetSessionId: string | null | undefined,
  ): string | null => targetTabId ?? owningTabIdForSession(targetSessionId);

  const {
    setStreamingActive,
    setLoading,
    setLoadingStartTime,
    setIsThinking,
    setExpandedThinking,
    streamingContentRef,
    streamingThinkingRef,
    isStreamingRef,
    useBackendStreamingRenderRef,
    autoExpandedThinkingKeysRef,
    streamingMessageIndexRef,
    streamingTurnIdRef,
    turnIdCounterRef,
    lastContentUpdateRef,
    contentUpdateTimeoutRef,
    lastThinkingUpdateRef,
    thinkingUpdateTimeoutRef,
  } = options;

  // ── Stream stall watchdog ──
  // Tracks the last time we received any streaming activity (delta or
  // updateMessages during streaming).  A periodic check auto-recovers
  // if the backend's onStreamEnd signal was silently lost.
  // Exposed on window so messageCallbacks can also bump this on updateMessages.
  //
  // The interval handle is stored on `window` so that if registerStreamingCallbacks
  // is called again (e.g., HMR, parent re-render), the previous interval is
  // cleared first — preventing multiple watchdogs from running simultaneously.
  if (window.__stallWatchdogInterval != null) {
    clearInterval(window.__stallWatchdogInterval);
    window.__stallWatchdogInterval = null;
  }
  window.__lastStreamActivityAt = 0;

  const clearStallWatchdog = () => {
    if (window.__stallWatchdogInterval != null) {
      clearInterval(window.__stallWatchdogInterval);
      window.__stallWatchdogInterval = null;
    }
  };

  const startStallWatchdog = () => {
    // Intentionally no-op: do not auto-interrupt streaming turns on inactivity,
    // as long-running commands, large codebase indexing, or deep reasoning may take arbitrarily long.
    clearStallWatchdog();
    window.__lastStreamActivityAt = Date.now();
  };

  const onStreamStart = (_payload: HostEventPayload | undefined, env?: HostEventEnvelope) => {
    // The identity travels in the envelope, the content in the payload.
    const targetSessionId: string | null = env?.sessionId ?? null;
    const targetTabId: string | null = env?.tabId ?? null;
    const hostTurnId = parseHostTurnId(env?.turnId ?? _payload?.turnId);
    const rawTurnStartTime = _payload?.turnStartTime;
    const hostTurnStartTime =
      typeof rawTurnStartTime === 'number' && Number.isFinite(rawTurnStartTime) && rawTurnStartTime > 0
        ? rawTurnStartTime
        : null;
    const isReplay = _payload?.mode === 'replay';

    const tabStore = getTabStore();
    const hasTabs = tabStore.size() > 0;
    const ownerTabId = ownerTabFor(targetTabId, targetSessionId);
    // No tab owns this identity: a closed tab has nowhere to write, and falling
    // through would start the stream of whichever tab is on screen.
    if (hasTabs && !ownerTabId) return;
    const ownerRecord = ownerTabId ? tabStore.findById(ownerTabId) : null;
    // Repeated turn.started for the turn already live is idempotent. When the
    // runtime refs were wiped (webview reload replay), still let it rebuild
    // the local stream refs while keeping the same activeTurnId.
    if (hostTurnId != null && ownerRecord?.activeTurnId === hostTurnId && isStreamingRef.current) {
      return;
    }
    const existingStartTime =
      (typeof ownerRecord?.turnStartedAt === 'number' && ownerRecord.turnStartedAt > 0
        ? ownerRecord.turnStartedAt
        : null)
      ?? (targetSessionId ? sessionTurnStartTimes.get(targetSessionId) ?? null : null);
    const activeTurnId = hostTurnId ?? 0;
    const isBackground = Boolean(ownerTabId) && !tabStore.isActiveTab(ownerTabId);
    if (isBackground) {
      const resolvedStartTime =
        hostTurnStartTime
        ?? (isReplay || (hostTurnId != null && ownerRecord?.activeTurnId === hostTurnId)
          ? existingStartTime
          : null)
        ?? Date.now();
      if (targetSessionId) {
        sessionTurnStartTimes.set(targetSessionId, resolvedStartTime);
      }
      const markStarted = (t: any) => {
        t.streamingActive = true;
        t.loading = true;
        t.turnStartedAt = resolvedStartTime;
        t.activeTurnId = activeTurnId;
      };
      tabStore.updateTab(ownerTabId, markStarted);
      return;
    }

    // A tab that is switching sessions ignores the events of the session it is
    // leaving. Other tabs are unaffected: the guard is per tab.
    if (isSessionTransitioning(targetSessionId)) return;
    // Clear any stale pending updateMessages from previous turn.
    // This prevents onStreamEnd from using outdated snapshot data.
    if (typeof window.__cancelPendingUpdateMessages === 'function') {
      window.__cancelPendingUpdateMessages();
    }
    // Explicit null in case the rAF already executed (clearing pendingUpdateRaf)
    // but __pendingUpdateJson was not yet cleared by the rAF callback.
    window.__pendingUpdateJson = null;
    window.__pendingLiveDraftJson = null;
    // Clear the previous stream-ended marker when a new turn starts
    window.__lastStreamEndedTurnId = undefined;
    window.__lastStreamEndedAt = undefined;
    // Clear idempotency guard for the new turn
    window.__streamEndProcessedTurnId = undefined;
    // Record turn start time for duration calculation in onStreamEnd; never
    // overwrite an active turn's start timestamp during replay/tab switch.
    const turnNow =
      hostTurnStartTime
      ?? (isReplay || (hostTurnId != null && ownerRecord?.activeTurnId === hostTurnId)
        ? existingStartTime
        : null)
      ?? Date.now();
    window.__turnStartedAt = turnNow;
    // Record the start against the event's own session: during a switch the
    // active tab still carries the outgoing one, which lost the duration.
    const turnSessionId = targetSessionId
      ?? tabStore.getActiveSessionId()
      ?? options.currentSessionIdRef?.current; // legacy-allow: a window with no tab strip has only the view's session
    if (turnSessionId) {
      sessionTurnStartTimes.set(turnSessionId, turnNow);
    }
    const markStarted = (t: any) => {
      t.streamingActive = true;
      t.loading = true;
      t.turnStartedAt = turnNow;
      t.activeTurnId = activeTurnId;
    };
    if (ownerTabId) {
      tabStore.updateTab(ownerTabId, markStarted);
    } else {
      tabStore.updateActiveTab((t: any) => {
        markStarted(t);
        return t;
      });
    }
    streamingContentRef.current = '';
    streamingThinkingRef.current = '';
    isStreamingRef.current = true;
    startStallWatchdog();
    useBackendStreamingRenderRef.current = false;
    autoExpandedThinkingKeysRef.current.clear();
    setStreamingActive(true);

    // FIX: Always reset streamingMessageIndexRef regardless of backend streaming mode
    streamingMessageIndexRef.current = -1;
    turnIdCounterRef.current += 1;
    streamingTurnIdRef.current = turnIdCounterRef.current;
  };

  // rAF-scheduled streaming update: frame-aligned, avoids setTimeout jank.
  // Factory that creates a throttled scheduler bound to a specific timeoutRef +
  // lastUpdateRef pair.  patchAssistantForStreaming reads streamingContentRef /
  // streamingThinkingRef from the hook closure, so the factory only needs to
  // know which ref pair to guard against double-scheduling.
  const createStreamingRafScheduler = (
    timeoutRef: React.MutableRefObject<number | null>,
    lastUpdateRef: React.MutableRefObject<number>,
  ) => {
    const scheduleRaf = (): void => {
      if (timeoutRef.current != null) return;
      const tabStore = getTabStore();
      const scheduledTabId = tabStore.getActiveTabId() || getTabStore().getActiveTabId() || null;
      timeoutRef.current = requestAnimationFrame(() => {
        timeoutRef.current = null;
        // A tab switch between scheduling and this frame must not paint the
        // outgoing tab's buffer into the new active tab.
        const currentTabId = tabStore.getActiveTabId() || getTabStore().getActiveTabId() || null;
        if (scheduledTabId && currentTabId && scheduledTabId !== currentTabId) {
          return;
        }
        // Guard: the turn may have ended (or been interrupted by the user)
        // while this frame was queued. patchAssistantForStreaming reads the
        // delta buffers unconditionally and force-sets isStreaming: true, so a
        // stale frame would flush buffered content into whichever assistant
        // message streamingMessageIndexRef still points at — leaking one turn's
        // text into another's bubble. Bail out; the authoritative onStreamEnd
        // updater owns the final write for that message.
        if (!isStreamingRef.current) return;
        const now = Date.now();
        const elapsed = now - lastUpdateRef.current;
        if (elapsed < THROTTLE_INTERVAL) {
          scheduleRaf(); // too soon — wait for next frame
          return;
        }
        lastUpdateRef.current = now;
      });
    };
    return scheduleRaf;
  };

  const scheduleContentRaf = createStreamingRafScheduler(contentUpdateTimeoutRef, lastContentUpdateRef);
  const scheduleThinkingRaf = createStreamingRafScheduler(thinkingUpdateTimeoutRef, lastThinkingUpdateRef);

  /**
   * Recover streaming state when stream content arrives but we believe we are
   * idle.  `onStreamStart` is the authoritative start signal, but it can be
   * dropped (delivered before `window.onStreamStart` was registered, or lost on
   * a transient channel).  Because the coalescer also pushes message snapshots
   * via `updateMessages` independent of `streamingActive`, content would still
   * render while `streamingActive` stayed false — so the host looked busy but
   * the StatusPanel behaved as if the turn had settled.  An incoming
   * content/thinking delta is undeniable proof the backend is mid-stream, so we
   * recover the streaming state here.
   */
  const ensureStreamingActive = (): void => {
    if (isStreamingRef.current) return;
    isStreamingRef.current = true;
    // Streaming activity is proof of a running turn even when the start signal
    // was missed. It only marks the explicit turn pending when the tab knows no
    // host turn id yet; the real host id from turn.started is never overwritten.
    getTabStore().updateActiveTab((tab: any) => ({
      ...tab,
      activeTurnId: tab.activeTurnId ?? 0,
      streamingActive: true,
    }));
    if (streamingTurnIdRef.current <= 0) {
      turnIdCounterRef.current += 1;
      streamingTurnIdRef.current = turnIdCounterRef.current;
    }
    setStreamingActive(true);
    startStallWatchdog();
  };

  /**
   * Append a content delta to a tab's transcript.
   *
   * <p>Copy-on-write: the tab object is cloned but its messages array is
   * shared with whatever the active view may already hold. Mutating in place
   * would let React skip a re-render after the user switches to this tab (the
   * array reference never changed), silently dropping the deltas that arrived
   * in between.</p>
   */
  const markTabStreamingForDelta = (t: any): void => {
    t.streamingActive = true;
    t.loading = true;
    t.activeTurnId = t.activeTurnId ?? 0;
  };

  const onContentDelta = (payload: HostEventPayload | undefined, env?: HostEventEnvelope) => {
    const delta = String(payload?.delta ?? '');
    // An empty id is NOT "the active session". Routing a delta there is exactly
    // how two concurrently-streaming sessions swapped text.
    const targetSessionId = resolveSessionId(env?.sessionId ?? null, 'onContentDelta');
    if (targetSessionId === null) return;
    // The host names the owning tab: routing by tab id is exact.
    const targetTabId = env?.tabId ?? null;

    const tabStore = getTabStore();
    const hasTabs = tabStore.size() > 0;
    const ownerTabId = ownerTabFor(targetTabId, targetSessionId);
    if (hasTabs && !ownerTabId) return;
    if (ownerTabId && !tabStore.isActiveTab(ownerTabId)) {
      tabStore.updateTab(ownerTabId, (t: any) => {
        markTabStreamingForDelta(t);
      });
      return;
    }

    if (isSessionTransitioning(targetSessionId)) return;
    ensureStreamingActive();
    window.__lastStreamActivityAt = Date.now();
    streamingContentRef.current += delta;
    scheduleContentRaf();
  };

  const onThinkingDelta = (payload: HostEventPayload | undefined, env?: HostEventEnvelope) => {
    const delta = String(payload?.delta ?? '');
    const targetSessionId = resolveSessionId(env?.sessionId ?? null, 'onThinkingDelta');
    if (targetSessionId === null) return;
    // The host names the owning tab: routing by tab id is exact.
    const targetTabId = env?.tabId ?? null;

    const markThinking = (t: any) => {
      t.streamingActive = true;
      t.loading = true;
      t.activeTurnId = t.activeTurnId ?? 0;
      t.isThinking = true;
    };

    const tabStore = getTabStore();
    const hasTabs = tabStore.size() > 0;
    const ownerTabId = ownerTabFor(targetTabId, targetSessionId);
    if (hasTabs && !ownerTabId) return;
    if (ownerTabId && !tabStore.isActiveTab(ownerTabId)) {
      tabStore.updateTab(ownerTabId, markThinking);
      return;
    }

    if (isSessionTransitioning(targetSessionId)) return;
    ensureStreamingActive();
    window.__lastStreamActivityAt = Date.now();
    streamingThinkingRef.current += delta;
    scheduleThinkingRaf();
  };

  // Mark any tool_use block that never received a tool_result as denied, so its
  // card stops spinning. Runs against the current message list; a no-op on a
  // fully-resolved turn. Used both on normal stream end and on the turn-ended-
  // without-a-stream paths (errors, non-streaming turns) so a failed turn never
  // leaves the agent's last tool hanging forever.
  const finalizeUnresolvedToolUses = () => {
    if (!window.__deniedToolIds) {
      window.__deniedToolIds = new Set<string>();
    }
    try {
      const tab = getTabStore().getActiveTab();
      const doc = tab.recordDoc;
      const messages = doc?.hasOpened
        ? messagesFromRecordDoc(doc)
        : tab.transcript.getSnapshot();
      const interruptedIds = collectUnresolvedToolUseIds(messages);
      if (interruptedIds.length === 0) return;
      const denied = window.__deniedToolIds!;
      for (const id of interruptedIds) denied.add(id);
      // A fresh tab reference re-renders the now-denied tool cards.
      getTabStore().touchTab(tab.id);
    } catch (error) {
      console.error('[Frontend] Failed to finalize unresolved tool ids:', error);
    }
  };

  /**
   * Re-dispatch a terminal that arrived while the UI was mid session-switch.
   *
   * The old code did `if (transitioning) return;` — a terminal
   * arriving during a switch was swallowed outright, which is one way a tab kept
   * showing a spinner long after its turn had ended. A terminal is never safe to
   * drop, so it is retried until the transition completes (bounded, so a stuck
   * transition flag cannot spin forever).
   */
  const TRANSITION_DEFER_MAX_MS = 5000;
  const deferUntilTransitionComplete = (sessionId: string | null, retry: () => void): void => {
    const startedAt = Date.now();
    const tick = (): void => {
      if (!isSessionTransitioning(sessionId) || Date.now() - startedAt > TRANSITION_DEFER_MAX_MS) {
        retry();
        return;
      }
      setTimeout(tick, 50);
    };
    setTimeout(tick, 50);
  };

  const processedHostTurnEnds = new Set<string>();

  const onStreamEnd = (payload: HostEventPayload | undefined, env?: HostEventEnvelope) => {
    let targetSessionId: string | null = env?.sessionId ?? null;
    const sequence = payload?.sequence as string | number | undefined;
    // The host names the owning tab: routing by tab id is exact.
    const targetTabId = env?.tabId ?? null;
    const terminalTurnId = readJson<{ turnId?: unknown }>(payload?.terminal)?.turnId;
    const hostTurnId = parseHostTurnId(env?.turnId ?? payload?.turnId ?? terminalTurnId);

    // A terminal with no identity is dropped rather than applied to the active
    // tab: applying it there is how stopping session B cleared session A's
    // spinner while leaving B's own tab spinning.
    targetSessionId = resolveSessionId(targetSessionId, 'onStreamEnd');
    if (targetSessionId === null) return;

    const finishTurn = (t: any) => {
      t.streamingActive = false;
      t.loading = false;
      t.isThinking = false;
      t.turnStartedAt = null;
      t.activeTurnId = null;
    };

    const tabStore = getTabStore();
    const ownerTabId = ownerTabFor(targetTabId, targetSessionId);
    // A terminal for a session no tab owns (a closed tab) has no spinner to
    // clear; applying it to the active tab would stop an unrelated turn.
    if (tabStore.size() > 0 && !ownerTabId) return;
    const ownerRecord = ownerTabId ? tabStore.findById(ownerTabId) : tabStore.getActiveTab();
    const hostTerminalKey = hostTurnId != null
      ? `${ownerTabId ?? targetSessionId}#${hostTurnId}`
      : null;
    if (hostTerminalKey != null && processedHostTurnEnds.has(hostTerminalKey)) {
      return;
    }
    if (hostTurnId != null && ownerRecord) {
      const active = ownerRecord.activeTurnId ?? null;
      // Only a terminal that identifies the turn the tab is actually running
      // may clear it. An optimistic pending (0) accepts the first host
      // terminal; a positive id mismatch is a stale terminal for another turn.
      if (active != null && active !== 0 && active !== hostTurnId) {
        return;
      }
      if (active == null && !ownerRecord.streamingActive && !ownerRecord.loading) {
        return;
      }
    }

    const isBackground = Boolean(ownerTabId) && !tabStore.isActiveTab(ownerTabId);
    if (isBackground) {
      if (hostTerminalKey != null) {
        processedHostTurnEnds.add(hostTerminalKey);
        if (processedHostTurnEnds.size > 256) processedHostTurnEnds.clear();
      }
      sessionTurnStartTimes.delete(targetSessionId);
      tabStore.updateTab(ownerTabId, (t: any) => {
        finishTurn(t);
      });
      // The turn is over: drop the runtime of that tab. Keeping it would make
      // the tab restore `isStreaming=true` the next time it is activated,
      // leaving its spinner stuck forever.
      tabStore.clearStreamingRuntimeFor(targetSessionId);
      return;
    }

    if (isSessionTransitioning(targetSessionId)) {
      deferUntilTransitionComplete(targetSessionId, () => {
        window.onStreamEnd?.(payload, env);
      });
      return;
    }

    // Idempotency guard: dual-path delivery (primary via flush callback +
    // fallback via Alarm) may send onStreamEnd twice for the same turn.
    // Only the first arrival takes effect; the second is a no-op.
    //
    // After the first onStreamEnd processes, streamingTurnIdRef is cleared to -1
    // and isStreamingRef is set to false. The second arrival sees these cleared
    // refs and should bail out. We check both conditions:
    // 1. If the current turn ID was already processed (before refs were cleared)
    // 2. If streaming is already inactive (refs were already cleared by first call)
    const currentTurnId = streamingTurnIdRef.current;
    const handlingMode = getStreamEndHandlingMode(
      options.currentProviderRef.current,
      isStreamingRef.current,
      currentTurnId,
    );
    if (currentTurnId > 0 && window.__streamEndProcessedTurnId === currentTurnId) {
      return;
    }
    if (handlingMode === 'skip') {
      // No active stream to finalize (refs already cleared by a prior
      // onStreamEnd, OR the turn never streamed — a non-streaming turn or one
      // that failed before [STREAM_START]). Either way, still mark any dangling
      // tool_use as denied: on an errored/aborted turn the tool_result never
      // arrives, and without this the last tool card spins forever. Idempotent
      // (a no-op when everything is already resolved or already denied).
      if (hostTerminalKey != null) {
        processedHostTurnEnds.add(hostTerminalKey);
        if (processedHostTurnEnds.size > 256) processedHostTurnEnds.clear();
      }
      finalizeUnresolvedToolUses();
      return;
    }
    if (hostTerminalKey != null) {
      processedHostTurnEnds.add(hostTerminalKey);
      if (processedHostTurnEnds.size > 256) processedHostTurnEnds.clear();
    }

    clearStallWatchdog();
    const parsedSequence = parseSequence(sequence);
    // Only update minAcceptedUpdateSequence for valid positive sequences.
    // The fallback path sends sequence=-1 which means "no sequence info" —
    // it should not participate in sequence tracking.
    if (parsedSequence != null && parsedSequence >= 0) {
      advanceMinAcceptedSequence(targetSessionId, parsedSequence);
    }
    // Notify backend about stream completion for tab status indicator
    sendWindowCommand('tab.status.changed', { status: 'completed' });

    // A terminal error row (quota/auth) is the only content of some turns.
    // The pending rAF snapshot must be applied before it is canceled, or the
    // error never reaches the transcript and the quota notice cannot render.
    // Clear pending rAF callbacks — their content is already in streamingContentRef
    if (contentUpdateTimeoutRef.current != null) {
      cancelAnimationFrame(contentUpdateTimeoutRef.current);
      contentUpdateTimeoutRef.current = null;
    }
    if (thinkingUpdateTimeoutRef.current != null) {
      cancelAnimationFrame(thinkingUpdateTimeoutRef.current);
      thinkingUpdateTimeoutRef.current = null;
    }

    // Snapshot keys that need collapsing BEFORE they are cleared inside the updater.
    const keysToCollapse = new Set(autoExpandedThinkingKeysRef.current);

    // Snapshot turn start time BEFORE entering the updater
    const currentActiveSessionId = targetSessionId
      ?? tabStore.getActiveSessionId()
      ?? options.currentSessionIdRef?.current; // legacy-allow: a window with no tab strip has only the view's session
    window.__turnStartedAt = undefined;
    if (currentActiveSessionId) {
      sessionTurnStartTimes.delete(currentActiveSessionId);
    }
    // Snapshot stream-end time and derived values BEFORE the updater to keep it pure.
    // Date.now() / new Date() inside an updater are impure: React StrictMode double-invokes
    // updaters and would produce two different timestamps for the same stream end.
    // Snapshot streaming state BEFORE clearing refs - used for post-stream merge guard
    const endedStreamingTurnId = streamingTurnIdRef.current;

    // Initialize denied tool ids set if not exists
    if (!window.__deniedToolIds) {
      window.__deniedToolIds = new Set<string>();
    }
    // FIX: Clear streaming refs BEFORE setMessages updater to prevent race conditions.
    //
    // Trade-off analysis:
    // - Original approach: refs cleared inside updater, leverages React batching to ensure
    //   clearing and state update happen together. But this caused timing issues when
    //   deferred operations (rAF, timeout) executed after the updater but before refs were
    //   actually cleared, allowing them to modify the streaming message incorrectly.
    // - New approach: refs cleared outside updater, uses snapshot values inside updater.
    //   This prevents race conditions where deferred updateMessages sees isStreamingRef=false
    //   but streamingMessageIndexRef still points to the old message.
    // - Benefit: More robust handling of async callback ordering, especially important
    //   when JCEF async chains can reorder callbacks unpredictably.
    // - Risk: Minimal, since snapshot values are used inside updater and refs are cleared
    //   synchronously before the updater is scheduled.
    //
    // Streaming state refs (isStreaming flag)
    isStreamingRef.current = false;
    useBackendStreamingRenderRef.current = false;

    // Index refs (message position tracking)
    streamingMessageIndexRef.current = -1;
    streamingTurnIdRef.current = -1;

    // Content buffer refs
    streamingContentRef.current = '';
    streamingThinkingRef.current = '';
    autoExpandedThinkingKeysRef.current.clear();

    // Drop the archived runtime for this session too. The refs above only cover
    // the *live* copy; if this tab was activated after being archived, a stale
    // snapshot would reinstate `isStreaming=true` on the next switch.
    getTabStore().clearStreamingRuntimeFor(targetSessionId);

    // Mark that streaming just ended - used by mergeConsecutiveAssistantMessages to
    // distinguish recently-ended streaming messages from true history messages.
    window.__lastStreamEndedTurnId = endedStreamingTurnId;
    window.__lastStreamEndedAt = Date.now();

    const activeTab = getTabStore().getActiveTab();
    const recordDoc = activeTab.recordDoc;

    // Interrupted tools are read from the settled record document, so a card
    // whose tool_use never received a result stops spinning instead of
    // outliving the turn. The denied set is idempotent.
    try {
      const interruptedIds = collectUnresolvedToolUseIds(
        recordDoc?.hasOpened ? messagesFromRecordDoc(recordDoc) : activeTab.transcript.getSnapshot(),
      );
      const deniedToolIds = window.__deniedToolIds!;
      for (const id of interruptedIds) deniedToolIds.add(id);
    } catch (error) {
      console.error('[Frontend] Failed to collect interrupted tool ids:', error);
    }

    // Collapse auto-expanded thinking blocks using the pre-clear snapshot
    if (setExpandedThinking && keysToCollapse.size > 0) {
      setExpandedThinking((prev) => {
        const next = { ...prev };
        keysToCollapse.forEach((key) => {
          next[key] = false;
        });
        return next;
      });
    }

    // React state (not ref) — React batches this with setMessages automatically
    setStreamingActive(false);

    // FIX: onStreamEnd is the authoritative signal that streaming has ended.
    // Reset loading state here to prevent race conditions where showLoading("false")
    // arrives before onStreamEnd and gets ignored by the isStreamingRef guard,
    // while the flush callback's showLoading("false") may be delayed or lost
    // (e.g., due to slow message serialization or multi-hop async chains).
    setLoading(false);
    setLoadingStartTime(null);
    setIsThinking(false);

    // Mark this turn as processed — idempotency guard for dual-path delivery
    window.__streamEndProcessedTurnId = endedStreamingTurnId;
    window.__pendingLiveDraftJson = null;

    // Clear the explicit host turn state on the owning tab. The function's
    // setters above update React projections; this direct tab write also records
    // activeTurnId=null so an old/settled turn can never stay busy.
    tabStore.updateActiveTab((t: any) => ({
      ...t,
      streamingActive: false,
      loading: false,
      isThinking: false,
      turnStartedAt: null,
      activeTurnId: null,
    }));
  };

  // Permission denied callback — kept as a no-op for backward compatibility.
  //
  // The backend (OpencodeBuddyChatWindow.interruptDueToPermissionDenial) always calls
  // onStreamEnd() immediately after this in the same EDT invokeLater block.
  // The merged onStreamEnd updater performs the interrupted-tool scan against
  // the authoritative finalized state, which supersedes anything this handler
  // could do against pre-finalize state. Running a second setMessages here
  // would only produce a wasted re-render (React 18 batches the two calls, and
  // onStreamEnd is the last writer). See Issue #1315 investigation for details.
  const onPermissionDenied = () => {};

  // Block reset callback — clears streaming content refs when a new assistant
  // message starts within an ongoing stream (e.g., after tool_use loop iteration).
  // This prevents cross-turn content merging where new thinking/text deltas
  // would append to previous turn's buffered content.
  const onBlockReset = (_payload?: HostEventPayload, env?: HostEventEnvelope) => {
    const targetSessionId = env?.sessionId ?? null;
    const tabStore = getTabStore();
    const ownerTabId = ownerTabFor(null, targetSessionId);
    const isBackground = Boolean(ownerTabId) && !tabStore.isActiveTab(ownerTabId);
    if (isBackground) {
      return;
    }
    if (!isStreamingRef.current) {
      // Stream not active, ignore (could be stale signal after stream ended)
      return;
    }
    // NOTE: content/thinking buffers are intentionally NOT cleared here.
    // The Java layer keeps ONE assistant message for the whole turn (including
    // every tool_use loop iteration), appending each turn's text/thinking as
    // additional raw blocks. Clearing the buffers on BLOCK_RESET would discard
    // the prefix carried by earlier turns and break sync*BlocksWithContent's
    // prefix reconciliation: a multi-block turn would drop new deltas (prefix
    // no longer matches) and a single-block turn would overwrite the prior
    // turn's block with the new turn's content. Keep the cumulative buffer; the
    // sync functions' trailing-block guard routes each turn's content into its
    // own block once the backend snapshot delivers it.
    // Intentionally NOT resetting streamingMessageIndexRef either: the assistant
    // message is shared across turns, so the index already points at it.
    // Reset throttle timeouts to ensure clean state for new deltas
    if (contentUpdateTimeoutRef.current != null) {
      cancelAnimationFrame(contentUpdateTimeoutRef.current);
      contentUpdateTimeoutRef.current = null;
    }
    if (thinkingUpdateTimeoutRef.current != null) {
      cancelAnimationFrame(thinkingUpdateTimeoutRef.current);
      thinkingUpdateTimeoutRef.current = null;
    }
    // Reset last update timestamps to prevent throttle delays
    lastContentUpdateRef.current = 0;
    lastThinkingUpdateRef.current = 0;
    // Clear auto-expanded thinking keys for the new turn
    autoExpandedThinkingKeysRef.current.clear();
  };

  const onStreamingHeartbeat = (_payload?: HostEventPayload, env?: HostEventEnvelope) => {
    const targetSessionId = env?.sessionId ?? null;
    const tabStore = getTabStore();
    const ownerTabId = ownerTabFor(null, targetSessionId);
    const isBackground = Boolean(ownerTabId) && !tabStore.isActiveTab(ownerTabId);
    if (isBackground) {
      return;
    }
    window.__lastStreamActivityAt = Date.now();
  };

  // The one terminal path is `turn.ended` (onStreamEnd above), carrying the
  // host turn id in its envelope. There is no second `turn.settled` terminal.
  // The semantic catalog is the routing table.
  registerHostEvents({
    'message.block.reset': onBlockReset,
    'content.delta': onContentDelta,
    'turn.ended': onStreamEnd,
    'turn.started': onStreamStart,
    'thinking.delta': onThinkingDelta,
    'turn.heartbeat': onStreamingHeartbeat,
    'permission.denied': onPermissionDenied,
  });
}
