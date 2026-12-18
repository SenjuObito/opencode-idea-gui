import { act, renderHook } from '@testing-library/react';
import { beforeEach, describe, expect, it } from 'vitest';
import { MessagesProvider, useMessages, DEFAULT_STATUS } from './MessagesContext';
import { getTabStore, resetTabStore } from '../store/tabStore';
import { TabTranscript } from '../store/tabTranscript';
import { TranscriptDoc } from '../store/transcriptDoc';
import type { SessionTabData } from '../components/ChatHeader/types';
import type { ReactNode } from 'react';

const wrapper = ({ children }: { children: ReactNode }) => (
  <MessagesProvider>{children}</MessagesProvider>
);

describe('MessagesContext', () => {
  beforeEach(() => {
    resetTabStore();
  });

  it('throws when useMessages is used outside MessagesProvider', () => {
    expect(() => renderHook(() => useMessages())).toThrow(/MessagesProvider/);
  });

  it('exposes default values inside the provider', () => {
    const { result } = renderHook(() => useMessages(), { wrapper });
    expect(result.current.messages).toEqual([]);
    expect(result.current.subagentHistories).toEqual({});
    expect(result.current.status).toBe(DEFAULT_STATUS);
    expect(result.current.loading).toBe(false);
    expect(result.current.loadingStartTime).toBeNull();
    expect(result.current.isThinking).toBe(false);
    expect(result.current.streamingActive).toBe(false);
    expect(result.current.turnActive).toBe(false);
  });

  it('reads the active tab record document, not the legacy transcript', () => {
    const doc = new TranscriptDoc();
    doc.applyOpen({
      revision: 1,
      loadedFrom: 0,
      hasEarlier: false,
      records: [{
        id: 'u1',
        role: 'user',
        createdAt: Date.parse('2026-05-07T00:00:00.000Z'),
        parts: [{ id: 'p1', type: 'text', text: 'hello' }],
      }],
    });
    const store = getTabStore();
    store.setTabs([{
      id: 'tab-1',
      sessionId: null,
      title: 'tab-1',
      transcript: new TabTranscript(),
      recordDoc: doc,
    }]);
    store.setActiveTabId('tab-1');

    const { result } = renderHook(() => useMessages(), { wrapper });
    expect(result.current.messages).toHaveLength(1);
    expect(result.current.messages[0].id).toBe('u1');
    expect(result.current.messages[0].content).toBe('hello');
  });

  it('updates loading / streaming / thinking flags independently', () => {
    const { result } = renderHook(() => useMessages(), { wrapper });
    act(() => {
      result.current.setLoading(true);
      result.current.setStreamingActive(true);
      result.current.setIsThinking(true);
      result.current.setLoadingStartTime(123);
      result.current.setStatus('working');
    });
    expect(result.current.loading).toBe(true);
    expect(result.current.streamingActive).toBe(true);
    expect(result.current.isThinking).toBe(true);
    expect(result.current.loadingStartTime).toBe(123);
    expect(result.current.status).toBe('working');
  });

  it('derives turnActive only from the explicit activeTurnId, not loading/streamingActive', () => {
    const { result } = renderHook(() => useMessages(), { wrapper });
    const store = getTabStore();

    act(() => {
      result.current.setLoading(true);
      result.current.setStreamingActive(true);
    });
    expect(result.current.turnActive).toBe(false);

    act(() => {
      store.updateActiveTab((tab) => ({ ...tab, activeTurnId: 0 }));
    });
    expect(result.current.turnActive).toBe(true);

    act(() => {
      result.current.setLoading(false);
      result.current.setStreamingActive(false);
    });
    expect(result.current.turnActive).toBe(true);

    act(() => {
      store.updateActiveTab((tab) => ({ ...tab, activeTurnId: null }));
    });
    expect(result.current.turnActive).toBe(false);
  });

  it('reads turn state from the active tab and follows a tab switch', () => {
    const tab = (id: string, turn: Partial<SessionTabData>): SessionTabData => ({
      id,
      sessionId: null,
      title: id,
      transcript: new TabTranscript(),
      ...turn,
    });
    const store = getTabStore();
    store.setTabs([
      tab('tab-1', { loading: true, streamingActive: true, activeTurnId: 1 }),
      tab('tab-2', { loading: false, streamingActive: false, activeTurnId: 0 }),
    ]);
    store.setActiveTabId('tab-1');

    const { result } = renderHook(() => useMessages(), { wrapper });
    expect(result.current.loading).toBe(true);
    expect(result.current.streamingActive).toBe(true);
    expect(result.current.turnActive).toBe(true);

    act(() => {
      store.setActiveTabId('tab-2');
    });
    expect(result.current.loading).toBe(false);
    expect(result.current.streamingActive).toBe(false);
    expect(result.current.turnActive).toBe(true);

    act(() => {
      store.updateActiveTab((t) => ({ ...t, activeTurnId: null }));
    });
    expect(result.current.turnActive).toBe(false);
    expect(store.findById('tab-1')?.activeTurnId).toBe(1);
  });

  it('updates subagentHistories with functional setter', () => {
    const { result } = renderHook(() => useMessages(), { wrapper });
    act(() => {
      result.current.setSubagentHistories((prev) => ({
        ...prev,
        'tool-1': { messages: [] } as never,
      }));
    });
    expect(result.current.subagentHistories['tool-1']).toBeDefined();
  });

  it('returns stable setter references across renders', () => {
    const { result, rerender } = renderHook(() => useMessages(), { wrapper });
    const firstSetters = {
      setMessages: result.current.setMessages,
      setLoading: result.current.setLoading,
      setStreamingActive: result.current.setStreamingActive,
    };
    rerender();
    expect(result.current.setMessages).toBe(firstSetters.setMessages);
    expect(result.current.setLoading).toBe(firstSetters.setLoading);
    expect(result.current.setStreamingActive).toBe(firstSetters.setStreamingActive);
  });

  it('shows no messages before the record document opens', () => {
    const store = getTabStore();
    store.setTabs([{
      id: 'tab-1',
      sessionId: null,
      title: 'tab-1',
      transcript: new TabTranscript(),
    }]);
    store.setActiveTabId('tab-1');

    const { result } = renderHook(() => useMessages(), { wrapper });
    expect(result.current.messages).toEqual([]);
  });

  it('follows a tab switch to the other tab document', () => {
    const doc = (id: string, text: string): TranscriptDoc => {
      const next = new TranscriptDoc();
      next.applyOpen({
        revision: 1,
        loadedFrom: 0,
        hasEarlier: false,
        records: [{
          id,
          role: 'user',
          createdAt: Date.parse('2026-05-07T00:00:00.000Z'),
          parts: [{ id: 'p1', type: 'text', text }],
        }],
      });
      return next;
    };
    const store = getTabStore();
    store.setTabs([
      { id: 'tab-1', sessionId: null, title: 'tab-1', transcript: new TabTranscript(), recordDoc: doc('u1', 'one') },
      { id: 'tab-2', sessionId: null, title: 'tab-2', transcript: new TabTranscript(), recordDoc: doc('u2', 'two') },
    ]);
    store.setActiveTabId('tab-1');

    const { result } = renderHook(() => useMessages(), { wrapper });
    expect(result.current.messages.map((message) => message.id)).toEqual(['u1']);

    act(() => {
      store.setActiveTabId('tab-2');
    });
    expect(result.current.messages.map((message) => message.id)).toEqual(['u2']);
  });
});
