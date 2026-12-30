import { useCallback, useEffect, useRef } from 'react';
import type { SessionTabData } from '../../components/ChatHeader/types';
import { createTabId, getTabStore } from '../../store/tabStore';
import { TabTranscript } from '../../store/tabTranscript';
import type { TabDraftStore } from '../../store/tabDraftStore';
import type { TabStatusStore } from '../../store/tabStatusStore';
import { statusSnapshotOf } from '../../store/tabStatusStore';
import type { PermissionMode, ReasoningEffort } from '../../components/ChatInputBox/types';
import { resolveSessionModel } from '../../components/ChatInputBox/modelSelectUtils';
import { sendSessionCommand, sendHostCommand, sendTabCommand, cardDebugLog } from '../../utils/bridge';
import { resolveDefaultMode } from '../../components/ChatInputBox/providers/agentProvider';
import { observeHostEpoch, resetHostDispatcherEpochs } from '../../utils/hostDispatcher';
import { hostEventHandler, registerHostEvents, unregisterHostEvents } from '../../utils/hostEventRegistry';
import { endTransition, transitionTargetFor } from '../windowCallbacks/tabTransition';
import { ensureTranscript } from '../../store/transcriptSync';
import type { UseSessionTabsOptions } from './types';
import type { useTabBarState } from './useTabBarState';

export interface UseTabSessionBinderOptions extends Pick<
  UseSessionTabsOptions,
  | 'currentProvider'
  | 'availableModels'
  | 'defaultAutoOpenFileEnabled'
  | 't'
  | 'setCurrentSessionId'
  | 'setCustomSessionTitle'
  | 'mutateTranscript'
  | 'restoreScrollState'
  | 'captureScrollState'
  | 'setLoading'
  | 'setStreamingActive'
  | 'setIsThinking'
  | 'setStatus'
  | 'setRevertBoundaryId'
  | 'setTaskEvents'
  | 'setSseTodos'
  | 'subagentHistories'
  | 'setSubagentHistories'
  | 'setFilteredFileChanges'
  | 'setSelectedModel'
  | 'setPermissionMode'
  | 'setReasoningEffort'
  | 'setContextInfo'
  | 'setLoadingStartTime'
  | 'setUsagePercentage'
  | 'setUsageUsedTokens'
  | 'setUsageMaxTokens'
  | 'setCurrentView'
  | 'chatInputRef'
  | 'loadHistorySession'
  | 'deleteTabRuntime'
  | 'setTabRuntimeStreaming'
  | 'currentSessionIdRef'
  | 'messages'
  | 'currentSessionId'
  | 'sessionTitle'
  | 'loading'
  | 'streamingActive'
  | 'isThinking'
  | 'status'
  | 'revertBoundaryId'
  | 'taskEvents'
  | 'sseTodos'
  | 'filteredFileChanges'
  | 'permissionMode'
  | 'selectedModel'
  | 'reasoningEffort'
  | 'contextInfo'
  | 'loadingStartTime'
  | 'usagePercentage'
  | 'usageUsedTokens'
  | 'usageMaxTokens'
> {
  tabBar: ReturnType<typeof useTabBarState>;
  draftStore: TabDraftStore;
  statusStore: TabStatusStore;
}

