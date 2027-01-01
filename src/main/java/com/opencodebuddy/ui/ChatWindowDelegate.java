package com.opencodebuddy.ui;

import com.opencodebuddy.i18n.OpenCodeBuddyBundle;
import com.opencodebuddy.session.OpencodeSession;
import com.opencodebuddy.settings.OpenCodeBuddySettingsService;
import com.opencodebuddy.handler.AgentHandler;
import com.opencodebuddy.handler.ClipboardHandler;
import com.opencodebuddy.handler.ContextHandler;
import com.opencodebuddy.handler.CliModelsHandler;
import com.opencodebuddy.handler.CliStatusHandler;
import com.opencodebuddy.handler.DaemonStatusHandler;
import com.opencodebuddy.handler.DiffHandler;
import com.opencodebuddy.handler.core.HandlerContext;
import com.opencodebuddy.provider.opencode.OpenCodeSDKBridge;
import com.opencodebuddy.handler.history.HistoryHandler;
import com.opencodebuddy.handler.McpServerHandler;
import com.opencodebuddy.handler.marketplace.McpMarketplaceHandler;
import com.opencodebuddy.handler.importer.McpServerImportHandler;
import com.opencodebuddy.handler.core.MessageDispatcher;
import com.opencodebuddy.handler.NodeProcessHandler;
import com.opencodebuddy.handler.PermissionHandler;
import com.opencodebuddy.handler.CommandsHandler;
import com.opencodebuddy.handler.AttachmentHandler;
import com.opencodebuddy.handler.SessionHandler;
import com.opencodebuddy.handler.SettingsHandler;
import com.opencodebuddy.handler.provider.ModelProviderHandler;
import com.opencodebuddy.handler.SkillHandler;
import com.opencodebuddy.handler.TabHandler;
import com.opencodebuddy.handler.UsagePushService;
import com.opencodebuddy.handler.WindowEventHandler;
import com.opencodebuddy.handler.file.FileExportHandler;
import com.opencodebuddy.handler.file.FileHandler;
import com.opencodebuddy.handler.file.OpenClassHandler;
import com.opencodebuddy.handler.file.UndoFileHandler;
import com.opencodebuddy.session.SessionLifecycleManager;
import com.opencodebuddy.session.StreamMessageCoalescer;
import com.opencodebuddy.util.JsUtils;
import com.opencodebuddy.utils.PluginFileLogger;
import com.google.gson.JsonObject;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.ui.content.Content;
import com.intellij.ui.jcef.JBCefBrowser;
import com.intellij.util.concurrency.AppExecutorUtil;

import javax.swing.*;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Delegates for initialization setup and runtime operations:
 * handler registration, permission setup, tab status, and frontend ready handling.
 */
public class ChatWindowDelegate {

    private static final Logger LOG = Logger.getInstance(ChatWindowDelegate.class);
    private static final String NODE_PATH_PROPERTY_KEY = "opencodebuddy.node.path";
    private static final String PERMISSION_MODE_PROPERTY_KEY = "opencodebuddy.permission.mode";
    private static final int STATUS_RESET_DELAY_SECONDS = 5;

    public enum TabAnswerStatus {
        IDLE,
        ANSWERING,
        COMPLETED
    }

    public interface DelegateHost {
        Project getProject();
        OpenCodeSDKBridge getOpenCodeSDKBridge();
        OpencodeSession getSession();
        OpenCodeBuddySettingsService getSettingsService();
        JPanel getMainPanel();
        JBCefBrowser getBrowser();
        boolean isDisposed();
        void callJavaScript(String fn, String... args);
        Content getParentContent();
        String getOriginalTabName();
        void setOriginalTabName(String name);
        String getSessionId();
        boolean isActiveContent();
        void activateContent();
        HandlerContext getHandlerContext();
        void setHandlerContext(HandlerContext ctx);
        void setMessageDispatcher(MessageDispatcher d);
        void setPermissionHandler(PermissionHandler h);
        void setHistoryHandler(HistoryHandler h);
        SessionLifecycleManager getSessionLifecycleManager();
        StreamMessageCoalescer getStreamCoalescer();
        WebviewWatchdog getWebviewWatchdog();
        PermissionHandler getPermissionHandler();
        /** End the turn that asked for permission; ids come from the denied prompt. */
        void interruptDueToPermissionDenial(String sessionId, String tabId);
        boolean isFrontendReady();
        boolean isRuntimeRecoveryPage();
        void setFrontendReady(boolean ready);
        void onHistoryRenderComplete(long commitEpoch);
        void onSurfaceDamageApplied(String token, String phase, boolean applied);
        void setSlashCommandsFetched(boolean fetched);
        void setFetchedSlashCommandsCount(int count);
        void updateTabTitle(String title);

