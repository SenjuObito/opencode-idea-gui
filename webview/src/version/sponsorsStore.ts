/**
 * Shared module-level store for sponsors data in opencode-idea-gui.
 *
 * Online-first: waits for GitHub SPONSORS.md from the Java host
 * (`get_sponsors` -> `sponsors.received` / `onSponsorsReceived`) so stale
 * bundled names never flash before fresh data arrives. On failure or 5s
 * timeout, silently falls back to build-time `SPONSORS_DATA`.
 */
import { useSyncExternalStore } from 'react';
import { cardDebugLog, sendBridgeEvent } from '../utils/bridge';
import { registerHostEvents } from '../utils/hostEventRegistry';
import { SPONSORS_DATA, type SponsorEntry } from './sponsors';

export type SponsorsSource = 'idle' | 'fallback' | 'remote';

export interface SponsorsState {
  sponsors: SponsorEntry[];
  loading: boolean;
  source: SponsorsSource;
}

const CACHE_TTL_MS = 5 * 60 * 1000;
const REQUEST_TIMEOUT_MS = 5_000;

let state: SponsorsState = {
  sponsors: [],
  loading: false,
  source: 'idle',
};
let lastSuccessAt = 0;
let bridgeInstalled = false;
let requestTimer: ReturnType<typeof setTimeout> | null = null;
const listeners = new Set<() => void>();

function clearRequestTimer(): void {
  if (requestTimer !== null) {
    clearTimeout(requestTimer);
    requestTimer = null;
  }
}

function emit(): void {
  listeners.forEach((listener) => {
    try {
      listener();
    } catch {
      // Keep notifying remaining subscribers.
    }
  });
}

function isValidSponsorEntry(item: unknown): item is SponsorEntry {
  if (!item || typeof item !== 'object') return false;
  const candidate = item as Record<string, unknown>;
  return (
    typeof candidate.id === 'string'
    && typeof candidate.order === 'number'
    && typeof candidate.name === 'string'
    && typeof candidate.amount === 'number'
    && typeof candidate.amountLabel === 'string'
    && (candidate.date === null || typeof candidate.date === 'string')
  );
}

function applyFallback(reason: string): void {
  clearRequestTimer();
  cardDebugLog('[sponsorsStore] silently falling back to bundled SPONSORS_DATA:', reason);
  state = {
    sponsors: SPONSORS_DATA,
    loading: false,
    source: 'fallback',
  };
  emit();
}

export function handleSponsorsReceived(payload: unknown): void {
  clearRequestTimer();

  let raw: unknown = payload;
  if (raw && typeof raw === 'object' && 'data' in raw) {
    raw = (raw as { data?: unknown }).data;
  }
  let parsed: { ok?: boolean; sponsors?: unknown; error?: string } | null = null;
  if (typeof raw === 'string') {
    try {
      parsed = JSON.parse(raw) as { ok?: boolean; sponsors?: unknown; error?: string };
    } catch {
      parsed = null;
    }
  } else if (raw && typeof raw === 'object') {
    parsed = raw as { ok?: boolean; sponsors?: unknown; error?: string };
  }

  if (!parsed || parsed.ok !== true || !Array.isArray(parsed.sponsors)) {
    if (state.source === 'fallback' && !state.loading) {
      cardDebugLog('[sponsorsStore] late host error ignored while showing fallback:', parsed?.error);
      return;
    }
    applyFallback(parsed?.error || 'invalid payload');
    return;
  }

  const valid = parsed.sponsors.filter(isValidSponsorEntry);
  if (valid.length === 0) {
    applyFallback('empty remote list');
    return;
  }

  lastSuccessAt = Date.now();
  state = {
    sponsors: valid,
    loading: false,
    source: 'remote',
  };
  emit();
}

function ensureBridgeCallback(): void {
  if (bridgeInstalled || typeof window === 'undefined') return;
  bridgeInstalled = true;
  registerHostEvents({ 'sponsors.received': handleSponsorsReceived });
  (window as unknown as { onSponsorsReceived?: (json: string) => void })
    .onSponsorsReceived = handleSponsorsReceived;
}

export function requestSponsors(force = false): void {
  ensureBridgeCallback();
  if (state.loading) return;
  if (!force && state.source === 'remote' && Date.now() - lastSuccessAt < CACHE_TTL_MS) {
    return;
  }
  if (typeof window === 'undefined' || !window.sendToJava) {
    applyFallback('host bridge unavailable');
    return;
  }
  state = {
    ...state,
    loading: true,
  };
  emit();
  clearRequestTimer();
  requestTimer = setTimeout(() => {
    requestTimer = null;
    if (state.loading) {
      applyFallback('timed out loading online SPONSORS.md');
    }
  }, REQUEST_TIMEOUT_MS);
  sendBridgeEvent('get_sponsors');
}

export function getSponsorsSnapshot(): SponsorsState {
  return state;
}

export function subscribeSponsors(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

export function useSponsors(): SponsorsState {
  return useSyncExternalStore(subscribeSponsors, getSponsorsSnapshot);
}

ensureBridgeCallback();
