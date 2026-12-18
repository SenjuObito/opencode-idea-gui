/**
 * turnEnd.test.ts
 *
 * `turn.ended` is the single authoritative per-tab turn terminal. These tests
 * pin down the properties the old dual-path terminal lacked:
 *
 * 1. it is addressed to the owning tab/session (not "the active tab");
 * 2. it is idempotent on (tabId, hostTurnId), and a stale turn id never clears
 *    the newer turn running on that tab;
 * 3. an explicit optimistic pending turn (activeTurnId === 0) hands off to the
 *    host turn id from `turn.started`, then settles on `turn.ended`.
 */

import { describe, it, expect, beforeEach, vi } from 'vitest';
import { registerStreamingCallbacks } from './streamingCallbacks';
import type { UseWindowCallbacksOptions } from '../../useWindowCallbacks';
import type { ClaudeMessage } from '../../../types';
import { hostEventHandler } from '../../../utils/hostEventRegistry';
import { sessionEvent } from '../../../utils/testEvents';
import { getTabStore } from '../../../store/tabStore';
import { seedTabStore } from '../../../test/seedTabStore';

type Ref<T> = { current: T };
const ref = <T,>(value: T): Ref<T> => ({ current: value });

function turnEvent(
  sessionId: string | null | undefined,
  tabId: string | null | undefined,
  turnId: number | undefined,
  fields: Record<string, unknown> = {},
) {
  const [payload, env] = sessionEvent(sessionId, fields, tabId);
  if (turnId !== undefined) env.turnId = turnId;
  return [payload, env] as [typeof payload, typeof env];
}

function createHarness() {
  let messages: ClaudeMessage[] = [];

  const setStreamingActive = vi.fn();
  const setLoading = vi.fn();
  const setLoadingStartTime = vi.fn();
  const setIsThinking = vi.fn();

  const options = {
    streamingContentRef: ref(''),
    streamingThinkingRef: ref(''),
    isStreamingRef: ref(true),
    useBackendStreamingRenderRef: ref(false),
    autoExpandedThinkingKeysRef: ref(new Set<string>()),
    streamingMessageIndexRef: ref(-1),
    streamingTurnIdRef: ref(1),
    turnIdCounterRef: ref(1),
    lastContentUpdateRef: ref(0),
    contentUpdateTimeoutRef: ref<number | null>(null),
    lastThinkingUpdateRef: ref(0),
    thinkingUpdateTimeoutRef: ref<number | null>(null),
    currentProviderRef: ref('claude'),
    setMessages: (updater: ClaudeMessage[] | ((prev: ClaudeMessage[]) => ClaudeMessage[])) => {
      messages = typeof updater === 'function' ? updater(messages) : updater;
    },
    setStreamingActive,
    setLoading,
    setLoadingStartTime,
    setIsThinking,
    setExpandedThinking: () => {},
    getOrCreateStreamingAssistantIndex: () => -1,
    patchAssistantForStreaming: (message: ClaudeMessage) => message,
  } as unknown as UseWindowCallbacksOptions;

  registerStreamingCallbacks(options);
  return {
    options,
    setStreamingActive,
    setLoading,
    setLoadingStartTime,
    setIsThinking,
    getMessages: () => messages,
  };
}

function markActiveTurn(tabId: string, activeTurnId: number | null, streamingActive = true) {
  getTabStore().updateTab(tabId, (tab) => ({
    ...tab,
    activeTurnId,
    streamingActive,
    loading: streamingActive,
    isThinking: false,
    turnStartedAt: streamingActive ? Date.now() : null,
  }));
}