        /**
         * Snapshot of every live tab (stable tab id, bound session, title,
         * activity and epoch). Used to rebuild the strip after a webview
         * reload; the active tab is part of the payload, never inferred.
         */
        String buildTabResyncPayload();

        /** The tab that owns a canonical session id (null when unknown). */
        String findTabIdForSession(String sessionId);

        /** The host turn currently running on the session's tab, or null. */
        default Long activeTurnIdForSession(String sessionId) {
            return null;
        }

        /** Epoch millis when the tab's active turn started, or -1 when unknown/idle. */
        default long turnStartedAtForTab(String tabId) {
            return -1L;
        }

        /** Send one tab's transcript ledger as a full document (reload replay). */
        default void republishTranscript(String tabId) {
        }

        /** Bind a forked session to the tab the webview reserved for it. */
        void bindForkedSession(String targetTabId, String sessionId);

        /** Hand an attachment to the tab that owns it; returns the bytes to send. */
        String stageAttachment(
                String tabId,
                String attachmentId,
                String fileName,
                String mediaType,
                String base64Data
        );

        /** Drop the attachments a tab staged. */
        void releaseTabAttachments(String tabId);

        /** Drop exactly one attachment the send just delivered. */
        void releaseAttachment(String tabId, String attachmentId);

        /** Open an upload in the tab's directory; returns the path or null. */
        String prepareAttachment(
                String tabId,
                String attachmentId,
                String fileName,
                String mediaType,
                long expectedSize
        );

        /** Append a chunk; returns the bytes written so far, or -1. */
        long appendAttachment(String tabId, String attachmentId, long offset, String base64Chunk);

        /** Finish an upload. */
        boolean completeAttachment(String tabId, String attachmentId);

        /** Drop an unfinished upload. */
        void abortAttachment(String tabId, String attachmentId);

        /** The bytes of a finished upload, or null. */
        String readStagedAttachment(String tabId, String attachmentId);

        /** Publish a named event to the webview. */
        void publishEvent(com.opencodebuddy.tab.TabEvent event);

        /** Publish a named event to the webview (the window's own entry point). */
        void publishTabEvent(com.opencodebuddy.tab.TabEvent event);

        /** Settle every streaming tab after the daemon died. */
        void settleStreamingTabsOnDaemonRestart();

        /**
         * The daemon is back: the queued items kept through the outage may be
         * sent now. Without this nudge a quiet background tab that only waits
         * on the daemon has no event left to wake its pump.
         */
        default void onDaemonReadyDrainQueues() {
        }

        /**
         * Restore every tab's queue projection after a view rebuild. Queues are
         * host state, so the tab strip's badges must come back too, not only
         * the visible tab's list.
         */
        default void publishAllQueues() {
        }

        /**
         * Soft-reload the currently active session's transcript without interrupting
         * any in-flight turn.
         * <p>Invoked when the user re-opens the session that is already active —
         * refreshes the transcript from the server instead of tearing the session
         * down (interrupt + recreate). Safe to call while a turn is streaming: the
         * reload is deferred to stream end.</p>
         */
        void reloadActiveSessionMessages();

        default void executeJavaScriptCode(String jsCode) {
        }

        default void activateTab(String tabId) {}
        default void closeSession(String targetId) {}
        default void onRefreshEditorContext() {}
        default void onSetTabContextEnabled(String tabId, boolean enabled) {}

        /**
         * Whether this tab attaches the IDE editor context with its messages.
         * The tab record owns the value; the send path reads it from here.
         */
        default boolean isAutoOpenFileEnabled(String tabId) {
            return false;
        }
    }