export function useTabSessionBinder(options: UseTabSessionBinderOptions) {
  const {
    currentProvider,
    availableModels,
    defaultAutoOpenFileEnabled,
    t,
    setCurrentSessionId,
    setCustomSessionTitle,
    mutateTranscript,
    restoreScrollState,
    captureScrollState,
    setLoading,
    setStreamingActive,
    setIsThinking,
    setStatus,
    setRevertBoundaryId,
    setTaskEvents,
    setSseTodos,
    setSubagentHistories,
    setFilteredFileChanges,
    setSelectedModel,
    setPermissionMode,
    setReasoningEffort,
    setContextInfo,
    setLoadingStartTime,
    setUsagePercentage,
    setUsageUsedTokens,
    setUsageMaxTokens,
    setCurrentView,
    chatInputRef,
    loadHistorySession,
    deleteTabRuntime,
    setTabRuntimeStreaming,
    currentSessionIdRef,
    messages,
    currentSessionId,
    sessionTitle,
    revertBoundaryId,
    taskEvents,
    filteredFileChanges,
    permissionMode,
    selectedModel,
    reasoningEffort,
    contextInfo,
    usagePercentage,
    usageUsedTokens,
    usageMaxTokens,
    tabBar,
    draftStore,
    statusStore,
  } = options;

  const {
    tabsRef,
    activeTabIdRef,
    setTabs,
    setActiveTabId,
  } = tabBar;

  const historyLoadingTimeoutRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  useEffect(() => {
    return () => {
      if (historyLoadingTimeoutRef.current) {
        clearTimeout(historyLoadingTimeoutRef.current);
      }
    };
  }, []);

  const runtimeStateRef = useRef({
    messages,
    currentSessionId,
    sessionTitle,
    revertBoundaryId,
    taskEvents,
    filteredFileChanges,
    permissionMode,
    selectedModel,
    reasoningEffort,
    contextInfo,
    usagePercentage,
    usageUsedTokens,
    usageMaxTokens,
  });

  useEffect(() => {
    runtimeStateRef.current = {
      messages,
      currentSessionId,
      sessionTitle,
      revertBoundaryId,
      taskEvents,
      filteredFileChanges,
      permissionMode,
      selectedModel,
      reasoningEffort,
      contextInfo,
      usagePercentage,
      usageUsedTokens,
      usageMaxTokens,
    };
  }, [
    messages,
    currentSessionId,
    sessionTitle,
    revertBoundaryId,
    taskEvents,
    filteredFileChanges,
    permissionMode,
    selectedModel,
    reasoningEffort,
    contextInfo,
    usagePercentage,
    usageUsedTokens,
    usageMaxTokens,
  ]);

  const syncHostActiveTabTo = useCallback((tabId: string | null | undefined) => {
    if (!tabId) return;
    sendTabCommand(tabId, 'tab.activate');
  }, []);

  const syncPermissionModeTo = useCallback(
    (sessionId: string | null | undefined, mode: string) => {
      if (!sessionId) return;
      sendSessionCommand('settings.mode', sessionId, { mode });
    },
    [],
  );

  useEffect(() => {
    const resync = (json: string) => {
      let payload: {
        type?: string;
        activeTabId?: string;
        tabs?: Array<{
          tabId?: string;
          sessionId?: string | null;
          title?: string;
          streaming?: boolean;
          loading?: boolean;
          activeTurnId?: number | null;
          epoch?: number;
          autoOpenFileEnabled?: boolean;
        }>;
      };
      try {
        payload = JSON.parse(json) as typeof payload;
      } catch (error) {
        cardDebugLog('[SessionTabs] onTabResync: invalid payload', error);
        return;
      }
      const incoming = (payload?.tabs ?? []).filter(
        (entry): entry is NonNullable<typeof entry> =>
          !!entry && typeof entry.tabId === 'string' && entry.tabId.length > 0,
      );
      if (incoming.length === 0) return;

      resetHostDispatcherEpochs();
      for (const entry of incoming) {
        if (typeof entry.epoch === 'number') {
          observeHostEpoch(entry.tabId!, entry.epoch);
        }
      }

      const previousById = new Map(tabsRef.current.map((tab) => [tab.id, tab]));
      const nextTabs: SessionTabData[] = incoming.map((entry) => {
        const previous = previousById.get(entry.tabId!);
        const sessionId = typeof entry.sessionId === 'string' && entry.sessionId
          ? entry.sessionId
          : (previous?.sessionId ?? null);
        const title = entry.title || previous?.title
          || t('common.newSession', { defaultValue: '新会话' });
        const streamingActive = typeof entry.streaming === 'boolean'
          ? entry.streaming
          : (previous?.streamingActive ?? false);
        const loading = typeof entry.loading === 'boolean'
          ? entry.loading
          : (previous?.loading ?? false);
        const activeTurnId = typeof entry.activeTurnId === 'number'
          && Number.isSafeInteger(entry.activeTurnId)
          && entry.activeTurnId > 0
          ? entry.activeTurnId
          : null;
        // The host tab record owns the switch; the resync payload carries it
        // so a reload does not fall back to the global default.
        const autoOpenFileEnabled = typeof entry.autoOpenFileEnabled === 'boolean'
          ? entry.autoOpenFileEnabled
          : (previous?.autoOpenFileEnabled ?? (defaultAutoOpenFileEnabled ?? false));
        if (previous) {
          return { ...previous, sessionId, title, streamingActive, loading, activeTurnId, autoOpenFileEnabled };
        }
        return {
          id: entry.tabId!,
          sessionId,
          title,
          transcript: new TabTranscript(),
          isShared: false,
          loading,
          streamingActive,
          activeTurnId,
          permissionMode: resolveDefaultMode(),
          reasoningEffort: 'default',
          filteredFileChanges: [],
          contextInfo: null,
          pendingPermissions: [],
          pendingQuestions: [],
          autoOpenFileEnabled,
        };
      });

      tabsRef.current = nextTabs;
      setTabs(nextTabs);

      const liveIds = new Set(nextTabs.map((tab) => tab.id));
      for (const previousId of previousById.keys()) {
        if (liveIds.has(previousId)) continue;
        deleteTabRuntime?.(previousId);
        draftStore.delete(previousId);
        statusStore.delete(previousId);
      }

      const targetId = typeof payload.activeTabId === 'string'
        ? payload.activeTabId
        : nextTabs[0].id;
      const target = nextTabs.find((tab) => tab.id === targetId) ?? nextTabs[0];
      if (!target) return;
      activeTabIdRef.current = target.id;
      setActiveTabId(target.id);
      if (currentSessionIdRef) {
        currentSessionIdRef.current = target.sessionId;
      }
      setCurrentSessionId?.(target.sessionId);
      setCustomSessionTitle(target.title || null);
    };

    registerHostEvents({ 'tab.resync': resync });
    return () => {
      if (hostEventHandler('tab.resync') === resync) {
        unregisterHostEvents(['tab.resync']);
      }
    };
  }, [
    setCurrentSessionId,
    setCustomSessionTitle,
    t,
    deleteTabRuntime,
    draftStore,
    statusStore,
    tabsRef,
    setTabs,
    activeTabIdRef,
    setActiveTabId,
    currentSessionIdRef,
    defaultAutoOpenFileEnabled,
  ]);

  const saveCurrentTabSnapshot = useCallback(() => {
    const currentActive = tabsRef.current.find((t) => t.id === activeTabIdRef.current);
    if (currentActive) {
      const snap = runtimeStateRef.current;
      // The transcript and turn state are already owned by this tab; copying
      // them back from a React snapshot could overwrite a newer background
      // update with a value captured before it. Only window-level state is
      // snapshotted here.
      currentActive.sessionId = snap.currentSessionId;
      const isDefaultSnapTitle = !snap.sessionTitle || snap.sessionTitle === t('common.newSession');
      currentActive.title = isDefaultSnapTitle ? currentActive.title : (snap.sessionTitle || currentActive.title);
      currentActive.revertBoundaryId = snap.revertBoundaryId;
      currentActive.taskEvents = snap.taskEvents;
      currentActive.filteredFileChanges = snap.filteredFileChanges;
      currentActive.permissionMode = snap.permissionMode;
      currentActive.selectedModel = snap.selectedModel;
      currentActive.reasoningEffort = snap.reasoningEffort;
      currentActive.contextInfo = snap.contextInfo;
      currentActive.usagePercentage = snap.usagePercentage;
      currentActive.usageUsedTokens = snap.usageUsedTokens;
      currentActive.usageMaxTokens = snap.usageMaxTokens;
      const capturedScroll = captureScrollState?.();
      if (capturedScroll) {
        currentActive.scrollState = capturedScroll;
      }

      for (const tab of tabsRef.current) {
        statusStore.set(tab.id, statusSnapshotOf(tab));
      }

      const currentDraftText = chatInputRef?.current?.getValue?.() ?? '';
      draftStore.set(currentActive.id, {
        text: currentDraftText,
        attachments: chatInputRef?.current?.getAttachments?.() ?? [],
        fileTags: chatInputRef?.current?.getFileTags?.() ?? [],
        quotes: chatInputRef?.current?.getQuotes?.() ?? {},
      });

    }
  }, [
    tabsRef,
    activeTabIdRef,
    t,
    captureScrollState,
    statusStore,
    chatInputRef,
    draftStore,
  ]);

  const selectTab = useCallback(
    (targetTabId: string) => {
      if (targetTabId === activeTabIdRef.current) return;

      saveCurrentTabSnapshot();

      const targetTab = tabsRef.current.find((t) => t.id === targetTabId);
      if (!targetTab) return;

      // The view reads the active tab's record document, so a different
      // revision is exactly a different conversation’s content on screen.
      const contentChanged = (targetTab.recordDoc?.revision ?? 0)
        !== (getTabStore().getActiveTab().recordDoc?.revision ?? 0);

      activeTabIdRef.current = targetTabId;
      setActiveTabId(targetTabId);

      const pendingTransitionTarget = transitionTargetFor(targetTabId);
      if (
        pendingTransitionTarget
        && pendingTransitionTarget !== targetTab.sessionId
      ) {
        endTransition(targetTabId);
      }

      syncHostActiveTabTo(targetTab.id);

      // Activating a tab is the one moment a view can need its document: a
      // restored or never-opened tab has shells but no transcript. The request
      // goes through the single entry point, and a tab that already holds a
      // document asks nothing.
      if (targetTab.sessionId) {
        ensureTranscript(targetTab.id);
      }

      if (currentSessionIdRef) {
        currentSessionIdRef.current = targetTab.sessionId;
      }
      setCurrentSessionId?.(targetTab.sessionId);
      setCustomSessionTitle(targetTab.title || null);
      restoreScrollState?.(targetTab.scrollState ?? null);

      // Turn state, transcript and subagent histories belong to the target tab.
      // Activating it is enough; copying a status-store snapshot back would let
      // a stale background snapshot clear a live stream on the newly active tab.
      const targetStatus = statusStore.get(targetTab.id);
      if (targetTab.streamingActive) {
        setTabRuntimeStreaming?.(targetTab.id, true);
      }
      const targetRevertBoundaryId = targetTab.revertBoundaryId !== undefined
        ? targetTab.revertBoundaryId
        : (targetStatus?.revertBoundaryId ?? null);
      setRevertBoundaryId?.(targetRevertBoundaryId);
      setTaskEvents?.(targetStatus?.taskEvents ?? targetTab.taskEvents ?? {});
      setFilteredFileChanges?.(targetStatus?.filteredFileChanges ?? targetTab.filteredFileChanges ?? []);

      const targetMode = targetTab.permissionMode || 'default';
      setPermissionMode?.(targetMode);
      syncPermissionModeTo(targetTab.sessionId, targetMode);

      const targetEffort = targetTab.reasoningEffort || 'default';
      setReasoningEffort?.(targetEffort);

      const resolvedModel = resolveSessionModel(
        targetTab.selectedModel,
        currentProvider || 'opencode',
        availableModels || [],
      );
      if (resolvedModel) {
        setSelectedModel?.(resolvedModel, { silent: true });
      }

      sendHostCommand(targetTab.id, 'context.refresh', {});
      if (targetTab.contextInfo) {
        setContextInfo?.(targetTab.contextInfo);
      }

      window.__turnStartedAt = targetTab.turnStartedAt ?? undefined;

      setUsagePercentage?.(targetStatus?.usagePercentage ?? targetTab.usagePercentage ?? 0);
      setUsageUsedTokens?.(targetStatus ? targetStatus.usageUsedTokens : targetTab.usageUsedTokens);
      setUsageMaxTokens?.(targetStatus ? targetStatus.usageMaxTokens : targetTab.usageMaxTokens);

      if (chatInputRef?.current?.setValue) {
        const draft = draftStore.get(targetTab.id);
        chatInputRef.current.setValue(draft?.text ?? '');
        chatInputRef.current.setAttachments?.(draft?.attachments ?? []);
        chatInputRef.current.restoreFileTags?.(draft?.fileTags ?? []);
        chatInputRef.current.restoreQuoteTags?.(draft?.quotes ?? {});
      }

      // The indicator belongs to this tab and is rendered from its record: a
      // tab that is still loading keeps its own indicator, and switching to a
      // tab that is not loading shows nothing without touching any state.
      if (contentChanged) {
        window.__requestSurfaceRepublish?.();
      }
    },
    [
      activeTabIdRef,
      saveCurrentTabSnapshot,
      tabsRef,
      setActiveTabId,
      syncHostActiveTabTo,
      currentSessionIdRef,
      setCurrentSessionId,
      setCustomSessionTitle,
      restoreScrollState,
      mutateTranscript,
      statusStore,
      setTabRuntimeStreaming,
      setRevertBoundaryId,
      setTaskEvents,
      setFilteredFileChanges,
      setPermissionMode,
      syncPermissionModeTo,
      setReasoningEffort,
      currentProvider,
      availableModels,
      setSelectedModel,
      defaultAutoOpenFileEnabled,
      setContextInfo,
      setUsagePercentage,
      setUsageUsedTokens,
      setUsageMaxTokens,
      chatInputRef,
      draftStore,
        ]
  );

  const openSessionInTab = useCallback(
    (
      sessionId: string,
      title?: string,
      historyModel?: string,
      historyMode?: string,
      historyEffort?: string,
      reservedTabId?: string
    ) => {
      const existingTab = tabsRef.current.find((t) => t.sessionId === sessionId);
      if (existingTab) {
        selectTab(existingTab.id);
        setCurrentView?.('chat');
        return;
      }

      const resolvedModel = resolveSessionModel(
        historyModel,
        currentProvider || 'opencode',
        availableModels || [],
      );
      const resolvedMode = (historyMode as PermissionMode) || 'default';
      const resolvedEffort = (historyEffort as ReasoningEffort) || 'default';

      const currentActive = tabsRef.current.find((t) => t.id === activeTabIdRef.current);
      const isCurrentEmptyDraft =
        currentActive &&
        currentActive.sessionId === null &&
        (!messages || messages.length === 0) &&
        (currentActive.recordDoc?.size() ?? 0) === 0;

      const resolvedTitle = title || t('common.historySession', { defaultValue: '历史会话' });

      if (isCurrentEmptyDraft && currentActive && (!reservedTabId || reservedTabId === currentActive.id)) {
        const updatedTabs = tabsRef.current.map((t) =>
          t.id === currentActive.id
            ? {
                ...t,
                sessionId,
                title: resolvedTitle,
                pendingPermissions: [],
                pendingQuestions: [],
                selectedModel: resolvedModel,
                permissionMode: resolvedMode,
                reasoningEffort: resolvedEffort,
                filteredFileChanges: [],
                contextInfo: null,
                scrollState: undefined,
                activeTurnId: null,
                streamingActive: false,
                loading: false,
              }
            : t
        );
        tabsRef.current = updatedTabs;
        setTabs(updatedTabs);
        if (currentSessionIdRef) {
          currentSessionIdRef.current = sessionId;
        }
        setCurrentSessionId?.(sessionId);
        setCustomSessionTitle(resolvedTitle);
      } else {
        saveCurrentTabSnapshot();

        const newId = reservedTabId ?? createTabId();
        sendTabCommand(newId, 'tab.create');
        const newTab: SessionTabData = {
          id: newId,
          sessionId,
          transcript: new TabTranscript(),
          title: resolvedTitle,
          isShared: false,
          loading: false,
          streamingActive: false,
          activeTurnId: null,
          pendingPermissions: [],
          pendingQuestions: [],
          autoOpenFileEnabled: defaultAutoOpenFileEnabled ?? false,
          selectedModel: resolvedModel,
          permissionMode: resolvedMode,
          reasoningEffort: resolvedEffort,
          filteredFileChanges: [],
          contextInfo: null,
        };

        const updatedTabs = [...tabsRef.current, newTab];
        tabsRef.current = updatedTabs;
        activeTabIdRef.current = newId;
        setTabs(updatedTabs);
        setActiveTabId(newId);
        if (currentSessionIdRef) {
          currentSessionIdRef.current = sessionId;
        }
        setCurrentSessionId?.(sessionId);
        setCustomSessionTitle(resolvedTitle);
      }

      syncHostActiveTabTo(activeTabIdRef.current);

      getTabStore().clearActiveTabMessages();
      restoreScrollState?.(null);
      setLoading?.(false);
      setStreamingActive?.(false);
      setIsThinking?.(false);
      setStatus?.('');
      setRevertBoundaryId?.(null);
      setTaskEvents?.({});
      setSseTodos?.(null);
      setSubagentHistories?.({});
      setFilteredFileChanges?.([]);

      if (resolvedModel) {
        setSelectedModel?.(resolvedModel, { silent: true });
      }
      if (historyMode) {
        setPermissionMode?.(historyMode as PermissionMode);
        syncPermissionModeTo(sessionId, historyMode as PermissionMode);
      }
      setReasoningEffort?.(resolvedEffort);

      setLoadingStartTime?.(null);
      window.__turnStartedAt = undefined;
      setUsagePercentage?.(0);
      setUsageUsedTokens?.(undefined);
      setUsageMaxTokens?.(undefined);

      chatInputRef?.current?.setValue?.('');
      setCurrentView?.('chat');
      // The indicator is this tab's state; `beginSessionTransition` repeats it,
      // which also covers the path that loads the session without a helper.
      const loadingTabId = activeTabIdRef.current;
      getTabStore().setHistoryLoading(loadingTabId, true);

      if (historyLoadingTimeoutRef.current) {
        clearTimeout(historyLoadingTimeoutRef.current);
      }
      // Safety net for a lost completion signal: only this tab, so a later load
      // in another tab cannot be cleared by this timer.
      historyLoadingTimeoutRef.current = setTimeout(() => {
        getTabStore().setHistoryLoading(loadingTabId, false);
      }, 8000);

      if (loadHistorySession) {
        // The tab prepared above owns this bind. Passing it is what keeps the
        // (already updated) currentSessionId from turning the bind into a
        // "same session" soft reload that never hydrates the tab.
        loadHistorySession(sessionId, activeTabIdRef.current);
      } else {
        sendHostCommand(activeTabIdRef.current, 'session.load', { sessionId, title: resolvedTitle }, sessionId);
      }
    },
    [
      tabsRef,
      selectTab,
      setCurrentView,
      currentProvider,
      availableModels,
      activeTabIdRef,
      messages,
      t,
      defaultAutoOpenFileEnabled,
      setTabs,
      currentSessionIdRef,
      setCurrentSessionId,
      setCustomSessionTitle,
      saveCurrentTabSnapshot,
      setActiveTabId,
      syncHostActiveTabTo,
      mutateTranscript,
      restoreScrollState,
      setLoading,
      setStreamingActive,
      setIsThinking,
      setStatus,
      setRevertBoundaryId,
      setTaskEvents,
      setSseTodos,
      setSubagentHistories,
      setFilteredFileChanges,
      setSelectedModel,
      setPermissionMode,
      syncPermissionModeTo,
      setReasoningEffort,
      setLoadingStartTime,
      setUsagePercentage,
      setUsageUsedTokens,
      setUsageMaxTokens,
      chatInputRef,
      loadHistorySession,
    ]
  );

  return {
    syncHostActiveTabTo,
    syncPermissionModeTo,
    saveCurrentTabSnapshot,
    selectTab,
    openSessionInTab,
  };
}