describe('onStreamEnd (turn.ended) — tab-scoped, idempotent terminal', () => {
  beforeEach(() => {
    seedTabStore([{ id: 'tab-a', sessionId: 'ses_a' }], 'tab-a');
    window.__deniedToolIds = undefined;
    window.__streamEndProcessedTurnId = undefined;
    window.__lastStreamEndedTurnId = undefined;
    window.__lastStreamEndedAt = undefined;
  });

  it('clears the active turn state and projections for a matching host turn', () => {
    const h = createHarness();
    markActiveTurn('tab-a', 7);
    getTabStore().updateTab('tab-a', (tab) => ({ ...tab, isThinking: true }));

    hostEventHandler('turn.ended')!(...turnEvent('ses_a', 'tab-a', 7, { reason: 'idle' }));

    const tab = getTabStore().findById('tab-a');
    expect(tab?.activeTurnId).toBeNull();
    expect(tab?.streamingActive).toBe(false);
    expect(tab?.loading).toBe(false);
    expect(tab?.isThinking).toBe(false);
    expect(tab?.turnStartedAt).toBeNull();
    expect(h.setStreamingActive).toHaveBeenCalledWith(false);
    expect(h.setLoading).toHaveBeenCalledWith(false);
    expect(h.setLoadingStartTime).toHaveBeenCalledWith(null);
    expect(h.setIsThinking).toHaveBeenCalledWith(false);
  });

  it('is dropped when it carries no session identity', () => {
    const h = createHarness();
    markActiveTurn('tab-a', 7);

    hostEventHandler('turn.ended')!(...turnEvent(null, null, 7));

    expect(h.setLoading).not.toHaveBeenCalled();
    expect(getTabStore().findById('tab-a')?.activeTurnId).toBe(7);
  });

  it('ignores a repeat of the same (tabId, turnId)', () => {
    const h = createHarness();
    markActiveTurn('tab-a', 7);

    hostEventHandler('turn.ended')!(...turnEvent('ses_a', 'tab-a', 7));
    hostEventHandler('turn.ended')!(...turnEvent('ses_a', 'tab-a', 7));

    expect(h.setLoading).toHaveBeenCalledTimes(1);
  });

  it('accepts a later turn of the same tab', () => {
    const h = createHarness();
    markActiveTurn('tab-a', 7);

    hostEventHandler('turn.ended')!(...turnEvent('ses_a', 'tab-a', 7));
    hostEventHandler('turn.started')!(...turnEvent('ses_a', 'tab-a', 8));
    expect(getTabStore().findById('tab-a')?.activeTurnId).toBe(8);

    hostEventHandler('turn.ended')!(...turnEvent('ses_a', 'tab-a', 8));

    expect(getTabStore().findById('tab-a')?.activeTurnId).toBeNull();
    expect(h.setLoading).toHaveBeenCalledTimes(2);
  });

  it('hands an optimistic pending turn (0) off to turn.started and then settles it', () => {
    const h = createHarness();
    markActiveTurn('tab-a', 0);

    hostEventHandler('turn.started')!(...turnEvent('ses_a', 'tab-a', 11));
    expect(getTabStore().findById('tab-a')?.activeTurnId).toBe(11);

    hostEventHandler('turn.ended')!(...turnEvent('ses_a', 'tab-a', 11));
    expect(getTabStore().findById('tab-a')?.activeTurnId).toBeNull();
    expect(h.setLoading).toHaveBeenCalledTimes(1);
  });

  it('lets the first host terminal settle an optimistic pending turn', () => {
    const h = createHarness();
    markActiveTurn('tab-a', 0);

    hostEventHandler('turn.ended')!(...turnEvent('ses_a', 'tab-a', 12));

    expect(getTabStore().findById('tab-a')?.activeTurnId).toBeNull();
    expect(h.setLoading).toHaveBeenCalledWith(false);
  });

  it('does not let a stale turn id clear the newer turn', () => {
    const h = createHarness();
    markActiveTurn('tab-a', 8);

    hostEventHandler('turn.ended')!(...turnEvent('ses_a', 'tab-a', 7));

    const tab = getTabStore().findById('tab-a');
    expect(tab?.activeTurnId).toBe(8);
    expect(tab?.streamingActive).toBe(true);
    expect(tab?.loading).toBe(true);
    expect(h.setLoading).not.toHaveBeenCalled();

    // The late repeat of 7 after turn 8 has started also leaves 8 alone.
    hostEventHandler('turn.ended')!(...turnEvent('ses_a', 'tab-a', 8));
    hostEventHandler('turn.started')!(...turnEvent('ses_a', 'tab-a', 9));
    hostEventHandler('turn.ended')!(...turnEvent('ses_a', 'tab-a', 8));
    expect(getTabStore().findById('tab-a')?.activeTurnId).toBe(9);
  });

  it('does not confuse two sessions that use the same turnId', () => {
    seedTabStore([
      { id: 'tab-a', sessionId: 'ses_a' },
      { id: 'tab-b', sessionId: 'ses_b' },
    ], 'tab-a');
    const h = createHarness();
    markActiveTurn('tab-a', 7);
    markActiveTurn('tab-b', 7);

    hostEventHandler('turn.ended')!(...turnEvent('ses_a', 'tab-a', 7));
    hostEventHandler('turn.ended')!(...turnEvent('ses_b', 'tab-b', 7));

    expect(getTabStore().findById('tab-a')?.activeTurnId).toBeNull();
    expect(getTabStore().findById('tab-b')?.activeTurnId).toBeNull();
    expect(h.setLoading).toHaveBeenCalledTimes(1);
  });

  it('routes to a background tab when that session is not the active one', () => {
    const h = createHarness();
    seedTabStore([
      { id: 'tab-a', sessionId: 'ses_a' },
      { id: 'tab-bg', sessionId: 'ses_bg' },
    ], 'tab-a');
    markActiveTurn('tab-a', 7);
    markActiveTurn('tab-bg', 3);

    hostEventHandler('turn.ended')!(...turnEvent('ses_bg', 'tab-bg', 3));

    const background = getTabStore().findById('tab-bg');
    expect(background?.activeTurnId).toBeNull();
    expect(background?.streamingActive).toBe(false);
    expect(background?.loading).toBe(false);
    // And the active session's own state must be left alone.
    expect(getTabStore().findById('tab-a')?.activeTurnId).toBe(7);
    expect(h.setLoading).not.toHaveBeenCalled();
  });

  it('survives a payload that is not JSON — identity is what matters', () => {
    const h = createHarness();
    markActiveTurn('tab-a', 7);

    expect(() => hostEventHandler('turn.ended')!(...sessionEvent('ses_a', { value: 'not-json' }))).not.toThrow();
    expect(h.setLoading).toHaveBeenCalledWith(false);
    expect(getTabStore().findById('tab-a')?.activeTurnId).toBeNull();
  });
});