    private final DelegateHost host;
    private TabAnswerStatus currentTabStatus = TabAnswerStatus.IDLE;
    private ScheduledFuture<?> statusResetTask;
    // Reference to the SettingsHandler for clean theme-callback unregistration on dispose.
    private com.opencodebuddy.handler.SettingsHandler settingsHandler;
    // Pushes {alive, serveReady} to the webview (check_daemon_status, frontend_ready, daemon lifecycle).
    private DaemonStatusHandler daemonStatusHandler;
    private com.opencodebuddy.handler.ReleasesHandler releasesHandler;
    private com.opencodebuddy.handler.ProjectStatsHandler projectStatsHandler;
    private com.opencodebuddy.handler.SponsorsHandler sponsorsHandler;

    public ChatWindowDelegate(DelegateHost host) {
        this.host = host;
    }

    private void applyNodePathToBridges(String path) {
        // OpenCode daemon receives the node path at launch; per-bridge
        // overrides no longer apply.
    }

    private void applySessionIdToBridges(String sessionId) {
        // Session routing is per-request in the daemon; nothing to apply.
    }

    public void loadNodePathFromSettings() {
        try {
            String savedNodePath = new com.opencodebuddy.settings.OpenCodeBuddySettingsService().getNodePath();
            if (savedNodePath != null && !savedNodePath.trim().isEmpty()) {
                LOG.info("Using manually configured Node.js path: " + savedNodePath.trim());
            } else {
                LOG.info("No saved Node.js path found; daemon will auto-detect Node.js");
            }
        } catch (Exception e) {
            LOG.warn("Failed to load Node.js path: " + e.getMessage());
        }
    }

    public void loadPermissionModeFromSettings() {
        try {
            String mode = new com.opencodebuddy.settings.OpenCodeBuddySettingsService().getDefaultMode();
            OpencodeSession session = host.getSession();
            if (session != null) {
                session.setPermissionMode(mode);
                LOG.info("Loaded default mode from settings: " + mode);
                com.opencodebuddy.notifications.OpencodeNotifier.setMode(host.getProject(), mode);
            }
        } catch (Exception e) {
            LOG.warn("Failed to load default mode: " + e.getMessage());
        }
    }

    public void savePermissionModeToSettings(String mode) {
        try {
            PropertiesComponent props = PropertiesComponent.getInstance();
            props.setValue(PERMISSION_MODE_PROPERTY_KEY, mode);
            LOG.info("Saved permission mode to settings: " + mode);
        } catch (Exception e) {
            LOG.warn("Failed to save permission mode: " + e.getMessage());
        }
    }

    /**
     * Intentionally a no-op for startup. OpenCode-only build: provider
     * configuration is owned by the opencode CLI itself; the plugin never
     * writes provider settings on the user's behalf.
     */
    public void syncActiveProvider() {
    }

    public void initializeHandlers() {
        Project project = host.getProject();
        OpenCodeSDKBridge openCodeSDKBridge = host.getOpenCodeSDKBridge();
        OpenCodeBuddySettingsService settingsService = host.getSettingsService();

        HandlerContext.JsCallback jsCallback = new HandlerContext.JsCallback() {
            @Override
            public void callJavaScript(String functionName, String... args) {
                host.callJavaScript(functionName, args);
            }
            @Override
            public void executeJavaScript(String jsCode) {
                host.executeJavaScriptCode(jsCode);
            }
            @Override
            public String escapeJs(String str) {
                return JsUtils.escapeJs(str);
            }
            @Override
            public String getTabIdForSession(String sessionId) {
                return host.findTabIdForSession(sessionId);
            }
            @Override
            public boolean isAutoOpenFileEnabled(String tabId) {
                return host.isAutoOpenFileEnabled(tabId);
            }
            @Override
            public String stageAttachment(
                    String tabId,
                    String attachmentId,
                    String fileName,
                    String mediaType,
                    String base64Data
            ) {
                return host.stageAttachment(tabId, attachmentId, fileName, mediaType, base64Data);
            }
            @Override
            public void releaseTabAttachments(String tabId) {
                host.releaseTabAttachments(tabId);
            }
            @Override
            public void releaseAttachment(String tabId, String attachmentId) {
                host.releaseAttachment(tabId, attachmentId);
            }
            @Override
            public String prepareAttachment(
                    String tabId,
                    String attachmentId,
                    String fileName,
                    String mediaType,
                    long expectedSize
            ) {
                return host.prepareAttachment(tabId, attachmentId, fileName, mediaType, expectedSize);
            }
            @Override
            public long appendAttachment(
                    String tabId,
                    String attachmentId,
                    long offset,
                    String base64Chunk
            ) {
                return host.appendAttachment(tabId, attachmentId, offset, base64Chunk);
            }
            @Override
            public boolean completeAttachment(String tabId, String attachmentId) {
                return host.completeAttachment(tabId, attachmentId);
            }
            @Override
            public void abortAttachment(String tabId, String attachmentId) {
                host.abortAttachment(tabId, attachmentId);
            }
            @Override
            public String readStagedAttachment(String tabId, String attachmentId) {
                return host.readStagedAttachment(tabId, attachmentId);
            }
            @Override
            public void publishEvent(com.opencodebuddy.tab.TabEvent event) {
                host.publishTabEvent(event);
            }
        };

        HandlerContext handlerContext = new HandlerContext(
                project,
                openCodeSDKBridge,
                settingsService,
                jsCallback,
                host::isActiveContent,
                () -> {
                    String originalTabName = host.getOriginalTabName();
                    if (originalTabName != null && !originalTabName.isBlank()) {
                        return originalTabName;
                    }
                    Content content = host.getParentContent();
                    return content == null ? null : content.getDisplayName();
                });
        handlerContext.setContentActivator(host::activateContent);
        handlerContext.setSession(host.getSession());
        host.setHandlerContext(handlerContext);

        MessageDispatcher messageDispatcher = new MessageDispatcher();
        host.setMessageDispatcher(messageDispatcher);

        messageDispatcher.registerHandler(new McpServerHandler(handlerContext));
        messageDispatcher.registerHandler(new McpMarketplaceHandler(handlerContext));
        messageDispatcher.registerHandler(new McpServerImportHandler(handlerContext));
        messageDispatcher.registerHandler(new SkillHandler(handlerContext));
        messageDispatcher.registerHandler(new FileHandler(handlerContext));
        this.settingsHandler = new SettingsHandler(handlerContext);
        messageDispatcher.registerHandler(this.settingsHandler);
        messageDispatcher.registerHandler(new AttachmentHandler(handlerContext));
        messageDispatcher.registerHandler(new SessionHandler(handlerContext));
        messageDispatcher.registerHandler(new ContextHandler(handlerContext));
        messageDispatcher.registerHandler(new FileExportHandler(handlerContext));
        messageDispatcher.registerHandler(new DiffHandler(handlerContext));
        messageDispatcher.registerHandler(new AgentHandler(handlerContext));
        messageDispatcher.registerHandler(new CommandsHandler(handlerContext));
        messageDispatcher.registerHandler(new TabHandler(handlerContext, host::updateTabTitle));
        messageDispatcher.registerHandler(new UndoFileHandler(handlerContext));
        messageDispatcher.registerHandler(new CliModelsHandler(handlerContext));
        this.daemonStatusHandler = new DaemonStatusHandler(handlerContext);
        messageDispatcher.registerHandler(this.daemonStatusHandler);
        // Daemon death/restart flips the webview between the loading and
        // "not running / retry" states (window.updateDaemonStatus).
        openCodeSDKBridge.setDaemonLifecycleListener(new com.opencodebuddy.provider.common.DaemonBridge.DaemonLifecycleListener() {
            @Override
            public void onDaemonReady() {
                daemonStatusHandler.onDaemonReady();
                // Items kept through the outage may be sendable again; nothing
                // else is guaranteed to wake a quiet background tab's pump.
                host.onDaemonReadyDrainQueues();
            }

            @Override
            public void onDaemonDied() {
                daemonStatusHandler.onDaemonDied();
                // The daemon's turns cannot finish: end them explicitly so no
                // tab keeps spinning until the window is reloaded.
                host.settleStreamingTabsOnDaemonRestart();
            }
        });
        messageDispatcher.registerHandler(new CliStatusHandler(handlerContext));
        messageDispatcher.registerHandler(new ClipboardHandler(handlerContext));
        messageDispatcher.registerHandler(new NodeProcessHandler(handlerContext));
        this.releasesHandler = new com.opencodebuddy.handler.ReleasesHandler(handlerContext);
        this.projectStatsHandler = new com.opencodebuddy.handler.ProjectStatsHandler(handlerContext);
        this.sponsorsHandler = new com.opencodebuddy.handler.SponsorsHandler(handlerContext);
        messageDispatcher.registerHandler(this.releasesHandler);
        messageDispatcher.registerHandler(this.projectStatsHandler);
        messageDispatcher.registerHandler(this.sponsorsHandler);

        messageDispatcher.registerHandler(new WindowEventHandler(handlerContext, new WindowEventHandler.Callback() {
            @Override public void onHeartbeat(String content) { host.getWebviewWatchdog().handleHeartbeat(content); }
            @Override public void onTabLoadingChanged(boolean loading) { updateTabLoadingState(loading); }
            @Override public void onTabStatusChanged(String statusStr) {
                TabAnswerStatus status;
                switch (statusStr) {
                    case "answering":
                        status = TabAnswerStatus.ANSWERING;
                        break;
                    case "completed":
                        status = TabAnswerStatus.COMPLETED;
                        break;
                    default:
                        status = TabAnswerStatus.IDLE;
                        break;
                }
                updateTabStatus(status);
            }
            @Override public void onActivateTab(String tabId) {
                host.activateTab(tabId);
            }
            @Override public void onCloseSession(String targetId) {
                host.closeSession(targetId);
            }
            @Override public void onFrontendReady() { handleFrontendReady(); }
            @Override public void onHistoryRenderComplete(long commitEpoch) {
                host.onHistoryRenderComplete(commitEpoch);
            }
            @Override public void onSurfaceDamageApplied(
                    String token,
                    String phase,
                    boolean applied
            ) {
                host.onSurfaceDamageApplied(token, phase, applied);
            }
            @Override public void onRefreshSlashCommands(String tabId) {
                host.getSessionLifecycleManager().fetchSlashCommandsOnStartup(tabId);
            }
            @Override public void onRefreshEditorContext() {
                host.onRefreshEditorContext();
            }
            @Override public void onSetTabContextEnabled(String tabId, boolean enabled) {
                host.onSetTabContextEnabled(tabId, enabled);
            }
        }));

        PermissionHandler permissionHandler = new PermissionHandler(handlerContext);
        permissionHandler.setPermissionDeniedCallback(host::interruptDueToPermissionDenial);
        host.setPermissionHandler(permissionHandler);
        messageDispatcher.registerHandler(permissionHandler);

        HistoryHandler historyHandler = new HistoryHandler(handlerContext);
        historyHandler.setSessionLoadCallback(new HistoryHandler.SessionLoadCallback() {
            @Override
            public void onLoadSession(String sessionId, String projectPath, String provider, String model, String tabId) {
                onLoadSession(sessionId, projectPath, provider, model, tabId, null);
            }

            @Override
            public void onLoadSession(String sessionId, String projectPath, String provider, String model, String tabId, String title) {
                if (tabId != null && !tabId.isBlank()) {
                    host.getSessionLifecycleManager().loadHistorySession(
                            sessionId, projectPath, provider, model, tabId, title);
                    return;
                }
            // Legacy window-level callers (no tab in the envelope) keep the
            // old heuristic. Every webview command carries a tab id now.
            OpencodeSession current = host.getSession();
            boolean sameSession = current != null
                    && sessionId != null
                    && sessionId.equals(current.getSessionId())
                    && (provider == null || provider.trim().isEmpty()
                                || provider.equals(current.getProvider()));
            if (sameSession) {
                // Re-opening the very session already active: soft-reload its transcript
                // instead of interrupting the in-flight turn.
                LOG.info("[HistoryHandler] Same-session resume, soft-reloading transcript: " + sessionId);
                if (model != null && !model.trim().isEmpty()) {
                    current.setModel(model.trim());
                }
                host.reloadActiveSessionMessages();
            } else {
                host.getSessionLifecycleManager().loadHistorySession(
                        sessionId, projectPath, provider, model, null);
            }
        }
        });
        host.setHistoryHandler(historyHandler);
        messageDispatcher.registerHandler(historyHandler);

        LOG.info("Registered " + messageDispatcher.getHandlerCount() + " message handlers");
    }

    public void initializeStatusBar() {
        ApplicationManager.getApplication().invokeLater(() -> {
            Project project = host.getProject();
            if (project == null || host.isDisposed()) { return; }

            OpencodeSession session = host.getSession();
            String mode = session != null ? session.getPermissionMode() : "default";
            com.opencodebuddy.notifications.OpencodeNotifier.setMode(project, mode);

            String model = session != null ? session.getModel() : "claude-sonnet-5";
            com.opencodebuddy.notifications.OpencodeNotifier.setModel(project, model);

            try {
                OpenCodeBuddySettingsService settingsService = host.getSettingsService();
                String selectedId = settingsService.getSelectedAgentId();
                if (selectedId != null) {
                    JsonObject agent = settingsService.getAgent(selectedId);
                    if (agent != null) {
                        String agentName = agent.has("name") ? agent.get("name").getAsString() : "Agent";
                        com.opencodebuddy.notifications.OpencodeNotifier.setAgent(project, agentName);
                    }
                }
            } catch (Exception e) {
                LOG.warn("Failed to set initial agent in status bar: " + e.getMessage());
            }
        });
    }

    public void updateTabStatus(TabAnswerStatus status) {
        Content parentContent = host.getParentContent();
        String originalTabName = host.getOriginalTabName();
        if (parentContent == null || originalTabName == null) {
            LOG.warn("[TabStatus] Cannot update - parentContent or originalTabName is null");
            return;
        }

        if (status == currentTabStatus) {
            LOG.debug("[TabStatus] Skipping redundant update for tab: " + originalTabName);
            return;
        }

        currentTabStatus = status;

        if (statusResetTask != null && !statusResetTask.isDone()) {
            statusResetTask.cancel(false);
            statusResetTask = null;
        }

        ApplicationManager.getApplication().invokeLater(() -> {
            String tabName = originalTabName;
            String currentDisplayName = parentContent.getDisplayName();
            if (currentDisplayName != null && !currentDisplayName.startsWith(tabName)) {
                tabName = currentDisplayName.endsWith("...")
                    ? currentDisplayName.substring(0, currentDisplayName.length() - 3)
                    : currentDisplayName;
                host.setOriginalTabName(tabName);
                LOG.debug("[TabStatus] Detected external rename, updated originalTabName to: " + tabName);
            }

            String displayName;
            switch (status) {
                case ANSWERING:
                    displayName = tabName + "...";
                    LOG.debug("[TabStatus] Set answering state for tab: " + displayName);
                    break;
                case COMPLETED:
                    String completedText = OpenCodeBuddyBundle.message("tab.status.completed");
                    displayName = tabName + " (" + completedText + ")";
                    LOG.debug("[TabStatus] Set completed state for tab: " + displayName);

                    statusResetTask = AppExecutorUtil.getAppScheduledExecutorService().schedule(() -> {
                        ApplicationManager.getApplication().invokeLater(() -> {
                            updateTabStatus(TabAnswerStatus.IDLE);
                        });
                    }, STATUS_RESET_DELAY_SECONDS, TimeUnit.SECONDS);
                    break;
                case IDLE:
                default:
                    displayName = tabName;
                    LOG.debug("[TabStatus] Restored idle state for tab: " + displayName);
                    break;
            }
            parentContent.setDisplayName(displayName);
        });
    }

    @Deprecated
    public void updateTabLoadingState(boolean loading) {
        updateTabStatus(loading ? TabAnswerStatus.ANSWERING : TabAnswerStatus.IDLE);
    }

    public void handleFrontendReady() {
        LOG.info("Received frontend_ready signal, frontend is now ready to receive data");
        PluginFileLogger.info("LIFECYCLE", "frontend_ready received");
        boolean runtimeRecovery = host.isRuntimeRecoveryPage();
        host.setFrontendReady(true);
        host.getWebviewWatchdog().markFrontendReady();

        host.publishTabEvent(com.opencodebuddy.tab.TabEvent.of("linkify.capabilities").field("data", OpenClassHandler.buildCapabilitiesJson()).build());
        // Daemon/serve status: clears the webview's "starting OpenCode service"
        // spinner as soon as the state is known (serveReady:true) or shows the
        // retryable "not running" row (alive:false).
        if (daemonStatusHandler != null) {
            daemonStatusHandler.checkAndPush();
        }
        if (projectStatsHandler != null) {
            projectStatsHandler.prefetch();
        }
        if (releasesHandler != null) {
            releasesHandler.prefetch();
        }
        if (sponsorsHandler != null) {
            sponsorsHandler.prefetch();
        }
        // Rebuild the tab strip from the host on every boot. The host owns each
        // tab's settings (the editor-context switch among them), so the webview
        // must adopt the host's values instead of its own defaults. The same
        // path also restores the tabs after a reload.
        pushHostedSessionTabs();
        if (runtimeRecovery) {
            // Provider/model selection is part of the visible shell; a reload
            // wiped the React state that held it.
            pushCurrentTabStateToFrontend();
        }
        host.getSessionLifecycleManager().sendCurrentPermissionMode();
        // The agent catalogue is host-owned state (like the daemon status):
        // push it on every frontend_ready so a reload never depends on the
        // webview racing the engine at startup.
        com.opencodebuddy.handler.AgentHandler.pushAgents(host.getHandlerContext());
        replayCurrentSessionStateToFrontend();
        if (runtimeRecovery) {
            refreshFrontendDerivedState();
        }

        host.getStreamCoalescer().flush(null);
    }

    /**
     * Recreates the tab strip after a webview reload.
     *
     * <p>Only the active tab is replayed with its transcript; the rest are
     * recreated as stable-tab-id shells whose messages load on first activation.
     * The payload carries the host's active tab so the reload cannot silently
     * switch the user to another session.</p>
     */
    private void pushHostedSessionTabs() {
        if (host.isDisposed()) {
            return;
        }
        String payload = host.buildTabResyncPayload();
        if (payload == null || payload.isBlank()) {
            return;
        }
        host.callJavaScript("onTabResync", JsUtils.escapeJs(payload));
        // The webview learned the tab list; now restore each tab's outbox.
        host.publishAllQueues();
    }

    /**
     * Pushes the current Java session configuration before replaying its transcript.
     * A native JCEF reload reuses the tab's original HTML snapshot, so Java remains
     * authoritative for provider and model selection during watchdog recovery.
     */
    private void pushCurrentTabStateToFrontend() {
        OpencodeSession session = host.getSession();
        if (session == null || host.isDisposed()) {
            return;
        }

        String payload = buildBackendTabStateJson(
                session.getProvider(),
                session.getModel(),
                session.getPermissionMode(),
                session.getReasoningEffort(),
                session.getCodexServiceTier()
        );
        host.publishTabEvent(com.opencodebuddy.tab.TabEvent.of("tab.state").field("data", payload).build());
    }

    /**
     * Builds the authoritative tab-state snapshot consumed by the frontend recovery callback.
     * Package-private visibility keeps serialization independently testable without JCEF.
     */
    static String buildBackendTabStateJson(
            String provider,
            String model,
            String permissionMode,
            String reasoningEffort,
            String codexServiceTier
    ) {
        JsonObject state = new JsonObject();
        state.addProperty("provider", provider);
        state.addProperty("model", model);
        state.addProperty("permissionMode", permissionMode);
        state.addProperty("reasoningEffort", reasoningEffort);
        state.addProperty("codexFastMode", "fast".equals(codexServiceTier) ? "fast" : "normal");
        return state.toString();
    }

    /**
     * Replays the non-mutating UI refreshes formerly triggered by boot-time provider/model sync.
     * Usage is restored only from an existing provider snapshot. Empty sessions may still be
     * loading history and must not overwrite a valid frontend value with a synthetic zero.
     */
    private void refreshFrontendDerivedState() {
        OpencodeSession session = host.getSession();
        HandlerContext context = host.getHandlerContext();
        if (session == null || context == null || host.isDisposed()) {
            return;
        }

        UsagePushService usagePushService = new UsagePushService(context);
        usagePushService.pushCurrentUsageIfAvailable(resolveModelContextLimitForRecovery(
                session.getProvider(),
                session.getModel(),
                context.getSettingsService()
        ));
        usagePushService.refreshContextBar();
    }

    /**
     * Resolves the context window limit for the current provider/model.
     */
    static int resolveModelContextLimitForRecovery(
            String provider,
            String model,
            OpenCodeBuddySettingsService settingsService
    ) {
        return ModelProviderHandler.getModelContextLimit(provider, model);
    }

    private void replayCurrentSessionStateToFrontend() {
        OpencodeSession session = host.getSession();
        if (session == null || host.isDisposed()) {
            return;
        }

        try {
            String sessionId = session.getSessionId();
            String tabId = host.findTabIdForSession(sessionId);
            if (sessionId != null && !sessionId.trim().isEmpty()) {
                host.publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.bound")
                        .session(sessionId)
                        .tab(tabId)
                        .field("sessionId", sessionId)
                        .build());
            }

            if (tabId != null) {
                host.republishTranscript(tabId);
            }

            host.publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.loading")
                    .session(sessionId)
                    .tab(tabId)
                    .field("loading", session.isLoading() && !session.isBusy())
                    .build());
            host.publishTabEvent(com.opencodebuddy.tab.TabEvent.of("thinking.status")
                    .session(sessionId)
                    .tab(tabId)
                    .field("thinking", false)
                    .build());

            String summary = session.getSummary();
            if (summary != null && !summary.trim().isEmpty()) {
                host.publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.summary")
                        .session(sessionId)
                        .tab(tabId)
                        .field("summary", summary)
                        .build());
            }

            // FIX: Restore streaming state after webview reload.
            // When the watchdog reloads the webview during active streaming, the frontend's
            // isStreamingRef is reset to false, causing all onContentDelta callbacks to be
            // silently dropped.  Re-sending onStreamStart ensures the frontend accepts
            // subsequent streaming deltas and the stall watchdog is properly initialized.
            boolean streamActive = host.getStreamCoalescer().isStreamActive()
                    || host.activeTurnIdForSession(sessionId) != null;
            if (streamActive) {
                LOG.debug("Replaying streaming state to frontend (session was actively streaming during reload)");
                com.opencodebuddy.tab.TabEvent.Builder started =
                        com.opencodebuddy.tab.TabEvent.of("turn.started")
                                .session(sessionId)
                                .tab(tabId)
                                .field("mode", "replay");
                Long activeTurnId = host.activeTurnIdForSession(sessionId);
                if (activeTurnId != null) {
                    started.turn(activeTurnId);
                }
                long turnStartTime = host.turnStartedAtForTab(tabId);
                if (turnStartTime > 0) {
                    started.field("turnStartTime", turnStartTime);
                }
                host.publishTabEvent(started.build());
            }

            LOG.info("Replayed current session state to frontend: sessionId="
                    + (sessionId != null ? sessionId : "(none)")
                    + ", messages=" + session.getMessages().size()
                    + ", loading=" + session.isLoading()
                    + ", streaming=" + streamActive);
        } catch (Exception e) {
            LOG.warn("Failed to replay current session state to frontend: " + e.getMessage(), e);
        }
    }

    public void dispose() {
        if (statusResetTask != null && !statusResetTask.isDone()) {
            statusResetTask.cancel(false);
            statusResetTask = null;
            LOG.debug("[TabStatus] Cancelled pending status reset task");
        }
        // Unregister the theme-change callback to prevent notifications to the disposed webview.
        // This fixes the "Cannot call JS function window.onIdeThemeChanged: disposed=true" warning
        // and ensures stale sessions don't interfere with theme updates for remaining windows.
        if (settingsHandler != null) {
            settingsHandler.dispose();
            settingsHandler = null;
        }
    }
}
