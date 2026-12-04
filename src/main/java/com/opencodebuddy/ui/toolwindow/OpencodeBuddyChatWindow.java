package com.opencodebuddy.ui.toolwindow;

import com.opencodebuddy.handler.core.HandlerContext;
import com.opencodebuddy.handler.history.HistoryHandler;
import com.opencodebuddy.handler.core.MessageDispatcher;
import com.opencodebuddy.handler.PermissionHandler;
import com.opencodebuddy.handler.TabSessionCommandHandler;
import com.opencodebuddy.handler.file.TabFileCommandHandler;
import com.opencodebuddy.provider.common.DaemonBridge;
import com.opencodebuddy.provider.opencode.OpenCodeSDKBridge;
import com.opencodebuddy.session.OpencodePermissionRegistry;
import com.opencodebuddy.session.OpencodeSession;
import com.opencodebuddy.session.SessionCallbackAdapter;
import com.opencodebuddy.session.SessionLifecycleManager;
import com.opencodebuddy.session.SessionState;
import com.opencodebuddy.session.StreamMessageCoalescer;
import com.opencodebuddy.tab.TabId;
import com.opencodebuddy.tab.TabCommand;
import com.opencodebuddy.tab.TabCommandRouter;
import com.opencodebuddy.tab.TabRecord;
import com.opencodebuddy.tab.TabRegistry;
import com.opencodebuddy.tab.TabSessionFactory;
import com.opencodebuddy.tab.TurnId;
import com.opencodebuddy.settings.OpenCodeBuddySettingsService;
import com.opencodebuddy.ui.ChatWindowDelegate;
import com.opencodebuddy.ui.EditorContextTracker;
import com.opencodebuddy.ui.SurfaceFrameFence;
import com.opencodebuddy.ui.WebviewInitializer;
import com.opencodebuddy.ui.WebviewWatchdog;
import com.opencodebuddy.ui.detached.DetachedChatFrame;
import com.opencodebuddy.ui.detached.DetachedWindowManager;
import com.opencodebuddy.util.HtmlLoader;
import com.opencodebuddy.util.JsUtils;
import com.opencodebuddy.util.ThemeConfigService;
import com.opencodebuddy.utils.PluginFileLogger;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentManager;
import com.intellij.ui.jcef.JBCefBrowser;
import com.intellij.util.Alarm;
import org.cef.browser.CefBrowser;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.HierarchyEvent;
import java.awt.event.HierarchyListener;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Chat window instance. Coordinates UI components, session management,
 * and message dispatching. One instance per tab.
 */
public class OpencodeBuddyChatWindow {

    private static final Logger LOG = Logger.getInstance(OpencodeBuddyChatWindow.class);

    /** The shape of a stable webview tab id. */
    private static final java.util.regex.Pattern TAB_ID_PATTERN =
            java.util.regex.Pattern.compile("^tab-[A-Za-z0-9-]+$");
    private final JPanel mainPanel;
    private final DaemonBridge daemonBridge;
    private final OpenCodeSDKBridge openCodeSDKBridge;
    private final Project project;
    private final OpenCodeBuddySettingsService settingsService;
    private final HtmlLoader htmlLoader;

    private Content parentContent;
    private String originalTabName;
    private String defaultTabName;
    private volatile JBCefBrowser browser;
    private final TabRegistry tabRegistry = new TabRegistry();
    private final TabSessionFactory tabSessionFactory;
    /** The request ids of the commands this window already ran. */
    private final com.opencodebuddy.handler.core.RequestIdLedger hostCommandIds =
            new com.opencodebuddy.handler.core.RequestIdLedger();
    /** The attachments each tab staged; released with the tab. */
    private final com.opencodebuddy.tab.TabAttachmentStore attachmentStore =
            new com.opencodebuddy.tab.TabAttachmentStore(
                    com.opencodebuddy.tab.TabAttachmentStore.defaultRoot());
    private final TabCommandRouter tabCommandRouter;
    /**
     * The tab-scoped session commands (fork / share / revert / compact).
     *
     * <p>They live on the router rather than the window dispatcher so the router
     * can resolve the sending tab and run each command on that tab's actor.</p>
     */
    private final TabSessionCommandHandler tabSessionCommands;
    /**
     * The tab-scoped "@" candidate command.
     *
     * <p>It resolves the directory from the requesting tab and asks opencode
     * (`fs.list` / `fs.find`); the answer is published as a {@code files.listed}
     * event addressed to that tab.</p>
     */
    private final TabFileCommandHandler tabFileCommands;
    /**
     * The single consumer of every tab's outbox.
     *
     * <p>It is owned by the window, not by a tab: tabs progress in parallel and
     * the pump is the only place that takes an item ({@code TabQueue.take}).</p>
     */
    private final com.opencodebuddy.tab.TabQueuePump tabQueuePump;
    private volatile String activeTabId = null;
    private final WebviewWatchdog webviewWatchdog;
    private volatile StreamMessageCoalescer streamCoalescer;

    private volatile boolean disposed = false;
    private volatile boolean initialized = false;
    private volatile boolean frontendReady = false;
    private final FrontendReadyTransitionTracker frontendReadyTransitions =
            new FrontendReadyTransitionTracker();
    private final SurfaceRefreshCoordinator surfaceRefreshCoordinator =
            new SurfaceRefreshCoordinator();
    private final SurfacePresentationCoordinator surfacePresentationCoordinator =
            new SurfacePresentationCoordinator();
    private static final int OSR_FRAME_FENCE_TIMEOUT_MS = 1000;
    private final SurfaceFrameFence surfaceFrameFence;
    private final Disposable surfaceRefreshAlarmDisposable =
            Disposer.newDisposable("ccgui-osr-frame-fence-timeout");
    private final Alarm surfaceRefreshAlarm =
            new Alarm(Alarm.ThreadToUse.SWING_THREAD, surfaceRefreshAlarmDisposable);
    private final SurfaceAttemptTimeoutOwner surfaceAttemptTimeoutOwner =
            new SurfaceAttemptTimeoutOwner();
    private final Map<SurfaceFrameFence.Attempt, SurfaceFrameFence.Attempt>
            surfaceDamageReplacementSources = new ConcurrentHashMap<>();
    private volatile int activePageGeneration;
    private final HierarchyListener surfaceRefreshHierarchyListener = this::handleSurfaceRefreshHierarchyChange;
    private final ComponentAdapter surfaceRefreshComponentListener = new ComponentAdapter() {
        @Override
        public void componentShown(ComponentEvent event) {
            resumePendingSurfaceWork("component_shown");
        }

        @Override
        public void componentResized(ComponentEvent event) {
            resumePendingSurfaceWork("component_resized");
        }
    };
    private final WindowAdapter surfaceRefreshWindowListener = new WindowAdapter() {
        @Override
        public void windowActivated(WindowEvent event) {
            resumePendingSurfaceWork("window_activated");
        }

        @Override
        public void windowDeiconified(WindowEvent event) {
            resumePendingSurfaceWork("window_deiconified");
        }
    };
    private Component observedBrowserComponent;
    private Component observedNativeSurfaceComponent;
    private Window observedSurfaceWindow;
    private volatile boolean hasEverBeenFrontendReady = false;
    private final PendingCodeSnippetBuffer pendingCodeSnippetBuffer = new PendingCodeSnippetBuffer();
    private final PendingFileReferencesBuffer pendingFileReferencesBuffer =
            new PendingFileReferencesBuffer();
    private volatile boolean slashCommandsFetched = false;
    /** 每个窗口只发起一次「从服务端重新同步会话」；失败收尾时会重置以允许再试。 */
    private final AtomicBoolean sessionResyncStarted = new AtomicBoolean(false);

    // Shared serializer for structured bridges (Gson instances are thread-safe).
    private static final Gson GSON = new Gson();

    // Daemon event listener for AI title forwarding. Held so it can be removed on dispose.
    private DaemonBridge.DaemonEventListener titleEventListener;
    private volatile int fetchedSlashCommandsCount = 0;

    // Theme-change callback handle for updating Swing component backgrounds (mainPanel, browser).
    // Separate from the SettingsHandler's JS-notification callback: this one ensures the Java-side
    // Swing containers repaint with the new theme color, not just the webview's CSS.
    private ThemeConfigService.RegisteredCallback swingThemeCallbackHandle;

    // Coalesces session_updated reloads. SessionState's message list is not
    // thread-safe and loadFromServer() runs async, so concurrent background-task
    // completions must not reload at the same time. Guarded by sessionReloadLock.
    private final Object sessionReloadLock = new Object();
    private boolean sessionReloadInFlight = false;
    private boolean sessionReloadPending = false;
    // A session_updated reload that arrived while a turn was streaming is parked
    // here and drained at stream end (onStreamEnded). See {@link DeferredReload}.
    private final DeferredReload deferredReload = new DeferredReload();
    // Backstop for the parked reload. onStreamEnded is the fast drain path, but it
    // is edge-triggered: a defer that lands just after the stream-end edge (a
    // cross-thread check-then-act between the daemon reader's isStreamActive() read
    // and the stream reader's streamActive=false + drain), or the LAST background
    // answer of a fan-out with no following stream end, would otherwise never be
    // drained — the answer stays invisible forever. This alarm re-checks after a
    // short delay and drains the parked reload the moment the stream is idle,
    // without ever reloading mid-stream. Pooled thread: draining kicks off an async
    // loadFromServer() that reads JSONL, so it must not run on the EDT.
    private static final int DEFERRED_RELOAD_SAFETY_DRAIN_MS = 500;
    private final Disposable safetyAlarmDisposable =
            Disposer.newDisposable("ccgui-deferred-reload-safety");
    private final Alarm deferredReloadSafetyAlarm =
            new Alarm(Alarm.ThreadToUse.POOLED_THREAD, safetyAlarmDisposable);

    private HandlerContext handlerContext;
    // volatile: assigned once on the EDT during init, then read lock-free from the JCEF UI thread
    // in handleJavaScriptMessage. The read can no longer piggyback on the host monitor's visibility
    // now that handleJavaScriptMessage is unsynchronized, so the field carries its own happens-before.
    private volatile MessageDispatcher messageDispatcher;
    /**
     * Serializes webview message dispatch against {@link #dispose()}; see
     * {@link MessageDispatchGate} for the lifecycle contract.
     */
    private final MessageDispatchGate dispatchGate = new MessageDispatchGate();
    private PermissionHandler permissionHandler;
    private HistoryHandler historyHandler;
    private final SessionLifecycleManager sessionLifecycleManager;
    private final WebviewEventQueue<JBCefBrowser> webviewEventQueue;
    private final com.opencodebuddy.tab.TabEventBus tabEventBus;

    // Delegates
    private WebviewInitializer webviewInitializer;
    private final EditorContextTracker editorContextTracker;
    private final ChatWindowDelegate chatWindowDelegate;
    // volatile: read from the daemon reader thread by the task_event listener
    // (titleEventListener), while reassigned on the EDT in setupSessionCallbacks.
    // Without volatile a session switch could publish a new adapter on the EDT
    // that the daemon thread never observes, so a late task_notification would
    // route to the deactivated adapter and be dropped - leaving the subagent
    // stuck on "running".
    private volatile SessionCallbackAdapter sessionCallbackAdapter;

    public OpencodeBuddyChatWindow(Project project) {
        this(project, false);
    }
    public OpencodeBuddyChatWindow(Project project, boolean skipRegister) {
        this.project = project;
        this.webviewEventQueue = new WebviewEventQueue<JBCefBrowser>(
                () -> this.browser,
                () -> this.disposed,
                this::executeQueuedWebviewScript
        );
        this.webviewEventQueue.setLaneResolver(this::resolveWebviewEventLane);
        this.webviewEventQueue.setActiveLaneSupplier(() -> {
            TabId active = tabRegistry.getActiveTabId();
            return active != null ? active.value() : null;
        });
        this.webviewEventQueue.setEpochResolver(lane -> {
            TabRecord record = tabRegistry.get(TabId.of(lane));
            return record != null ? record.getEpoch() : null;
        });
        this.webviewEventQueue.setSnapshotRequiredListener(this::onBridgeSnapshotRequired);
        this.tabEventBus = new com.opencodebuddy.tab.TabEventBus(event -> this.webviewEventQueue.enqueue(event));
        this.tabRegistry.setEventSink(this::publishTabEvent);

        this.tabSessionFactory = new TabSessionFactory(tabRegistry, new TabSessionFactory.Host() {
            @Override
            public OpencodeSession newSession(String cwd) {
                OpencodeSession session = new OpencodeSession(project, openCodeSDKBridge);
                if (cwd != null && !cwd.isBlank()) {
                    session.setCwd(cwd);
                }
                return session;
            }

            @Override
            public StreamMessageCoalescer newCoalescer(TabId tabId) {
                return createStreamCoalescer(tabId.value());
            }

            @Override
            public SessionCallbackAdapter newAdapter(TabId tabId, StreamMessageCoalescer coalescer) {
                return createCallbackAdapter(tabId.value(), coalescer);
            }
        });

        this.tabCommandRouter = new TabCommandRouter(tabRegistry);
        // Session commands are tab-scoped: the router resolves the sending tab
        // and the handler runs on that tab's actor, so a command can never act
        // on "the active tab" by accident. The context is supplied lazily
        // because the handler is built before ChatWindowDelegate exists.
        this.tabSessionCommands = new TabSessionCommandHandler(
                () -> this.handlerContext,
                this::bindForkedSession);
        tabCommandRouter.register("session.fork", tabSessionCommands::fork);
        tabCommandRouter.register("share_session", tabSessionCommands::share);
        tabCommandRouter.register("session.share", tabSessionCommands::share);
        tabCommandRouter.register("unshare_session", tabSessionCommands::unshare);
        tabCommandRouter.register("session.unshare", tabSessionCommands::unshare);
        tabCommandRouter.register("session.revert", tabSessionCommands::revert);
        tabCommandRouter.register("session.unrevert", tabSessionCommands::unrevert);
        tabCommandRouter.register("session.compact", tabSessionCommands::compact);
        // 磁盘分页：把该 tab 更早的一页历史前插到同一个会话。归属只看 tab
        // 自己绑定的会话，不看「当前活跃会话」。
        tabCommandRouter.register("session.loadEarlier", tabSessionCommands::loadEarlier);
        // "@" candidates: the router decides which tab asked, the handler reads
        // that tab's cwd and asks opencode for the listing.
        this.tabFileCommands = new TabFileCommandHandler(() -> this.handlerContext);
        tabCommandRouter.register("files.list", tabFileCommands::list);

        // One pump for the window; it never reads the active tab. Every item's
        // record names the tab and session it was frozen in.
        this.tabQueuePump = new com.opencodebuddy.tab.TabQueuePump(new com.opencodebuddy.tab.TabQueuePump.Host() {
            @Override
            public TabRecord getTab(String tabId) {
                return queueTab(tabId);
            }

            @Override
            public List<TabRecord> liveTabs() {
                return tabRegistry.liveTabs();
            }

            @Override
            public void publishQueue(TabRecord record) {
                publishQueueState(record);
            }

            @Override
            public void reportError(TabRecord record, String message) {
                reportQueueError(record, message);
            }

            @Override
            public boolean isDaemonAlive() {
                return daemonBridge != null && daemonBridge.isAlive();
            }

            @Override
            public boolean hasPendingPrompt(String tabId) {
                return permissionHandler != null && permissionHandler.hasPendingPrompt(tabId);
            }

            @Override
            public com.opencodebuddy.tab.TabQueuePump.Sender sender() {
                return OpencodeBuddyChatWindow.this::sendQueuedItem;
            }

            @Override
            public com.opencodebuddy.tab.TabQueuePump.Outcome executeCommand(
                    TabRecord record, com.opencodebuddy.tab.TabQueue.Item item) {
                return executeQueuedCommand(record, item);
            }
        });
        tabCommandRouter.register("queue.enqueue", this::handleQueueEnqueue);
        tabCommandRouter.register("queue.remove", this::handleQueueRemove);
        tabCommandRouter.register("queue.clear", this::handleQueueClear);
        tabCommandRouter.register("queue.resume", this::handleQueueResume);
        tabCommandRouter.register("tab.create", command -> {
            String tabIdStr = command.tabId().value();
            createSessionForTab(tabIdStr);
        });
        tabCommandRouter.register("tab.activate", command -> {
            String tabIdStr = command.tabId().value();
            activateTab(tabIdStr);
            TabRecord record = tabRegistry.get(command.tabId());
            if (record != null) {
                String title = record.getTitle();
                updateTabTitle(title != null && !title.isBlank() ? title : originalTabName);
            }
        });
        tabCommandRouter.register("tab.close", command -> closeSession(command.tabId().value()));
        // The view is behind: give it a full copy from the host's ledger.
        // Never re-read the engine here — the ledger is the authority.
        tabCommandRouter.register("transcript.request", command ->
                republishTranscript(command.tabId().value()));
        tabCommandRouter.register("tab.title.set", command -> {
            TabRecord record = tabRegistry.get(command.tabId());
            String title = command.string("title");
            if (record != null && !record.isClosed()) {
                // User rename: this is the only path that may make the title
                // authoritative over later engine titles.
                record.setUserTitle(title);
            }
            String currentActiveId = activeTabId;
            if (currentActiveId == null || command.tabId().value().equals(currentActiveId)) {
                updateTabTitle(title);
            }
        });
        // Deprecated: webview no longer sends tab.title.sync. Titles follow the
        // engine/server events or user renames (tab.title.set). Kept as a no-op
        // for backwards compatibility.
        tabCommandRouter.register("tab.title.sync", command -> { });
        String projectPath = project != null ? project.getBasePath() : null;
        this.daemonBridge = new DaemonBridge(
                com.opencodebuddy.bridge.NodeDetector.getInstance(),
                new com.opencodebuddy.bridge.BridgeDirectoryResolver(),
                new com.opencodebuddy.bridge.EnvironmentConfigurator(),
                env -> {
                    if (projectPath != null && !projectPath.isBlank()) {
                        env.put("IDEA_PROJECT_PATH", projectPath);
                        env.put("PROJECT_PATH", projectPath);
                    }
                });
        this.openCodeSDKBridge = new OpenCodeSDKBridge(daemonBridge, new com.google.gson.Gson());
        this.settingsService = new OpenCodeBuddySettingsService();
        this.htmlLoader = new HtmlLoader(getClass());
        this.mainPanel = new JPanel(new BorderLayout());
        this.surfaceFrameFence = new SurfaceFrameFence(new SurfaceFrameFence.Listener() {
            @Override
            public void onFirstFrameDrained(SurfaceFrameFence.Attempt attempt) {
                handleFirstOsrFrameDrained(attempt);
            }

            @Override
            public void onFinalFrameForwarded(SurfaceFrameFence.Attempt attempt) {
                handleFinalOsrFrameForwarded(attempt);
            }
        });

        this.mainPanel.setBackground(com.opencodebuddy.util.ThemeConfigService.getBackgroundColor());
        this.mainPanel.addHierarchyListener(surfaceRefreshHierarchyListener);

        this.streamCoalescer = new StreamMessageCoalescer(
                OpencodeBuddyChatWindow.this::publishTabEvent, new StreamMessageCoalescer.JsCallbackTarget() {
            @Override
            public JBCefBrowser getBrowser() {
                return browser;
            }

            @Override
            public boolean isDisposed() {
                return disposed;
            }

            @Override
            public HandlerContext getHandlerContext() {
                return handlerContext;
            }

            @Override
            public OpencodeSession getSession() {
                return OpencodeBuddyChatWindow.this.getSession();
            }

            @Override
            public void onStreamEnded() {
                OpencodeSession current = OpencodeBuddyChatWindow.this.getSession();
                if (current != null && shouldReconcileTranscriptAtStreamEnd(
                        current.getProvider(), current.getSessionId())) {
                    // Grok's live ACP stream can omit file-tool blocks that are present
                    // in chat_history.jsonl. Reuse the proven same-session reload path
                    // once the turn is idle so derived edit statistics use final data.
                    if (current.getState().getError() == null) {
                        OpencodeBuddyChatWindow.this.deferredReload.defer(current.getSessionId());
                    }
                }
                OpencodeBuddyChatWindow.this.drainDeferredReload();
            }
        });

        this.webviewWatchdog = new WebviewWatchdog(
                mainPanel,
                () -> browser,
                () -> webviewInitializer.reloadWebview("watchdog_reload"),
                () -> webviewInitializer.recreateWebview("watchdog_recreate"),
                () -> disposed,
                // The watchdog asks "is this webview busy", not "is the visible
                // session busy": IPC saturation comes from every session's deltas
                // because they all funnel through one WebviewEventQueue into one
                // renderer. Querying only the active session meant a background
                // turn could stall the renderer into a false 45s timeout and get
                // the whole webview reloaded, discarding every session's state.
                this::anySessionStreamActive,
                () -> frontendReady
        );

        OpencodeSession bootstrapSession = new OpencodeSession(project, openCodeSDKBridge);
        if (projectPath != null && !projectPath.isBlank()) {
            bootstrapSession.setCwd(projectPath);
        }
        // Each tab snapshots the global setting when it is created; a later
        // change to the global setting only reaches tabs created after it.
        tabRegistry.setAutoOpenFileDefault(this::readGlobalAutoOpenFileEnabled);
        TabRecord bootstrapRecord = tabRegistry.create(TabId.of("tab-1"), projectPath);
        bootstrapRecord.setProvisionalResources(bootstrapSession, null, null);
        tabRegistry.activate(bootstrapRecord.getTabId());

        this.chatWindowDelegate = new ChatWindowDelegate(createDelegateHost());
        chatWindowDelegate.loadPermissionModeFromSettings();
        chatWindowDelegate.loadNodePathFromSettings();
        chatWindowDelegate.syncActiveProvider();
        chatWindowDelegate.initializeHandlers();
        // A fresh window has no opencode session. The permission-service key is
        // a legacy file-IPC routing key, never a session identity.

        this.sessionLifecycleManager = new SessionLifecycleManager(new SessionLifecycleManager.SessionHost() {
            @Override
            public Project getProject() {
                return project;
            }

            @Override
            public OpenCodeSDKBridge getOpenCodeSDKBridge() {
                return openCodeSDKBridge;
            }

            @Override
            public OpencodeSession getSession() {
                return OpencodeBuddyChatWindow.this.getSession();
            }

            @Override
            public OpencodeSession getSession(String targetSessionId) {
                return OpencodeBuddyChatWindow.this.getSession(targetSessionId);
            }

            @Override
            public void publishTabEvent(com.opencodebuddy.tab.TabEvent event) {
                OpencodeBuddyChatWindow.this.publishTabEvent(event);
            }

            @Override
            public String findTabIdForSession(String sessionId) {
                return OpencodeBuddyChatWindow.this.findTabIdForSession(sessionId);
            }

            @Override
            public void setSession(OpencodeSession s) {
                setActiveSession(s);
            }

            @Override
            public void registerSession(String targetSessionId, OpencodeSession s, SessionCallbackAdapter adapter, StreamMessageCoalescer coalescer) {
                OpencodeBuddyChatWindow.this.registerSession(targetSessionId, s, adapter, coalescer);
            }

            @Override
            public void bindHistorySession(
                    String tabId,
                    String sessionId,
                    OpencodeSession session,
                    SessionCallbackAdapter adapter,
                    StreamMessageCoalescer coalescer
            ) {
                OpencodeBuddyChatWindow.this.bindHistorySession(
                        tabId, sessionId, session, adapter, coalescer, null);
            }

            @Override
            public void bindHistorySession(
                    String tabId,
                    String sessionId,
                    OpencodeSession session,
                    SessionCallbackAdapter adapter,
                    StreamMessageCoalescer coalescer,
                    String title
            ) {
                OpencodeBuddyChatWindow.this.bindHistorySession(
                        tabId, sessionId, session, adapter, coalescer, title);
            }

            @Override
            public void markHistoryLoaded(String sessionId) {
                OpencodeBuddyChatWindow.this.markHistoryLoaded(sessionId);
            }

            @Override
            public void closeSession(String targetSessionId) {
                OpencodeBuddyChatWindow.this.closeSession(targetSessionId);
            }

            @Override
            public HandlerContext getHandlerContext() {
                return handlerContext;
            }

            @Override
            public StreamMessageCoalescer getStreamCoalescer() {
                return streamCoalescer;
            }

            @Override
            public StreamMessageCoalescer getStreamCoalescer(String targetSessionId) {
                return OpencodeBuddyChatWindow.this.getStreamCoalescer(targetSessionId);
            }

            @Override
            public StreamMessageCoalescer createStreamCoalescer(String targetSessionId) {
                return OpencodeBuddyChatWindow.this.createStreamCoalescer(targetSessionId);
            }

            @Override
            public SessionCallbackAdapter createCallbackAdapter(String targetSessionId, StreamMessageCoalescer coalescer) {
                return OpencodeBuddyChatWindow.this.createCallbackAdapter(targetSessionId, coalescer);
            }

            @Override
            public void clearPendingPermissionRequests() {
                permissionHandler.clearPendingRequests();
            }

            @Override
            public void callJavaScript(String fn, String... args) {
                OpencodeBuddyChatWindow.this.callJavaScript(fn, args);
            }

            @Override
            public boolean isDisposed() {
                return disposed;
            }

            @Override
            public JBCefBrowser getBrowser() {
                return browser;
            }

            @Override
            public void setupSessionCallbacks() {
                OpencodeBuddyChatWindow.this.setupSessionCallbacks();
            }

            @Override
            public void invalidateSessionCallbacks() {
                if (sessionCallbackAdapter != null) {
                    sessionCallbackAdapter.deactivate();
                }
            }

            @Override
            public void setSlashCommandsFetched(boolean fetched) {
                slashCommandsFetched = fetched;
            }

            @Override
            public void setFetchedSlashCommandsCount(int count) {
                fetchedSlashCommandsCount = count;
            }
        });

        this.editorContextTracker = new EditorContextTracker(project, new EditorContextTracker.ContextCallback() {
            @Override
            public void addSelectionInfo(String info) {
                callJavaScript("addSelectionInfo", info);
            }

            @Override
            public void clearSelectionInfo() {
                callJavaScript("clearSelectionInfo");
            }
        });
        editorContextTracker.registerListeners();

        // Register a Swing-level theme change callback to update the background color of
        // mainPanel and the browser component when the IDE theme changes. This ensures
        // Java-side containers repaint with the correct color, complementing the webview's
        // CSS theme update (handled by SettingsHandler). Fixes issue #1586.
        swingThemeCallbackHandle = ThemeConfigService.registerThemeChangeListener(themeConfig -> {
            ApplicationManager.getApplication().invokeLater(() -> {
                if (disposed) {
                    return;
                }
                Color bgColor = ThemeConfigService.getBackgroundColor();
                mainPanel.setBackground(bgColor);
                JBCefBrowser currentBrowser = browser;
                if (currentBrowser != null) {
                    try {
                        java.awt.Component browserComp = currentBrowser.getComponent();
                        if (browserComp != null) {
                            browserComp.setBackground(bgColor);
                        }
                    } catch (Exception | LinkageError e) {
                        LOG.debug("Failed to update browser component background on theme change: " + e.getMessage());
                    }
                }
                mainPanel.repaint();
            });
        }, true);

        this.webviewInitializer = new WebviewInitializer(createWebviewHost());

        setupSessionCallbacks();
        initializeSessionInfo();

        // Delay JCEF browser creation to avoid service initialization conflicts
        // during JBCefApp$Holder class init (ProxyMigrationService dependency).
        // Operations that depend on browser readiness are also deferred.
        ToolWindowManager.getInstance(this.project).invokeLater(() -> {
            if (!this.disposed) {
                this.webviewInitializer.createUIComponents();
                this.initialized = true;
                LOG.info("Window instance fully initialized, project: " + this.project.getName());
            }
        });

        if (!skipRegister) {
            registerInstance();
        }
        chatWindowDelegate.initializeStatusBar();
    }

    // ==================== Public API ====================

    public void setParentContent(Content content) {
        if (this.parentContent != null && this.parentContent != content) {
            OpencodeBuddyToolWindow.unregisterContentMapping(this.parentContent);
            LOG.debug("[MultiTab] Unregistered old Content -> OpencodeBuddyChatWindow mapping");
        }

        this.parentContent = content;
        if (content != null) {
            OpencodeBuddyToolWindow.registerContentMapping(content, this);
            LOG.debug("[MultiTab] Registered Content -> OpencodeBuddyChatWindow mapping for: " + content.getDisplayName());

            if (this.defaultTabName == null && content.getDisplayName() != null) {
                String name = content.getDisplayName();
                this.defaultTabName = name.endsWith("...") ? name.substring(0, name.length() - 3) : name;
            }

            if (this.originalTabName == null) {
                String displayName = content.getDisplayName();
                this.originalTabName = displayName.endsWith("...")
                        ? displayName.substring(0, displayName.length() - 3)
                        : displayName;
                LOG.debug("[TabLoading] Auto-initialized original tab name: " + this.originalTabName);
            }

        }
    }

    public void setOriginalTabName(String name) {
        String cleaned = (name != null && name.endsWith("..."))
                ? name.substring(0, name.length() - 3)
                : name;
        this.originalTabName = cleaned;
        if (this.defaultTabName == null && cleaned != null) {
            this.defaultTabName = cleaned;
        }
        LOG.debug("[TabLoading] Set original tab name: " + this.originalTabName);
    }

    /**
     * Updates the tab display title to reflect the conversation's active title.
     * Passing an empty or null title resets the tab display name back to the default tab name.
     */
    public void updateTabTitle(String rawTitle) {
        if (disposed) {
            return;
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            if (disposed) {
                return;
            }
            if (rawTitle == null || rawTitle.trim().isEmpty()) {
                return;
            }

            String title = rawTitle.replaceAll("[\\r\\n]+", " ").trim();
            this.originalTabName = title;

            // 1. 同步 Content 标签页显示名称
            if (parentContent != null) {
                parentContent.setDisplayName(title);
                parentContent.setDescription(title);
            }

            // 2. 同步 IDE ToolWindow 顶栏 Header 标题
            ToolWindow toolWindow = ToolWindowManager.getInstance(project)
                    .getToolWindow(OpencodeBuddyToolWindow.TOOL_WINDOW_ID);
            if (toolWindow != null) {
                toolWindow.setTitle(title);
            }

            // 3. 同步独立浮动窗口标题（若当前处于浮动模式）
            DetachedChatFrame detachedFrame = DetachedWindowManager.getDetachedFrame(project, this);
            if (detachedFrame != null) {
                detachedFrame.setTitle(OpencodeBuddyToolWindow.TOOL_WINDOW_DISPLAY_NAME + " - " + title);
            }

            LOG.debug("[TabTitle] Updated window title to: " + title);
        });
    }

    public boolean isDisposed() {
        return disposed;
    }

    public boolean isInitialized() {
        return initialized;
    }

    public Content getParentContent() {
        return parentContent;
    }

    private boolean isActiveContent() {
        Content content = parentContent;
        ContentManager contentManager = content == null ? null : content.getManager();
        if (contentManager != null && contentManager.getIndexOfContent(content) >= 0) {
            return contentManager.getSelectedContent() == content;
        }
        DetachedChatFrame detachedFrame = DetachedWindowManager.getDetachedFrame(project, this);
        return detachedFrame == null || detachedFrame.isActive();
    }

    private void activateContent() {
        Runnable activation = () -> {
            if (disposed) {
                return;
            }
            Content content = parentContent;
            ContentManager contentManager = content == null ? null : content.getManager();
            if (contentManager != null && contentManager.getIndexOfContent(content) >= 0) {
                contentManager.setSelectedContent(content);
                ToolWindow toolWindow = ToolWindowManager.getInstance(project)
                        .getToolWindow(OpencodeBuddyToolWindow.TOOL_WINDOW_ID);
                if (toolWindow != null
                        && toolWindow.getContentManager() == contentManager
                        && !toolWindow.isActive()) {
                    toolWindow.activate(null);
                }
                return;
            }
            DetachedChatFrame detachedFrame = DetachedWindowManager.getDetachedFrame(project, this);
            if (detachedFrame != null) {
                detachedFrame.setVisible(true);
                detachedFrame.toFront();
                detachedFrame.requestFocus();
            }
        };
        if (SwingUtilities.isEventDispatchThread()) {
            activation.run();
        } else {
            ApplicationManager.getApplication().invokeLater(activation);
        }
    }

    public JPanel getContent() {
        return mainPanel;
    }

    /**
     * Whether any session hosted by this window is currently streaming.
     *
     * <p>The active session is only one of them: switching tabs never interrupts
     * a background turn, so deltas keep flowing for it. Every delta is pushed
     * through the same {@code WebviewEventQueue} into the same renderer, which
     * means renderer stalls are a property of the window, not of the visible
     * session.</p>
     */
    boolean anySessionStreamActive() {
        for (TabRecord record : tabRegistry.liveTabs()) {
            StreamMessageCoalescer coalescer = record.getCoalescer();
            if (coalescer != null && coalescer.isStreamActive()) {
                return true;
            }
        }
        StreamMessageCoalescer active = streamCoalescer;
        return active != null && active.isStreamActive();
    }

    /**
     * Restore the native JCEF surface after this content tab becomes active again.
     * Reloading is intentionally avoided so the tab keeps its in-memory React state.
     */
    public void onTabActivated() {
        Runnable repaint = () -> {
            if (disposed || !isSelectedContent()) {
                return;
            }
            webviewWatchdog.markTabActivated();
            webviewInitializer.onTabActivated();
            JBCefBrowser currentBrowser = browser;
            TabActivationSurfaceAction action = decideTabActivationSurfaceAction(
                    currentBrowser != null,
                    currentBrowser != null && currentBrowser.isOffScreenRendering(),
                    hasCurrentUnpublishedPublication());
            switch (action) {
                case PUBLISH_PENDING:
                    tryConsumePendingSurfaceRefresh("tab_activated");
                    break;
                case PRESENT_CACHED:
                    requestCachedSurfacePresentation(currentBrowser);
                    tryConsumeCachedSurfacePresentation("tab_activated");
                    break;
                case WINDOWED_REFRESH:
                    // Windowed JCEF keeps the established activation repaint path. It does not
                    // participate in the OSR publication fence or its sentinel pulse.
                    requestCurrentWindowedSurfaceRefresh("tab_activated");
                    publishTabEvent(com.opencodebuddy.tab.TabEvent.of("tab.activated").build());
                    break;
                default:
                    break;
            }
        };

        // selectionChanged runs before ContentManager fully remaps the heavyweight
        // JCEF child. Waiting one EDT turn is essential for empty tabs because they
        // have no later DOM update that would incidentally repaint the native surface.
        ApplicationManager.getApplication().invokeLater(repaint);
    }

    /** Selects publication, cached presentation, or the legacy windowed activation path. */
    static TabActivationSurfaceAction decideTabActivationSurfaceAction(
            boolean browserAvailable,
            boolean offScreenRendering,
            boolean publicationOutstanding
    ) {
        if (!browserAvailable) {
            return TabActivationSurfaceAction.NONE;
        }
        if (!offScreenRendering) {
            return TabActivationSurfaceAction.WINDOWED_REFRESH;
        }
        return publicationOutstanding
                ? TabActivationSurfaceAction.PUBLISH_PENDING
                : TabActivationSurfaceAction.PRESENT_CACHED;
    }

    private boolean refreshCurrentWebviewSurface(JBCefBrowser expectedBrowser) {
        if (expectedBrowser == null || browser != expectedBrowser) {
            return false;
        }

        try {
            return refreshActivatedWebview(
                    mainPanel,
                    expectedBrowser.getComponent(),
                    expectedBrowser.getCefBrowser(),
                    expectedBrowser.isOffScreenRendering(),
                    () -> { }
            );
        } catch (Exception | LinkageError e) {
            LOG.warn("Failed to refresh active JCEF tab: " + e.getMessage(), e);
            return false;
        } finally {
            if (!disposed && browser == expectedBrowser) {
                rebindNativeSurfaceComponent(getNativeSurfaceComponent(expectedBrowser));
            }
        }
    }

    private void requestSurfaceRefresh(
            JBCefBrowser expectedBrowser,
            long readyEpoch,
            long contentRevision,
            String reason
    ) {
        if (expectedBrowser == null) {
            return;
        }
        if (expectedBrowser.isOffScreenRendering()) {
            surfaceFrameFence.request(
                    expectedBrowser,
                    expectedBrowser.getCefBrowser(),
                    activePageGeneration,
                    readyEpoch,
                    contentRevision,
                    reason);
        } else {
            surfaceRefreshCoordinator.request(expectedBrowser, readyEpoch, reason);
        }
    }

    private void requestCurrentWindowedSurfaceRefresh(String reason) {
        JBCefBrowser currentBrowser = browser;
        if (disposed || !frontendReady || currentBrowser == null
                || currentBrowser.isOffScreenRendering()) {
            return;
        }
        requestSurfaceRefresh(
                currentBrowser, frontendReadyTransitions.currentEpoch(), 0L, reason);
        tryConsumePendingSurfaceRefresh(reason);
    }

    private void tryConsumePendingSurfaceRefresh(String trigger) {
        tryConsumePendingSurfaceRefresh(trigger, null);
    }

    private boolean tryConsumePendingSurfaceRefresh(
            String trigger,
            SurfaceFrameFence.Attempt replacementSource
    ) {
        if (!SwingUtilities.isEventDispatchThread()) {
            ApplicationManager.getApplication().invokeLater(
                    () -> tryConsumePendingSurfaceRefresh(trigger, replacementSource));
            return false;
        }
        if (disposed) {
            surfaceRefreshCoordinator.invalidate();
            cancelScheduledOsrSurfaceRefresh();
            return false;
        }

        rebindSurfaceRefreshWindow();
        JBCefBrowser currentBrowser = browser;
        long currentReadyEpoch = frontendReadyTransitions.currentEpoch();
        if (currentBrowser != null && currentBrowser.isOffScreenRendering()) {
            return tryArmOsrSurfaceRefresh(
                    currentBrowser, currentReadyEpoch, trigger, replacementSource);
        }
        String pendingReason = surfaceRefreshCoordinator.pendingReason();
        boolean consumed = surfaceRefreshCoordinator.tryConsume(
                currentBrowser,
                currentReadyEpoch,
                () -> isSurfaceRefreshEligible(currentBrowser),
                () -> refreshCurrentWebviewSurface(currentBrowser));
        if (consumed) {
            LOG.info("[WebviewSurface] Consumed pending surface refresh"
                    + ", reason=" + pendingReason
                    + ", trigger=" + trigger
                    + ", project=" + project.getName());
        }
        return consumed;
    }

    private void resumePendingSurfaceWork(String trigger) {
        tryConsumePendingSurfaceRefresh(trigger);
        if (!hasCurrentUnpublishedPublication()) {
            tryConsumeCachedSurfacePresentation(trigger);
        }
    }

    private boolean hasCurrentUnpublishedPublication() {
        JBCefBrowser currentBrowser = browser;
        if (currentBrowser == null) {
            return false;
        }
        long readyEpoch = frontendReadyTransitions.currentEpoch();
        if (currentBrowser.isOffScreenRendering()) {
            try {
                return surfaceFrameFence.hasUnpublishedFor(
                        currentBrowser,
                        currentBrowser.getCefBrowser(),
                        activePageGeneration,
                        readyEpoch);
            } catch (Exception | LinkageError e) {
                return false;
            }
        }
        return surfaceRefreshCoordinator.hasPendingFor(currentBrowser, readyEpoch);
    }

    private void requestCachedSurfacePresentation(JBCefBrowser expectedBrowser) {
        if (disposed || !frontendReady || expectedBrowser == null
                || browser != expectedBrowser || !expectedBrowser.isOffScreenRendering()) {
            return;
        }
        try {
            surfacePresentationCoordinator.request(
                    expectedBrowser,
                    expectedBrowser.getCefBrowser(),
                    activePageGeneration,
                    frontendReadyTransitions.currentEpoch());
        } catch (Exception | LinkageError e) {
            LOG.debug("Cannot queue cached OSR presentation without a live browser", e);
        }
    }

    private boolean tryConsumeCachedSurfacePresentation(String trigger) {
        if (!SwingUtilities.isEventDispatchThread()) {
            ApplicationManager.getApplication().invokeLater(
                    () -> tryConsumeCachedSurfacePresentation(trigger));
            return false;
        }
        if (disposed) {
            surfacePresentationCoordinator.invalidate();
            return false;
        }
        JBCefBrowser currentBrowser = browser;
        if (currentBrowser == null || !currentBrowser.isOffScreenRendering()) {
            return false;
        }
        CefBrowser currentCefBrowser;
        try {
            currentCefBrowser = currentBrowser.getCefBrowser();
        } catch (Exception | LinkageError e) {
            return false;
        }
        boolean presented = surfacePresentationCoordinator.tryConsume(
                currentBrowser,
                currentCefBrowser,
                activePageGeneration,
                frontendReadyTransitions.currentEpoch(),
                () -> isSurfaceRefreshEligible(currentBrowser),
                () -> forceOsrSurfacePaint(
                        mainPanel,
                        currentBrowser.getComponent(),
                        getNativeSurfaceComponent(currentBrowser)));
        if (presented) {
            LOG.info("[WebviewSurface] Presented cached OSR surface"
                    + ", trigger=" + trigger
                    + ", project=" + project.getName());
        }
        return presented;
    }

    private boolean tryArmOsrSurfaceRefresh(
            JBCefBrowser expectedBrowser,
            long readyEpoch,
            String trigger,
            SurfaceFrameFence.Attempt replacementSource
    ) {
        if (!isSurfaceRefreshEligible(expectedBrowser)) {
            return false;
        }
        // Native rendering handles resizing and surface refresh smoothly.
        // Avoid artificial frame fence or damage pulse that causes viewport tearing on resize.
        refreshCurrentWebviewSurface(expectedBrowser);
        return true;
    }

    private boolean isCurrentOsrSurfaceRefresh(SurfaceFrameFence.Attempt attempt) {
        return !disposed
                && attempt != null
                && browser == attempt.browser()
                && activePageGeneration == attempt.pageGeneration()
                && frontendReadyTransitions.isCurrentReady(attempt.readyEpoch())
                && surfaceFrameFence.isActive(attempt);
    }

    /**
     * Advances the native paint fence only after the exact frontend token confirms its DOM
     * mutation. This callback may arrive off the EDT, while SurfaceFrameFence serializes the
     * state transition against CEF OnPaint callbacks.
     */
    private void onSurfaceDamageApplied(String token, String phaseName, boolean applied) {
        SurfaceFrameFence.Attempt attempt = surfaceFrameFence.activeAttempt();
        if (attempt == null || !surfaceDamageToken(attempt).equals(token)) {
            return;
        }
        SurfaceFrameFence.DamagePhase phase;
        try {
            phase = SurfaceFrameFence.DamagePhase.valueOf(phaseName);
        } catch (IllegalArgumentException | NullPointerException e) {
            return;
        }
        if (!applied) {
            ApplicationManager.getApplication().invokeLater(() -> {
                if (surfaceFrameFence.isActive(attempt)) {
                    releaseOsrAttempt(attempt, "frontend_phase_rejected_" + phaseName);
                }
            });
            return;
        }
        if (!surfaceFrameFence.acknowledgePhaseApplied(attempt, phase)) {
            return;
        }
        if (phase == SurfaceFrameFence.DamagePhase.A) {
            surfaceDamageReplacementSources.remove(attempt);
        }
        LOG.info("[WebviewSurface] Frontend applied OSR damage phase"
                + ", phase=" + phase
                + ", serial=" + attempt.serial()
                + ", attempt=" + attempt.attemptId()
                + ", project=" + project.getName());
        if (phase == SurfaceFrameFence.DamagePhase.B) {
            ApplicationManager.getApplication().invokeLater(() -> {
                if (!isCurrentOsrSurfaceRefresh(attempt)) {
                    return;
                }
                if (!scheduleOsrFrameFenceTimeout(attempt)) {
                    releaseOsrAttempt(attempt, "final_timeout_owner_conflict");
                }
            });
        }
    }

    private void handleFirstOsrFrameDrained(SurfaceFrameFence.Attempt attempt) {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (!isCurrentOsrSurfaceRefresh(attempt)
                    || !isSurfaceRefreshEligible(attempt.browser())) {
                releaseOsrAttempt(attempt, "first_frame_ineligible");
                return;
            }
            if (!surfaceFrameFence.beginPhaseBApply(attempt)) {
                releaseOsrAttempt(attempt, "phase_b_gate_rejected");
                return;
            }
            if (!scheduleOsrFrameFenceTimeout(attempt)) {
                releaseOsrAttempt(attempt, "phase_b_timeout_owner_conflict");
                return;
            }
            triggerSurfaceDamage(attempt, "phaseB");
            LOG.info("[WebviewSurface] Drained phase-A OSR frame and requested phase-B damage"
                    + ", serial=" + attempt.serial()
                    + ", attempt=" + attempt.attemptId()
                    + ", project=" + project.getName());
        });
    }

    private void handleFinalOsrFrameForwarded(SurfaceFrameFence.Attempt attempt) {
        ApplicationManager.getApplication().invokeLater(() -> {
            boolean painted = false;
            boolean completed = false;
            boolean newerPending = false;
            try {
                if (!isCurrentOsrSurfaceRefresh(attempt)
                        || !isSurfaceRefreshEligible(attempt.browser())) {
                    return;
                }
                Component nativeComponent = getNativeSurfaceComponent(attempt.browser());
                painted = forceOsrSurfacePaint(
                        mainPanel, attempt.browser().getComponent(), nativeComponent);
                completed = painted && surfaceFrameFence.complete(attempt);
                if (completed) {
                    cancelOsrTimeoutIfOwned(attempt);
                    surfacePresentationCoordinator.invalidate();
                    newerPending = surfaceFrameFence.hasPending();
                    if (!newerPending) {
                        finishSurfaceDamage(attempt);
                    }
                    LOG.info("[WebviewSurface] Published final OSR full frame"
                            + ", serial=" + attempt.serial()
                            + ", attempt=" + attempt.attemptId()
                            + ", reason=" + attempt.reason()
                            + ", project=" + project.getName());
                }
            } catch (Exception | LinkageError e) {
                LOG.warn("Failed to publish final OSR frame: " + e.getMessage(), e);
            } finally {
                if (!painted && surfaceFrameFence.isActive(attempt)) {
                    releaseOsrAttempt(attempt, "final_paint_ineligible");
                }
            }
            if (completed && newerPending) {
                boolean handedOff = tryConsumePendingSurfaceRefresh(
                        "previous_frame_completed", attempt);
                if (!handedOff) {
                    finishSurfaceDamage(attempt);
                }
            }
        });
    }

    private void releaseTimedOutOsrAttempt(SurfaceFrameFence.Attempt attempt) {
        SurfaceFrameFence.ReleaseResult result =
                surfaceFrameFence.releaseAttempt(attempt);
        if (result.released()) {
            LOG.info("[WebviewSurface] OSR frame fence timed out; pending retained"
                    + ", serial=" + attempt.serial()
                    + ", attempt=" + attempt.attemptId()
                    + ", newerPending=" + result.newerPending()
                    + ", project=" + project.getName());
        }
        handOffOrCancelSurfaceDamage(
                result, attempt, "frame_fence_timeout_handoff");
    }

    private void releaseOsrAttempt(SurfaceFrameFence.Attempt attempt, String reason) {
        SurfaceFrameFence.ReleaseResult result =
                surfaceFrameFence.releaseAttempt(attempt);
        if (result.released()) {
            cancelOsrTimeoutIfOwned(attempt);
            LOG.info("[WebviewSurface] Released OSR frame-fence attempt"
                    + ", serial=" + attempt.serial()
                    + ", attempt=" + attempt.attemptId()
                    + ", reason=" + reason
                    + ", project=" + project.getName());
        }
        handOffOrCancelSurfaceDamage(
                result, attempt, "frame_fence_release_handoff");
    }

    private void handOffOrCancelSurfaceDamage(
            SurfaceFrameFence.ReleaseResult result,
            SurfaceFrameFence.Attempt releasedAttempt,
            String trigger
    ) {
        if (!result.released()) {
            return;
        }
        SurfaceFrameFence.Attempt frontendOwner =
                surfaceDamageReplacementSources.remove(releasedAttempt);
        if (frontendOwner == null) {
            frontendOwner = releasedAttempt;
        }
        AtomicBoolean armed = new AtomicBoolean(false);
        SurfaceFrameFence.Attempt replacementSource = frontendOwner;
        boolean handoffClaimed = result.handOffNewer(() -> armed.set(
                tryConsumePendingSurfaceRefresh(trigger, replacementSource)));
        if (!handoffClaimed || !armed.get()) {
            cancelSurfaceDamage(releasedAttempt, frontendOwner);
        }
    }

    private boolean scheduleOsrFrameFenceTimeout(SurfaceFrameFence.Attempt attempt) {
        SurfaceTimeoutTask timeoutTask = new SurfaceTimeoutTask(attempt);
        SurfaceAttemptTimeoutOwner.InstallResult installResult =
                surfaceAttemptTimeoutOwner.install(attempt, timeoutTask);
        if (!installResult.accepted()) {
            LOG.warn("Refusing to replace OSR timeout owned by another attempt"
                    + ", serial=" + attempt.serial()
                    + ", attempt=" + attempt.attemptId());
            return false;
        }
        if (installResult.previousTask() != null) {
            surfaceRefreshAlarm.cancelRequest(installResult.previousTask());
        }
        surfaceRefreshAlarm.addRequest(timeoutTask, OSR_FRAME_FENCE_TIMEOUT_MS);
        return true;
    }

    private void cancelOsrTimeoutIfOwned(SurfaceFrameFence.Attempt attempt) {
        Runnable timeoutTask = surfaceAttemptTimeoutOwner.remove(attempt);
        if (timeoutTask != null) {
            surfaceRefreshAlarm.cancelRequest(timeoutTask);
        }
    }

    private void triggerSurfaceDamage(SurfaceFrameFence.Attempt attempt, String phase) {
        String functionName = "phaseA".equals(phase)
                ? "window.__ccguiSurfaceDamagePhaseA"
                : "window.__ccguiSurfaceDamagePhaseB";
        callSurfaceDamageFunction(functionName, attempt);
    }

    private void replaceSurfaceDamage(
            SurfaceFrameFence.Attempt previousAttempt,
            SurfaceFrameFence.Attempt nextAttempt
    ) {
        callSurfaceDamageFunction(
                "window.__ccguiSurfaceDamageReplace",
                nextAttempt,
                true,
                surfaceDamageToken(previousAttempt),
                surfaceDamageToken(nextAttempt));
    }

    private void finishSurfaceDamage(SurfaceFrameFence.Attempt attempt) {
        callSurfaceDamageFunction("window.__ccguiSurfaceDamageFinish", attempt);
    }

    private void cancelSurfaceDamage(SurfaceFrameFence.Attempt attempt) {
        cancelSurfaceDamage(attempt, surfaceDamageReplacementSources.remove(attempt));
    }

    private void cancelSurfaceDamage(
            SurfaceFrameFence.Attempt attempt,
            SurfaceFrameFence.Attempt predecessor
    ) {
        String predecessorToken = predecessor == null
                ? ""
                : surfaceDamageToken(predecessor);
        callSurfaceDamageFunction(
                "window.__ccguiSurfaceDamageCancel",
                attempt,
                false,
                surfaceDamageToken(attempt),
                predecessorToken);
    }

    private void callSurfaceDamageFunction(
            String functionName,
            SurfaceFrameFence.Attempt attempt
    ) {
        callSurfaceDamageFunction(
                functionName,
                attempt,
                true,
                surfaceDamageToken(attempt));
    }

    private void callSurfaceDamageFunction(
            String functionName,
            SurfaceFrameFence.Attempt attempt,
            boolean requireCurrentGeneration,
            String... arguments
    ) {
        JBCefBrowser expectedBrowser = attempt.browser();
        Runnable invocation = () -> {
            if (disposed
                    || browser != expectedBrowser
                    || (requireCurrentGeneration
                    && activePageGeneration != attempt.pageGeneration())) {
                return;
            }
            try {
                CefBrowser expectedCefBrowser = attempt.cefBrowser();
                if (expectedBrowser.getCefBrowser() != expectedCefBrowser) {
                    return;
                }
                StringBuilder argumentScript = new StringBuilder();
                for (int index = 0; index < arguments.length; index++) {
                    if (index > 0) {
                        argumentScript.append(',');
                    }
                    argumentScript.append('\'')
                            .append(arguments[index])
                            .append('\'');
                }
                String script = "(function(){try{if(typeof " + functionName
                        + "==='function'){" + functionName + "(" + argumentScript
                        + ");}}catch(e){console.error('[WebviewSurface] pulse failed',e);}})();";
                expectedCefBrowser.executeJavaScript(script, expectedCefBrowser.getURL(), 0);
            } catch (Exception | LinkageError e) {
                LOG.warn("Failed to execute OSR surface-damage phase", e);
            }
        };
        if (SwingUtilities.isEventDispatchThread()) {
            invocation.run();
        } else {
            ApplicationManager.getApplication().invokeLater(invocation);
        }
    }

    private static String surfaceDamageToken(SurfaceFrameFence.Attempt attempt) {
        return attempt.pageGeneration()
                + ":" + attempt.readyEpoch()
                + ":" + attempt.serial()
                + ":" + attempt.attemptId();
    }

    private void cancelScheduledOsrSurfaceRefresh() {
        SurfaceFrameFence.Attempt activeAttempt = surfaceFrameFence.activeAttempt();
        if (activeAttempt != null) {
            cancelSurfaceDamage(activeAttempt);
        }
        surfaceDamageReplacementSources.clear();
        surfaceFrameFence.invalidate();
        surfacePresentationCoordinator.invalidate();
        surfaceAttemptTimeoutOwner.clear();
        surfaceRefreshAlarm.cancelAllRequests();
    }

    private boolean isSurfaceRefreshEligible(JBCefBrowser expectedBrowser) {
        if (disposed || expectedBrowser == null || browser != expectedBrowser || !isWebviewActive()) {
            return false;
        }
        Component browserComponent = expectedBrowser.getComponent();
        Component nativeComponent = getNativeSurfaceComponent(expectedBrowser);
        rebindNativeSurfaceComponent(nativeComponent);
        Window rootWindow = SwingUtilities.getWindowAncestor(mainPanel);
        boolean rootIconified = rootWindow instanceof Frame
                && ((((Frame) rootWindow).getExtendedState() & Frame.ICONIFIED) != 0);
        return isSurfaceRefreshEligible(
                mainPanel.isShowing(),
                browserComponent.isShowing(),
                browserComponent.isDisplayable(),
                nativeComponent != null && nativeComponent.isShowing(),
                nativeComponent != null && nativeComponent.isDisplayable(),
                rootWindow != null && rootWindow.isShowing(),
                rootIconified,
                nativeComponent == null ? 0 : nativeComponent.getWidth(),
                nativeComponent == null ? 0 : nativeComponent.getHeight());
    }

    static boolean isSurfaceRefreshEligible(
            boolean mainPanelShowing,
            boolean browserShowing,
            boolean browserDisplayable,
            boolean nativeSurfaceShowing,
            boolean nativeSurfaceDisplayable,
            boolean rootWindowShowing,
            boolean rootWindowIconified,
            int nativeSurfaceWidth,
            int nativeSurfaceHeight
    ) {
        return mainPanelShowing
                && browserShowing
                && browserDisplayable
                && nativeSurfaceShowing
                && nativeSurfaceDisplayable
                && rootWindowShowing
                && !rootWindowIconified
                && nativeSurfaceWidth > 0
                && nativeSurfaceHeight > 0;
    }

    private void handleSurfaceRefreshHierarchyChange(HierarchyEvent event) {
        long relevantChanges = HierarchyEvent.PARENT_CHANGED
                | HierarchyEvent.DISPLAYABILITY_CHANGED
                | HierarchyEvent.SHOWING_CHANGED;
        if ((event.getChangeFlags() & relevantChanges) == 0) {
            return;
        }
        rebindSurfaceRefreshWindow();
        if (mainPanel.isShowing()) {
            resumePendingSurfaceWork("hierarchy_showing");
        }
    }

    private void rebindSurfaceRefreshWindow() {
        Window nextWindow = SwingUtilities.getWindowAncestor(mainPanel);
        if (observedSurfaceWindow == nextWindow) {
            return;
        }
        if (observedSurfaceWindow != null) {
            observedSurfaceWindow.removeWindowListener(surfaceRefreshWindowListener);
        }
        observedSurfaceWindow = nextWindow;
        if (observedSurfaceWindow != null) {
            observedSurfaceWindow.addWindowListener(surfaceRefreshWindowListener);
        }
    }

    private void replaceBrowser(JBCefBrowser nextBrowser) {
        if (browser == nextBrowser) {
            return;
        }
        if (observedBrowserComponent != null) {
            observedBrowserComponent.removeComponentListener(surfaceRefreshComponentListener);
        }
        observedBrowserComponent = null;
        rebindNativeSurfaceComponent(null);
        cancelScheduledOsrSurfaceRefresh();
        surfaceRefreshCoordinator.invalidate();
        browser = nextBrowser;
        if (webviewEventQueue != null) {
            webviewEventQueue.browserChanged();
        }
        if (nextBrowser != null) {
            observedBrowserComponent = nextBrowser.getComponent();
            observedBrowserComponent.addComponentListener(surfaceRefreshComponentListener);
            rebindNativeSurfaceComponent(getNativeSurfaceComponent(nextBrowser));
        }
        rebindSurfaceRefreshWindow();
    }

    private Component getNativeSurfaceComponent(JBCefBrowser expectedBrowser) {
        if (expectedBrowser == null) {
            return null;
        }
        try {
            CefBrowser cefBrowser = expectedBrowser.getCefBrowser();
            return cefBrowser == null ? null : cefBrowser.getUIComponent();
        } catch (Exception | LinkageError e) {
            LOG.debug("Native JCEF surface is not available yet: " + e.getMessage());
            return null;
        }
    }

    private void rebindNativeSurfaceComponent(Component nextComponent) {
        if (observedNativeSurfaceComponent == nextComponent) {
            return;
        }
        if (observedNativeSurfaceComponent != null) {
            if (observedNativeSurfaceComponent != observedBrowserComponent) {
                observedNativeSurfaceComponent.removeComponentListener(surfaceRefreshComponentListener);
            }
            observedNativeSurfaceComponent.removeHierarchyListener(surfaceRefreshHierarchyListener);
        }
        observedNativeSurfaceComponent = nextComponent;
        if (observedNativeSurfaceComponent != null) {
            if (observedNativeSurfaceComponent != observedBrowserComponent) {
                observedNativeSurfaceComponent.addComponentListener(surfaceRefreshComponentListener);
            }
            observedNativeSurfaceComponent.addHierarchyListener(surfaceRefreshHierarchyListener);
        }
    }

    private boolean isSelectedContent() {
        Content content = parentContent;
        ContentManager contentManager = content == null ? null : content.getManager();
        return contentManager != null && contentManager.getSelectedContent() == content;
    }

    private boolean isWebviewActive() {
        Content content = parentContent;
        ContentManager contentManager = content == null ? null : content.getManager();
        boolean managedContent = contentManager != null && contentManager.getIndexOfContent(content) >= 0;
        boolean selectedContent = managedContent && contentManager.getSelectedContent() == content;
        DetachedChatFrame detachedFrame = DetachedWindowManager.getDetachedFrame(project, this);
        return resolveWebviewActive(
                managedContent,
                selectedContent,
                detachedFrame != null,
                detachedFrame != null && detachedFrame.isVisible());
    }

    static boolean resolveWebviewActive(
            boolean managedContent,
            boolean selectedContent,
            boolean detachedWindowPresent,
            boolean detachedWindowVisible
    ) {
        if (managedContent) {
            return selectedContent;
        }
        return !detachedWindowPresent || detachedWindowVisible;
    }

    static boolean refreshActivatedWebview(
            JPanel mainPanel,
            JComponent browserComponent,
            CefBrowser cefBrowser,
            boolean offScreenRendering,
            Runnable frontendRepaint
    ) {
        mainPanel.revalidate();
        mainPanel.repaint();
        browserComponent.revalidate();
        browserComponent.repaint();

        boolean nativeRefreshPerformed = false;
        try {
            Component nativeComponent = cefBrowser.getUIComponent();
            if (nativeComponent != null) {
                Rectangle currentBounds = nativeComponent.getBounds();
                LOG.info("[WebviewSurface] Reapplying "
                        + (offScreenRendering ? "OSR" : "windowed")
                        + " native bounds"
                        + ", component=" + nativeComponent.getClass().getName()
                        + ", showing=" + nativeComponent.isShowing()
                        + ", displayable=" + nativeComponent.isDisplayable()
                        + ", bounds=" + currentBounds);
                if (nativeComponent.isShowing()
                        && nativeComponent.isDisplayable()
                        && currentBounds.width > 0
                        && currentBounds.height > 0) {
                    // Both JBCefOsrComponent and CefBrowserWr override the Swing bounds
                    // lifecycle. Reapplying the current bounds intentionally follows the
                    // same resize scheduling path as a real layout or window resize.
                    nativeComponent.setBounds(currentBounds);
                    if (offScreenRendering) {
                        // JBCefOsrComponent normally schedules this through its
                        // reshape() alarm. Calling it explicitly makes the bounded
                        // recovery independent from an already-coalesced resize.
                        cefBrowser.wasResized(0, 0);
                    }
                    nativeRefreshPerformed = true;
                }
                if (!nativeRefreshPerformed) {
                    return false;
                }
                nativeComponent.revalidate();
                Container parent = nativeComponent.getParent();
                if (parent != null) {
                    parent.validate();
                    parent.repaint();
                }
                nativeComponent.repaint();
            }
            cefBrowser.notifyScreenInfoChanged();
        } finally {
            frontendRepaint.run();
        }
        return nativeRefreshPerformed;
    }

    static boolean forceOsrSurfacePaint(
            JPanel mainPanel,
            JComponent browserComponent,
            Component nativeComponent
    ) {
        if (!(nativeComponent instanceof JComponent)
                || !nativeComponent.isShowing()
                || !nativeComponent.isDisplayable()
                || nativeComponent.getWidth() <= 0
                || nativeComponent.getHeight() <= 0) {
            return false;
        }

        JComponent nativeSurface = (JComponent) nativeComponent;
        mainPanel.revalidate();
        browserComponent.revalidate();
        nativeSurface.revalidate();
        RepaintManager.currentManager(nativeSurface).markCompletelyDirty(nativeSurface);
        browserComponent.repaint();
        nativeSurface.repaint();
        nativeSurface.paintImmediately(
                0, 0, nativeSurface.getWidth(), nativeSurface.getHeight());
        return true;
    }

    public OpenCodeSDKBridge getOpenCodeSDKBridge() {
        return openCodeSDKBridge;
    }

    public DaemonBridge getDaemonBridge() {
        return daemonBridge;
    }

    /**
     * Get the project associated with this chat window.
     *
     * @return the current project.
     */
    public Project getProject() {
        return this.project;
    }

    /**
     * Canonical session of the active tab, derived from the registry rather
     * than a second mutable field.
     */
    public String getActiveSessionId() {
        TabId id = tabRegistry.getActiveTabId();
        TabRecord record = id != null ? tabRegistry.get(id) : null;
        return record != null ? record.getSessionIdString() : null;
    }

    /**
     * Rebuild payload for a webview reload. Carries stable tab ids so the
     * webview restores the same tabs (and the same active tab) instead of
     * inventing new ids from session ids.
     */
    public String buildTabResyncPayload() {
        JsonObject payload = new JsonObject();
        payload.addProperty("v", 2);
        TabId active = tabRegistry.getActiveTabId();
        if (active != null) {
            payload.addProperty("activeTabId", active.value());
        }
        JsonArray tabs = new JsonArray();
        for (com.opencodebuddy.tab.TabSnapshot snapshot : tabRegistry.snapshots()) {
            tabs.add(snapshot.toJson());
        }
        payload.add("tabs", tabs);
        return payload.toString();
    }

    /**
     * Hand an attachment to the tab that owns it.
     *
     * <p>The bytes are written into the tab's own directory; the send path
     * reads them back from there. The attachment disappears with the tab.</p>
     */
    public String stageAttachment(
            String tabId,
            String attachmentId,
            String fileName,
            String mediaType,
            String base64Data
    ) {
        if (tabId == null || tabId.isBlank()) {
            return base64Data;
        }
        TabRecord record = tabRegistry.get(TabId.of(tabId));
        if (record == null) {
            return base64Data;
        }
        com.opencodebuddy.tab.TabAttachmentStore.Staged staged = record.getAttachments()
                .stage(attachmentId, fileName, mediaType, base64Data);
        if (staged == null) {
            return base64Data;
        }
        String data = record.getAttachments().readData(attachmentId);
        return data != null ? data : base64Data;
    }

    /** Open an upload in the tab's own directory; returns the file path. */
    public String prepareAttachment(
            String tabId,
            String attachmentId,
            String fileName,
            String mediaType,
            long expectedSize
    ) {
        TabRecord record = tabId == null ? null : tabRegistry.get(TabId.of(tabId));
        if (record == null || record.isClosed()) {
            return null;
        }
        com.opencodebuddy.tab.TabAttachmentStore.Staged staged = record.getAttachments()
                .prepare(attachmentId, fileName, mediaType, expectedSize);
        return staged != null ? staged.path().toString() : null;
    }

    /** Append a chunk; returns the bytes written so far, or -1. */
    public long appendAttachment(String tabId, String attachmentId, long offset, String base64Chunk) {
        TabRecord record = tabId == null ? null : tabRegistry.get(TabId.of(tabId));
        if (record == null || record.isClosed()) {
            return -1L;
        }
        com.opencodebuddy.tab.TabAttachmentStore.Staged staged = record.getAttachments()
                .append(attachmentId, offset, base64Chunk);
        return staged != null ? staged.size() : -1L;
    }

    /** Finish an upload. */
    public boolean completeAttachment(String tabId, String attachmentId) {
        TabRecord record = tabId == null ? null : tabRegistry.get(TabId.of(tabId));
        if (record == null || record.isClosed()) {
            return false;
        }
        return record.getAttachments().complete(attachmentId) != null;
    }

    /** Drop an unfinished upload. */
    public void abortAttachment(String tabId, String attachmentId) {
        TabRecord record = tabId == null ? null : tabRegistry.get(TabId.of(tabId));
        if (record != null) {
            record.getAttachments().abort(attachmentId);
        }
    }

    /** The bytes of a finished upload, or null. */
    public String readStagedAttachment(String tabId, String attachmentId) {
        TabRecord record = tabId == null ? null : tabRegistry.get(TabId.of(tabId));
        return record != null ? record.getAttachments().readData(attachmentId) : null;
    }

    public void releaseTabAttachments(String tabId) {
        if (tabId == null || tabId.isBlank()) {
            return;
        }
        TabRecord record = tabRegistry.get(TabId.of(tabId));
        if (record != null) {
            record.getAttachments().release();
        }
    }

    /** Drop exactly one delivered attachment of a tab. */
    public void releaseAttachment(String tabId, String attachmentId) {
        TabRecord record = queueTab(tabId);
        if (record != null) {
            record.getAttachments().release(attachmentId);
        }
    }

    // ==================== Host-owned per-tab queue ====================

    /** A live record by tab id, or {@code null} for an unknown/malformed id. */
    private TabRecord queueTab(String tabId) {
        if (tabId == null || tabId.isBlank()) {
            return null;
        }
        try {
            return tabRegistry.get(TabId.of(tabId));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Push the tab's outbox projection to the webview.
     *
     * <p>The event is addressed to the tab, so a background tab keeps its own
     * queue and badge; the active tab's queue is what the composer renders.</p>
     */
    private void publishQueueState(TabRecord record) {
        if (record == null) {
            return;
        }
        String tabId = record.getTabId().value();
        String sessionId = record.getSessionIdString();
        com.opencodebuddy.tab.TabEvent.Builder builder = com.opencodebuddy.tab.TabEvent
                .of("tab.queue.changed")
                .tab(tabId)
                .session(sessionId)
                .field("tabId", tabId);
        if (sessionId != null) {
            builder.field("sessionId", sessionId);
        }
        for (java.util.Map.Entry<String, com.google.gson.JsonElement> entry
                : record.getQueue().toJson().entrySet()) {
            builder.field(entry.getKey(), entry.getValue());
        }
        publishTabEvent(builder.build());
    }

    /** Report a queue problem to the tab that owns the item. */
    private void reportQueueError(TabRecord record, String message) {
        if (record == null || message == null || message.isBlank()) {
            return;
        }
        // `data` (not `message`) keeps the legacy string contract: the
        // dispatcher unwraps a single `{ data: string }` payload, so the
        // webview's `addErrorMessage` receives text instead of an object.
        publishTabEvent(com.opencodebuddy.tab.TabEvent.of("message.error")
                .tab(record.getTabId().value())
                .session(record.getSessionIdString())
                .field("data", message)
                .build());
    }

    /**
     * Hand one frozen item to the normal {@code session.send} path.
     *
     * <p>The send goes through {@link MessageDispatcher} so the attachment
     * materialization, the model/permission settings and the session-mismatch
     * guard of {@code SessionHandler} are exactly the ones a direct send
     * uses.</p>
     */
    private com.opencodebuddy.tab.TabQueuePump.Outcome sendQueuedItem(
            String tabId, JsonObject payload, String requestId) {
        MessageDispatcher dispatcher = this.messageDispatcher;
        if (dispatcher == null) {
            return com.opencodebuddy.tab.TabQueuePump.Outcome.refused(
                    "SENDER_NOT_READY", "发送通道未就绪，排队消息已保留。");
        }
        try {
            boolean handled = dispatcher.dispatch("session.send", payload.toString());
            if (!handled) {
                return com.opencodebuddy.tab.TabQueuePump.Outcome.refused(
                        "NO_HANDLER", "发送通道未就绪，排队消息已保留。");
            }
        } catch (RuntimeException e) {
            LOG.warn("[queue] send failed tab=" + tabId + " item=" + requestId, e);
            return com.opencodebuddy.tab.TabQueuePump.Outcome.refused(
                    "SEND_FAILED", "发送失败: " + e.getMessage());
        }
        return com.opencodebuddy.tab.TabQueuePump.Outcome.accepted();
    }

    /**
     * Execute one queued session command through the same handler a direct
     * {@code session.*} command uses.
     *
     * <p>The item stays in flight until the handler publishes its own result
     * event, so a queued prompt cannot overtake it.</p>
     */
    private com.opencodebuddy.tab.TabQueuePump.Outcome executeQueuedCommand(
            TabRecord record, com.opencodebuddy.tab.TabQueue.Item item) {
        if (record == null || item == null || item.command == null) {
            return com.opencodebuddy.tab.TabQueuePump.Outcome.refused(
                    "NOT_COMMAND", "排队项不是命令");
        }
        JsonObject payload = new JsonObject();
        if ("/undo".equals(item.command)
                && item.commandArgs != null
                && item.commandArgs.messageId() != null
                && !item.commandArgs.messageId().isBlank()) {
            payload.addProperty("messageId", item.commandArgs.messageId());
        }
        if ("/fork".equals(item.command)) {
            payload.addProperty("sourceTabId", record.getTabId().value());
            String targetTabId = item.commandArgs != null ? item.commandArgs.targetTabId() : null;
            payload.addProperty("targetTabId",
                    targetTabId != null && !targetTabId.isBlank()
                            ? targetTabId
                            : "tab-fork-" + item.id);
        }
        if ("/compact".equals(item.command) && item.model != null && !item.model.isBlank()) {
            // The model was frozen when the command was queued.
            payload.addProperty("model", item.model);
        }

        String type = switch (item.command) {
            case "/compact" -> "session.compact";
            case "/undo" -> "session.revert";
            case "/redo" -> "session.unrevert";
            case "/fork" -> "session.fork";
            case "/share" -> "session.share";
            case "/unshare" -> "session.unshare";
            default -> null;
        };
        if (type == null) {
            return com.opencodebuddy.tab.TabQueuePump.Outcome.refused(
                    "UNKNOWN_COMMAND", "不支持的命令：" + item.command);
        }

        TabCommand tabCommand = TabCommand.of(record.getTabId().value(), type, item.id, payload);
        switch (item.command) {
            case "/compact" -> tabSessionCommands.compact(tabCommand);
            case "/undo" -> tabSessionCommands.revert(tabCommand);
            case "/redo" -> tabSessionCommands.unrevert(tabCommand);
            case "/fork" -> tabSessionCommands.fork(tabCommand);
            case "/share" -> tabSessionCommands.share(tabCommand);
            case "/unshare" -> tabSessionCommands.unshare(tabCommand);
            default -> {
                return com.opencodebuddy.tab.TabQueuePump.Outcome.refused(
                        "UNKNOWN_COMMAND", "不支持的命令：" + item.command);
            }
        }
        return com.opencodebuddy.tab.TabQueuePump.Outcome.accepted();
    }
    private void handleQueueEnqueue(TabCommand command) {
        TabRecord record = tabRegistry.get(command.tabId());
        if (record == null || record.isClosed()) {
            return;
        }
        JsonObject itemJson = command.payload().has("item") && command.payload().get("item").isJsonObject()
                ? command.payload().getAsJsonObject("item")
                : null;
        if (itemJson == null) {
            reportQueueError(record, "排队消息格式不正确");
            return;
        }
        com.opencodebuddy.tab.TabQueue.Item item = parseQueueItem(record, itemJson);
        if (item == null) {
            reportQueueError(record, "排队消息格式不正确");
            return;
        }
        com.opencodebuddy.tab.TabQueue.EnqueueResult result = tabQueuePump.enqueue(record, item);
        if (!result.ok()) {
            reportQueueError(record, "无法排队：" + result.reason());
        }
    }

    private void handleQueueRemove(TabCommand command) {
        TabRecord record = tabRegistry.get(command.tabId());
        if (record == null) {
            return;
        }
        String itemId = command.string("itemId");
        if (itemId == null || itemId.isBlank()) {
            return;
        }
        com.opencodebuddy.tab.TabQueue.Item dropped = null;
        for (com.opencodebuddy.tab.TabQueue.Item queued : record.getQueue().items()) {
            if (itemId.equals(queued.id)) {
                dropped = queued;
                break;
            }
        }
        tabQueuePump.remove(record, itemId);
        if (dropped != null) {
            releaseQueueAttachments(record, List.of(dropped));
        }
    }

    private void handleQueueClear(TabCommand command) {
        TabRecord record = tabRegistry.get(command.tabId());
        if (record == null) {
            return;
        }
        List<com.opencodebuddy.tab.TabQueue.Item> dropped = record.getQueue().items();
        tabQueuePump.clear(record);
        releaseQueueAttachments(record, dropped);
    }

    private void handleQueueResume(TabCommand command) {
        TabRecord record = tabRegistry.get(command.tabId());
        if (record != null) {
            tabQueuePump.resume(record);
        }
    }

    /**
     * Pause a tab's outbox because the user stopped its turn.
     *
     * <p>The queue is kept: the user may resume it explicitly. A stop never
     * moves an item to another tab.</p>
     */
    public void pauseTabQueue(String tabId) {
        TabRecord record = queueTab(tabId);
        if (record != null) {
            tabQueuePump.pause(record);
        }
    }

    /** Restore every tab's queue projection after a view rebuild. */
    public void publishAllQueues() {
        if (tabQueuePump != null) {
            tabQueuePump.publishAll();
        }
    }

    /** Drop the uploaded bytes of items that will never be sent. */
    private void releaseQueueAttachments(
            TabRecord record, List<com.opencodebuddy.tab.TabQueue.Item> items) {
        if (record == null || items == null || items.isEmpty()) {
            return;
        }
        for (com.opencodebuddy.tab.TabQueue.Item item : items) {
            for (com.opencodebuddy.tab.TabQueue.Attachment attachment : item.attachments) {
                record.getAttachments().release(attachment.attachmentId());
            }
        }
    }

    /**
     * Parse the webview's frozen item.
     *
     * <p>The origin session and epoch are stamped here, from the tab the
     * command named — never from "the active tab".</p>
     */
    private com.opencodebuddy.tab.TabQueue.Item parseQueueItem(TabRecord record, JsonObject json) {
        String id = stringOrNull(json, "id");
        if (id == null || id.isBlank()) {
            return null;
        }
        List<com.opencodebuddy.tab.TabQueue.Attachment> attachments = new java.util.ArrayList<>();
        if (json.has("attachments") && json.get("attachments").isJsonArray()) {
            for (com.google.gson.JsonElement element : json.getAsJsonArray("attachments")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject attachment = element.getAsJsonObject();
                String attachmentId = stringOrNull(attachment, "attachmentId");
                if (attachmentId == null || attachmentId.isBlank()) {
                    continue;
                }
                attachments.add(new com.opencodebuddy.tab.TabQueue.Attachment(
                        attachmentId,
                        stringOrNull(attachment, "fileName"),
                        stringOrNull(attachment, "mediaType")));
            }
        }
        List<com.opencodebuddy.tab.TabQueue.FileTag> fileTags = new java.util.ArrayList<>();
        if (json.has("fileTags") && json.get("fileTags").isJsonArray()) {
            for (com.google.gson.JsonElement element : json.getAsJsonArray("fileTags")) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject tag = element.getAsJsonObject();
                String absolutePath = stringOrNull(tag, "absolutePath");
                if (absolutePath == null || absolutePath.isBlank()) {
                    continue;
                }
                String displayPath = stringOrNull(tag, "displayPath");
                fileTags.add(new com.opencodebuddy.tab.TabQueue.FileTag(
                        displayPath != null ? displayPath : absolutePath, absolutePath));
            }
        }
        long createdAt = 0L;
        if (json.has("createdAt") && json.get("createdAt").isJsonPrimitive()) {
            try {
                createdAt = json.get("createdAt").getAsLong();
            } catch (RuntimeException ignored) {
                createdAt = 0L;
            }
        }
        String command = stringOrNull(json, "command");
        if (command != null && !com.opencodebuddy.tab.TabQueue.isCommand(command)) {
            // Never let an arbitrary string be dispatched as a session command.
            return null;
        }
        String commandMessageId = null;
        String commandTargetTabId = null;
        if (json.has("commandArgs") && json.get("commandArgs").isJsonObject()) {
            JsonObject args = json.getAsJsonObject("commandArgs");
            commandMessageId = stringOrNull(args, "messageId");
            commandTargetTabId = stringOrNull(args, "targetTabId");
        }
        com.opencodebuddy.tab.TabQueue.CommandArgs commandArgs =
                commandMessageId != null || commandTargetTabId != null
                        ? new com.opencodebuddy.tab.TabQueue.CommandArgs(commandMessageId, commandTargetTabId)
                        : com.opencodebuddy.tab.TabQueue.CommandArgs.NONE;
        return new com.opencodebuddy.tab.TabQueue.Item(
                id,
                stringOrNull(json, "text"),
                command,
                commandArgs,
                fileTags,
                attachments,
                stringOrNull(json, "permissionMode"),
                stringOrNull(json, "model"),
                stringOrNull(json, "reasoningEffort"),
                record.getSessionIdString(),
                record.getEpoch(),
                createdAt);
    }

    private static String stringOrNull(JsonObject json, String key) {
        if (json == null || !json.has(key) || json.get(key).isJsonNull()) {
            return null;
        }
        com.google.gson.JsonElement element = json.get(key);
        return element.isJsonPrimitive() ? element.getAsString() : null;
    }

    /**
     * Bind a forked session to the tab the webview reserved for it.
     *
     * <p>The fork lands in its own tab: the tab record is created, a session
     * object is opened for the canonical id, and the registry binds the two.
     * The source tab is not touched at all.</p>
     */
    public void bindForkedSession(String targetTabId, String canonicalSessionId) {
        if (targetTabId == null || targetTabId.isBlank()
                || canonicalSessionId == null || canonicalSessionId.isBlank()) {
            LOG.warn("[Tab] cannot bind a fork without a target tab and a session id");
            return;
        }
        TabId tab = TabId.of(targetTabId);
        String cwd = project != null ? project.getBasePath() : null;
        TabRecord record = tabRegistry.get(tab);
        if (record != null && record.getSessionId() != null) {
            // The tab already has a session: a fork never replaces one.
            LOG.info("[Tab] fork target " + targetTabId + " is already bound; ignoring");
            return;
        }

        TabRecord boundRecord = tabSessionFactory.attachSession(tab, canonicalSessionId, cwd, s -> {
            if (cwd != null && !cwd.isBlank()) {
                s.setCwd(cwd);
            }
        });
        OpencodeSession session = boundRecord.getSession();
        SessionCallbackAdapter adapter = boundRecord.getAdapter();
        StreamMessageCoalescer coalescer = boundRecord.getCoalescer();

        registerSession(canonicalSessionId, session, adapter, coalescer);
        if (handlerContext != null) {
            handlerContext.registerSession(canonicalSessionId, session);
        }
        bindSessionSink(canonicalSessionId, session);
        LOG.info("[Tab] fork bound " + targetTabId + " -> " + canonicalSessionId);
    }

    /**
     * The daemon restarted: sweep the tabs whose queues waited for it.
     *
     * <p>Items are kept through a daemon death. The pump only runs when it is
     * nudged, so a background tab with no further traffic would otherwise keep
     * its queue forever.</p>
     */
    public void onDaemonReadyDrainQueues() {
        if (tabQueuePump == null) {
            return;
        }
        tabQueuePump.drainAll();
    }

    /**
     * Settle every streaming tab after the daemon died.
     *
     * <p>The daemon is gone: its turns cannot finish, so the host ends them
     * with an explicit terminal. Without it a tab keeps spinning until the
     * user reloads the window.</p>
     */
    public void settleStreamingTabsOnDaemonRestart() {
        // The in-flight queue item was already accepted by the server; its turn
        // died with the daemon. Pending items stay queued. This also covers a
        // tab that never reached STREAMING, whose in-flight item would
        // otherwise wait forever.
        tabQueuePump.onDaemonDied();
        for (TabRecord record : tabRegistry.liveTabs()) {
            if (!record.isStreaming()) {
                continue;
            }
            String sessionId = record.getSessionIdString();
            String tabId = record.getTabId().value();
            publishTabEvent(com.opencodebuddy.tab.TabEvent.of("turn.ended")
                    .session(sessionId)
                    .tab(tabId)
                    .field("reason", "daemon_restart")
                    .build());
            publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.loading")
                    .session(sessionId)
                    .tab(tabId)
                    .field("loading", false)
                    .build());
            tabRegistry.markStreaming(TabId.of(tabId), false);
            LOG.info("[Tab] settled the streaming turn of " + tabId + " (daemon restart)");
        }
    }

    /**
     * Publish one named event to the webview.
     *
     * <p>Every session-level event leaves the host through here: the event
     * carries its tab, session and content by name, and the scheduler puts it
     * in that tab's lane.</p>
     */
    public void publishTabEvent(com.opencodebuddy.tab.TabEvent event) {
        if (event == null) {
            return;
        }
        // One choke point for identity: the session↔tab binding belongs to the
        // host, not to whichever adapter carried the event (it can be stale
        // after a rebind or a fork). Re-address to the owning tab so the
        // webview can route by tab id alone; a session no tab claims keeps the
        // tab the publisher named, and a tab-less event stays tab-less.
        com.opencodebuddy.tab.TabEvent addressed = event;
        String eventSessionId = event.getSessionId();
        if (eventSessionId != null && !eventSessionId.isBlank()) {
            String ownerTabId = findTabIdForSession(eventSessionId);
            if (ownerTabId != null && !ownerTabId.isBlank()) {
                addressed = event.withTabId(ownerTabId);
            }
        }
        // A title belongs to the session, not to whichever adapter happened to
        // carry it. Re-address to the tab that actually holds the session and
        // apply it to the host record here: the IDE tab must update from the
        // event itself, not from a React effect that may be a frame behind.
        if ("tab.title.changed".equals(event.getType())) {
            addressed = applyTitleEvent(addressed);
        }
        applyQueueLifecycle(addressed);
        recordTabMetrics(addressed);
        tabEventBus.publish(addressed);
        maybeLogBridgeMetrics();
    }

    /**
     * The queue consumes the same terminal signals the view does.
     *
     * <p>{@code turn.settled}/{@code turn.ended} consume the in-flight item;
     * {@code session.loading=false} is only a "maybe idle" nudge;
     * {@code command.rejected} releases an item whose send never started, so a
     * rejected request cannot leave the pump waiting forever.</p>
     */
    private void applyQueueLifecycle(com.opencodebuddy.tab.TabEvent event) {
        if (tabQueuePump == null || event == null) {
            return;
        }
        TabRecord record = queueTab(event.getTabId());
        if (record == null) {
            return;
        }
        String type = event.getType();
        if ("turn.settled".equals(type) || "turn.ended".equals(type)) {
            tabQueuePump.onTabSettled(record);
            return;
        }
        if ("session.loading".equals(type)) {
            if (Boolean.FALSE.equals(event.getPayload().get("loading"))) {
                tabQueuePump.onTabIdle(record);
            }
            return;
        }
        if ("command.rejected".equals(type)) {
            Object requestId = event.getPayload().get("requestId");
            Object message = event.getPayload().get("message");
            if (requestId instanceof String id && !id.isBlank()) {
                tabQueuePump.onSendRejected(record, id, message instanceof String text ? text : null);
            }
            return;
        }

        // Queued session commands end on their own result event, not on a turn
        // settlement. A result without our request id is not ours: replay and
        // direct header actions publish the same types.
        Object requestIdValue = event.getPayload().get("requestId");
        String requestId = requestIdValue instanceof String id && !id.isBlank() ? id : null;
        Object dataValue = event.getPayload().get("data");
        Object errorValue = event.getPayload().get("error");
        String failure = errorValue instanceof String error && !error.isBlank()
                ? error
                : dataValue instanceof String text && !text.isBlank() ? text : null;
        switch (type) {
            case "session.compact.done" -> tabQueuePump.onCommandSettled(
                    record, java.util.Set.of("/compact"), requestId, true, null);
            case "session.compact.failed" -> tabQueuePump.onCommandSettled(
                    record, java.util.Set.of("/compact"), requestId, false, failure);
            case "revert.changed" -> tabQueuePump.onCommandSettled(
                    record, java.util.Set.of("/undo", "/redo"), requestId, true, null);
            case "session.revert.failed" -> tabQueuePump.onCommandSettled(
                    record, java.util.Set.of("/undo", "/redo"), requestId, false, failure);
            case "session.fork.bound" -> {
                Object sourceValue = event.getPayload().get("sourceTabId");
                TabRecord sourceRecord = sourceValue instanceof String sourceId && !sourceId.isBlank()
                        ? queueTab(sourceId)
                        : record;
                if (sourceRecord != null) {
                    tabQueuePump.onCommandSettled(
                            sourceRecord, java.util.Set.of("/fork"), requestId, true, null);
                }
            }
            case "session.fork.failed" -> tabQueuePump.onCommandSettled(
                    record, java.util.Set.of("/fork"), requestId, false, failure);
            case "session.share.done" -> tabQueuePump.onCommandSettled(
                    record, java.util.Set.of("/share"), requestId, true, null);
            case "session.share.failed" -> tabQueuePump.onCommandSettled(
                    record, java.util.Set.of("/share"), requestId, false, failure);
            case "session.unshare.done" -> tabQueuePump.onCommandSettled(
                    record, java.util.Set.of("/unshare"), requestId, true, null);
            case "session.unshare.failed" -> tabQueuePump.onCommandSettled(
                    record, java.util.Set.of("/unshare"), requestId, false, failure);
            default -> {
            }
        }
    }

    /**
     * Apply an engine title to the tab that owns {@code event.sessionId}.
     *
     * <p>{@link TabRecord#setTitle(String)} is the AUTO path: it ignores the
     * title when the user renamed the tab, so a late event can never undo a
     * user's name. The webview still receives the same event; the host record
     * and the IDE tab are updated here so they do not depend on the webview
     * echoing the title back.</p>
     */
    private com.opencodebuddy.tab.TabEvent applyTitleEvent(com.opencodebuddy.tab.TabEvent event) {
        String sessionId = event.getSessionId();
        Object rawTitle = event.getPayload().get("title");
        if (sessionId == null || sessionId.isBlank() || !(rawTitle instanceof String)) {
            return event;
        }
        String title = ((String) rawTitle).replaceAll("[\\r\\n]+", " ").trim();
        if (title.isEmpty()) {
            return event;
        }
        // The engine's placeholder means "not named yet": keep the localized
        // label instead of painting a timestamp on the tab.
        if (com.opencodebuddy.session.SessionTitles.isEnginePlaceholder(title)) {
            return event;
        }
        String ownerTabId = findTabIdForSession(sessionId);
        com.opencodebuddy.tab.TabEvent addressed = ownerTabId != null && !ownerTabId.isBlank()
                ? event.withTabId(ownerTabId)
                : event;
        String tabId = addressed.getTabId();
        if (tabId == null || tabId.isBlank()) {
            return addressed;
        }
        TabRecord record = tabRegistry.get(TabId.of(tabId));
        if (record == null || record.isClosed()) {
            return addressed;
        }
        record.setTitle(title);
        if (tabId.equals(activeTabId)) {
            updateTabTitle(record.getTitle());
        }
        return addressed;
    }

    /** Track per-tab sequence and turn duration for the diagnostics report. */
    private void recordTabMetrics(com.opencodebuddy.tab.TabEvent event) {
        String tabId = event.getTabId();
        if (tabId == null || tabId.isBlank()) {
            return;
        }
        TabRecord record = tabRegistry.get(TabId.of(tabId));
        if (record == null) {
            return;
        }
        if (event.getSeq() != null) {
            record.observeSeq(event.getSeq());
        }
        if ("turn.started".equals(event.getType())) {
            record.markTurnStarted();
        } else if ("turn.ended".equals(event.getType())) {
            record.markTurnEnded();
        }
    }

    private volatile long lastBridgeMetricsLogAt;

    /**
     * Write the bridge and per-tab metrics to the diagnostics log.
     *
     * <p>Throttled: the report exists for a human reading the log after the
     * fact, so one line per half minute is enough — and it must never become the
     * reason a delta is late.</p>
     */
    private void maybeLogBridgeMetrics() {
        long now = System.currentTimeMillis();
        if (now - lastBridgeMetricsLogAt < 30_000L) {
            return;
        }
        lastBridgeMetricsLogAt = now;
        StringBuilder report = new StringBuilder("[metrics] ").append(webviewEventQueue.metrics());
        for (TabRecord record : tabRegistry.liveTabs()) {
            report.append(" | ").append(record.metricsLine());
        }
        PluginFileLogger.throttled("INFO", "METRICS", "bridge", report.toString(), 30_000L);
        LOG.debug(report.toString());
    }

    /**
     * The tab that owns a canonical session id.
     *
     * <p>Per-tab events (prompts, status) need the tab as well as the session:
     * the tab is what the webview routes by.</p>
     */
    public String findTabIdForSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        TabRecord record = tabRegistry.findBySession(sessionId);
        return record != null ? record.getTabId().value() : null;
    }

    public String getSessionId() {
        OpencodeSession active = getSession();
        return active != null ? active.getSessionId() : null;
    }

    /**
     * Returns the provider this tab is currently using ("claude" or "codex").
     * Used by NodeProcessRegistry to label processes with the user-facing provider
     * rather than the underlying SDK type (a Claude daemon may still be alive
     * after the user switched the tab to Codex — the panel reflects the tab's
     * intent, not the lingering SDK).
     */
    public String getCurrentProvider() {
        HandlerContext ctx = this.handlerContext;
        return ctx != null ? ctx.getCurrentProvider() : "claude";
    }

    public OpencodeSession getSession() {
        TabId id = tabRegistry.getActiveTabId();
        TabRecord record = id != null ? tabRegistry.get(id) : null;
        return record != null ? record.getSession() : null;
    }

    private void setActiveSession(OpencodeSession next) {
        TabId id = tabRegistry.getActiveTabId();
        TabRecord record = id != null ? tabRegistry.get(id) : null;
        if (record != null) {
            record.setSession(next);
        }
        if (handlerContext != null) {
            handlerContext.setSession(next);
        }
    }

    /**
     * Push a tab's transcript ledger as a full document.
     *
     * <p>The answer to {@code transcript.request}. The source is the host's
     * ledger, so a view that reloaded or fell behind is restored without an
     * engine read and without a lossy page.</p>
     */
    private void republishTranscript(String tabIdStr) {
        if (tabIdStr == null || tabIdStr.isBlank()) {
            return;
        }
        TabRecord record;
        try {
            record = tabRegistry.get(TabId.of(tabIdStr));
        } catch (IllegalArgumentException e) {
            return;
        }
        if (record == null || record.isClosed()) {
            return;
        }
        OpencodeSession session = record.getSession();
        if (session == null) {
            return;
        }
        com.opencodebuddy.transcript.TranscriptLog log = session.getTranscriptLog();
        if (log == null) {
            return;
        }
        // A full copy supersedes whatever stage was pending.
        log.drainChanges();
        String recordsJson = new com.google.gson.Gson().toJson(log.toJson());
        publishTabEvent(com.opencodebuddy.tab.TabEvent.of("transcript.open")
                .tab(tabIdStr)
                .session(session.getSessionId())
                .field("revision", log.revision())
                .field("loadedFrom", log.loadedFrom())
                .field("hasEarlier", log.hasEarlier())
                .field("records", recordsJson)
                .build());
    }

    /**
     * View-level activation. It updates only the host pointer used by legacy
     * window-level notifications; it never hydrates, reconciles or moves
     * messages, and it never decides message ownership.
     */
    public void activateTab(String tabId) {
        if (tabId == null || tabId.isBlank()) {
            return;
        }
        TabId stableTabId = TabId.of(tabId);
        createSessionForTab(tabId);
        TabRecord record = tabRegistry.get(stableTabId);
        tabRegistry.activate(stableTabId);
        activeTabId = tabId;
        if (record != null) {
            if (record.getAdapter() != null) {
                sessionCallbackAdapter = record.getAdapter();
            }
            if (record.getCoalescer() != null) {
                streamCoalescer = record.getCoalescer();
            }
            if (handlerContext != null) {
                handlerContext.setSession(record.getSession());
            }
            String title = record.getTitle();
            updateTabTitle(title != null && !title.isBlank() ? title : originalTabName);
        }
    }

    public OpencodeSession getSession(String targetSessionId) {
        if (targetSessionId == null || targetSessionId.isBlank()) {
            return null;
        }
        // A caller may name either the stable tab id or the canonical session id.
        TabRecord byTab = tabRegistry.get(TabId.of(targetSessionId));
        if (byTab != null && byTab.getSession() != null) {
            return byTab.getSession();
        }
        TabRecord bySession = tabRegistry.findBySession(targetSessionId);
        if (bySession != null && bySession.getSession() != null) {
            return bySession.getSession();
        }
        OpencodeSession active = getSession();
        if (active != null && targetSessionId.equals(active.getSessionId())) {
            return active;
        }
        return null;
    }

    public OpencodeSession createSessionForTab(String tabId) {
        if (tabId == null || tabId.isBlank()) {
            throw new IllegalArgumentException("tabId must not be blank");
        }

        TabId stableTabId = TabId.of(tabId);
        String initialCwd = project != null ? project.getBasePath() : null;
        TabRecord existing = tabRegistry.get(stableTabId);
        if (existing != null && existing.getSession() != null) {
            // A session can predate the window's adapter (the bootstrap tab).
            // Repair it before handing it to a sender: a snapshot published
            // without a tab id is dropped as unattributable.
            ensureTabOutputs(existing);
            return existing.getSession();
        }
        // Preferences are inherited from the tab the user was looking at, never
        // from the (possibly brand-new, empty) tab being created.
        TabRecord activeRecord = tabRegistry.get(tabRegistry.getActiveTabId());
        OpencodeSession oldSession = activeRecord != null ? activeRecord.getSession() : null;
        String previousPermissionMode = (oldSession != null) ? oldSession.getPermissionMode() : "default";
        String previousProvider = (oldSession != null) ? oldSession.getProvider() : "opencode";
        String previousModel = (oldSession != null) ? oldSession.getModel() : null;

        TabSessionFactory.Prepared prepared = tabSessionFactory.prepare(
                stableTabId,
                initialCwd,
                session -> {
                    session.setPermissionMode(previousPermissionMode);
                    session.setProvider(previousProvider);
                    if (previousModel != null) {
                        session.setModel(previousModel);
                    }
                });
        if (activeTabId == null) {
            activeTabId = tabId;
            tabRegistry.activate(stableTabId);
        }
        if (prepared.created() && handlerContext != null && prepared.session() != null) {
            handlerContext.registerSession(tabId, prepared.session());
        }
        return prepared.session();
    }

    /**
     * The global "auto open file" setting, used as the initial value of a new
     * tab. The tab owns the value afterwards: this is only read at creation.
     */
    private boolean readGlobalAutoOpenFileEnabled() {
        String projectPath = project.getBasePath();
        if (projectPath == null || projectPath.isBlank()) {
            return false;
        }
        try {
            return settingsService.getAutoOpenFileEnabled(projectPath);
        } catch (Exception e) {
            LOG.warn("Failed to read the auto open file setting: " + e.getMessage());
            return false;
        }
    }

    /**
     * Repair a tab whose session exists but has no data plane.
     *
     * <p>The bootstrap tab's session is created before the window has an
     * adapter. If the first send reuses it unchanged, the user-message
     * snapshot is published through a coalescer that knows neither a tab nor
     * a session id, and {@link StreamMessageCoalescer} drops it. Every path
     * that resolves a tab's session to send through must call this first.</p>
     */
    private void ensureTabOutputs(TabRecord record) {
        if (record == null || record.getSession() == null) {
            return;
        }
        OpencodeSession session = record.getSession();
        String tabId = record.getTabId().value();
        String sessionId = record.getSessionIdString();

        SessionCallbackAdapter adapter = record.getAdapter();
        StreamMessageCoalescer coalescer = record.getCoalescer();

        if (adapter != null && coalescer != null) {
            // Keep the existing data plane, but make sure it names this tab:
            // the window-level bootstrap adapter used to have no tab id.
            adapter.setTabId(tabId);
            coalescer.setTabId(tabId);
            if (sessionId != null && !sessionId.isBlank()) {
                adapter.setSessionId(sessionId);
                coalescer.setSessionId(sessionId);
            }
            return;
        }

        SessionCallbackAdapter previous = adapter;
        if (coalescer == null) {
            coalescer = createStreamCoalescer(tabId);
        }
        adapter = createCallbackAdapter(tabId, coalescer);
        adapter.setTabId(tabId);
        coalescer.setTabId(tabId);
        if (sessionId != null && !sessionId.isBlank()) {
            adapter.setSessionId(sessionId);
            coalescer.setSessionId(sessionId);
        }
        if (previous != null && previous != adapter) {
            previous.deactivate();
            if (sessionCallbackAdapter == previous) {
                sessionCallbackAdapter = adapter;
            }
        }
        record.setProvisionalResources(session, adapter, coalescer);
    }

    private TabRecord findTabRecord(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        TabRecord record = tabRegistry.get(TabId.of(id));
        return record != null ? record : tabRegistry.findBySession(id);
    }

    private SessionCallbackAdapter findAdapter(String id) {
        TabRecord record = findTabRecord(id);
        return record != null ? record.getAdapter() : null;
    }

    public StreamMessageCoalescer getStreamCoalescer(String targetSessionId) {
        if (targetSessionId == null || targetSessionId.isBlank()) {
            return streamCoalescer;
        }
        TabRecord record = findTabRecord(targetSessionId);
        StreamMessageCoalescer coalescer = record != null ? record.getCoalescer() : null;
        return coalescer != null ? coalescer : streamCoalescer;
    }

    public StreamMessageCoalescer createStreamCoalescer(String targetSessionId) {
        // A new tab has no canonical session yet. Constructing the coalescer with
        // the tab id would stamp every snapshot with a non-session identity.
        String identity = com.opencodebuddy.tab.SessionId.tryParse(targetSessionId) != null
                ? targetSessionId : null;
        // The tab id is known even before the session id is: it is the stable
        // identity of the conversation this coalescer belongs to.
        String coalescerTabId = com.opencodebuddy.tab.SessionId.tryParse(targetSessionId) != null
                ? null : targetSessionId;
        StreamMessageCoalescer newCoalescer = new StreamMessageCoalescer(identity, coalescerTabId,
                OpencodeBuddyChatWindow.this::publishTabEvent, new StreamMessageCoalescer.JsCallbackTarget() {
            @Override
            public JBCefBrowser getBrowser() {
                return browser;
            }

            @Override
            public boolean isDisposed() {
                return disposed;
            }

            @Override
            public HandlerContext getHandlerContext() {
                return handlerContext;
            }

            @Override
            public OpencodeSession getSession() {
                return OpencodeBuddyChatWindow.this.getSession(targetSessionId);
            }

            @Override
            public void onStreamEnded() {
                OpencodeSession current = OpencodeBuddyChatWindow.this.getSession(targetSessionId);
                if (current != null && shouldReconcileTranscriptAtStreamEnd(
                        current.getProvider(), current.getSessionId())) {
                    if (current.getState().getError() == null) {
                        OpencodeBuddyChatWindow.this.deferredReload.defer(current.getSessionId());
                    }
                }
                OpencodeBuddyChatWindow.this.drainDeferredReload();
            }
        });
        return newCoalescer;
    }

    public SessionCallbackAdapter createCallbackAdapter(String targetSessionId, StreamMessageCoalescer coalescer) {
        StreamMessageCoalescer effectiveCoalescer = coalescer != null ? coalescer : getStreamCoalescer(targetSessionId);
        String tabRefId = com.opencodebuddy.tab.SessionId.tryParse(targetSessionId) == null
                ? targetSessionId : null;
        String initialIdentity = com.opencodebuddy.tab.SessionId.tryParse(targetSessionId) != null
                ? targetSessionId : null;
        com.opencodebuddy.tab.TabRecord owner = tabRefId != null
                ? tabRegistry.get(TabId.of(tabRefId))
                : tabRegistry.findBySession(targetSessionId);
        com.opencodebuddy.tab.TabEventSink eventSink = owner != null
                ? owner.getEventSink()
                : OpencodeBuddyChatWindow.this::publishTabEvent;
        SessionCallbackAdapter newAdapter = new SessionCallbackAdapter(
                initialIdentity,
                effectiveCoalescer,
                eventSink,
                permissionHandler,
                () -> slashCommandsFetched,
                () -> onStreamEnded(targetSessionId),
                tabRefId
        ) {
            @Override
            public void onStreamStart() {
                super.onStreamStart();
                markTabStreaming(targetSessionId, true);
            }

            @Override
            public void onSessionIdReceived(String newSessionId) {
                super.onSessionIdReceived(newSessionId);
                if (tabRefId != null) {
                    bindTabSession(tabRefId, newSessionId, this);
                } else if (targetSessionId != null && !targetSessionId.equals(newSessionId)) {
                    // Legacy session-only path (history load without a tab id).
                    OpencodeSession existingSession = getSession(targetSessionId);
                    StreamMessageCoalescer existingCoalescer = getStreamCoalescer(targetSessionId);
                    if (daemonBridge != null) {
                        daemonBridge.unregisterSessionSink(targetSessionId);
                    }
                    if (existingSession != null) {
                        bindSessionSink(newSessionId, existingSession);
                    }
                    if (existingCoalescer != null) {
                        existingCoalescer.setSessionId(newSessionId);
                    }
                    if (handlerContext != null) {
                        handlerContext.removeSession(targetSessionId);
                        if (existingSession != null) {
                            handlerContext.registerSession(newSessionId, existingSession);
                        }
                    }
                    if (getActiveSessionId() == null || targetSessionId.equals(getActiveSessionId())) {
                    }
                } else {
                    OpencodeSession cur = getSession(newSessionId);
                    if (cur == null) {
                        cur = getSession();
                    }
                    if (cur != null) {
                        bindSessionSink(newSessionId, cur);
                    }
                }
            }

            @Override
            public void onTurnEnd(String jsonContent) {
                if (tabRefId != null && !acceptTurnTerminal(tabRefId, jsonContent)) {
                    LOG.debug("[Tab] duplicate turn terminal ignored for " + tabRefId);
                    return;
                }
                super.onTurnEnd(jsonContent);
            }
        };
        return newAdapter;
    }

    /**
     * First-wins gate for a tab's turn terminal.
     *
     * <p>The daemon marker, the stream-end path and the interrupted-close path
     * can all report the same turn. Only the first report is forwarded, so a
     * late terminal from an older turn cannot clear a newer turn's spinner.</p>
     *
     * @return {@code true} when the terminal should be forwarded
     */
    private boolean acceptTurnTerminal(String tabId, String jsonContent) {
        TurnId turnId = parseTurnId(jsonContent);
        if (turnId == null) {
            return true;
        }
        TabRecord record = tabRegistry.get(TabId.of(tabId));
        if (record == null || record.isClosed()) {
            return true;
        }
        return record.markTurnEnded(turnId);
    }

    private static TurnId parseTurnId(String jsonContent) {
        if (jsonContent == null || jsonContent.isBlank()) {
            return null;
        }
        try {
            JsonObject payload = JsonParser.parseString(jsonContent).getAsJsonObject();
            if (!payload.has("turnId") || payload.get("turnId").isJsonNull()) {
                return null;
            }
            return TurnId.tryParse(payload.get("turnId").getAsString());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Completes the non-atomic-looking part of a tab's first send: resources
     * already exist on the TabRecord, and the canonical id arrives from the
     * daemon. All indexes are updated in one place.
     */
    /**
     * Bind a history-loaded session to the tab that requested it. The loader
     * hydrates the transcript separately; this method only makes the routing
     * pointers authoritative so late deltas never land in another tab.
     */
    public void bindHistorySession(
            String tabId,
            String canonicalSessionId,
            OpencodeSession session,
            SessionCallbackAdapter adapter,
            StreamMessageCoalescer coalescer
    ) {
        bindHistorySession(tabId, canonicalSessionId, session, adapter, coalescer, null);
    }

    public void bindHistorySession(
            String tabId,
            String canonicalSessionId,
            OpencodeSession session,
            SessionCallbackAdapter adapter,
            StreamMessageCoalescer coalescer,
            String title
    ) {
        if (tabId == null || tabId.isBlank()) {
            registerSession(canonicalSessionId, session, adapter, coalescer);
            TabRecord bySession = tabRegistry.findBySession(canonicalSessionId);
            if (bySession != null) {
                activateTab(bySession.getTabId().value());
            } else {
                if (adapter != null) {
                    this.sessionCallbackAdapter = adapter;
                }
                if (coalescer != null) {
                    this.streamCoalescer = coalescer;
                }
                if (handlerContext != null) {
                    handlerContext.setSession(session);
                }
            }
            return;
        }
        if (session == null) {
            return;
        }
        TabId stableTabId = TabId.of(tabId);
        TabRecord existing = tabRegistry.get(stableTabId);
        // Switching the conversation inside a tab must never re-target that
        // tab's queued sends at the new conversation: the items were frozen
        // for the old one. Drop them with a toast instead of delivering them
        // somewhere the user did not ask for.
        String previousSessionId = existing != null ? existing.getSessionIdString() : null;
        if (existing != null && canonicalSessionId != null
                && !canonicalSessionId.equals(previousSessionId)) {
            List<com.opencodebuddy.tab.TabQueue.Item> dropped =
                    tabQueuePump.clearForSessionSwitch(existing);
            releaseQueueAttachments(existing, dropped);
        }
        SessionCallbackAdapter effectiveAdapter = adapter != null
                ? adapter : (existing != null ? existing.getAdapter() : null);
        if (effectiveAdapter == null) {
            effectiveAdapter = findAdapter(canonicalSessionId);
        }
        StreamMessageCoalescer effectiveCoalescer = coalescer != null
                ? coalescer : (existing != null ? existing.getCoalescer() : null);
        if (effectiveCoalescer == null) {
            effectiveCoalescer = getStreamCoalescer(canonicalSessionId);
        }

        String cwd = session.getCwd() != null ? session.getCwd()
                : (project != null ? project.getBasePath() : null);
        tabSessionFactory.attach(stableTabId, canonicalSessionId, session,
                effectiveAdapter, effectiveCoalescer, cwd);
        if (title != null && !title.isBlank() && !com.opencodebuddy.session.SessionTitles.isEnginePlaceholder(title)) {
            TabRecord rec = tabRegistry.get(stableTabId);
            if (rec != null) {
                rec.setTitle(title);
            }
        }
        if (effectiveCoalescer != null) {
            // The history tab now owns this coalescer: stamp its tab id so the
            // snapshots it pushes are routed by tab, not by session lookup.
            effectiveCoalescer.setTabId(stableTabId.value());
        }
        if (effectiveAdapter != null) {
            effectiveAdapter.setTabId(stableTabId.value());
            session.setCallback(effectiveAdapter);
        }
        registerSession(canonicalSessionId, session, effectiveAdapter, effectiveCoalescer);
        if (handlerContext != null) {
            handlerContext.removeSession(tabId);
        }
        activateTab(tabId);
        LOG.info("[History] Bound session " + canonicalSessionId + " to tab " + tabId);
    }

    private void bindTabSession(String tabId, String canonicalSessionId, SessionCallbackAdapter adapter) {
        TabId stableTabId = TabId.of(tabId);
        TabRecord record = tabRegistry.get(stableTabId);
        if (record == null || record.isClosed()) {
            OpencodeSession orphanSession = getSession(tabId);
            if (orphanSession == null) {
                orphanSession = getSession();
            }
            if (orphanSession != null) {
                bindSessionSink(canonicalSessionId, orphanSession);
            }
            return;
        }
        OpencodeSession boundSession = record.getSession() != null ? record.getSession() : getSession(tabId);
        if (boundSession == null) {
            LOG.warn("[Tab] Cannot bind " + canonicalSessionId + " to " + tabId + ": no session object");
            return;
        }
        StreamMessageCoalescer boundCoalescer = record.getCoalescer() != null
                ? record.getCoalescer() : getStreamCoalescer(tabId);
        SessionCallbackAdapter boundAdapter = adapter != null ? adapter : record.getAdapter();

        tabRegistry.bind(stableTabId, canonicalSessionId, boundSession, boundAdapter, boundCoalescer);

        if (boundAdapter != null) {
            boundAdapter.setSessionId(canonicalSessionId);
            // From now on every event of this session names the tab it belongs
            // to, so the webview routes it without a session lookup.
            boundAdapter.setTabId(stableTabId.value());
        }
        if (boundCoalescer != null) {
            boundCoalescer.setSessionId(canonicalSessionId);
            boundCoalescer.setTabId(stableTabId.value());
        }
        bindSessionSink(canonicalSessionId, boundSession);

        if (handlerContext != null) {
            handlerContext.removeSession(tabId);
            handlerContext.registerSession(canonicalSessionId, boundSession);
        }

        if (activeTabId == null || activeTabId.equals(tabId) || getActiveSessionId() == null) {
            if (handlerContext != null) {
                handlerContext.setSession(boundSession);
            }
        }
        LOG.info("[Tab] bound " + tabId + " -> " + canonicalSessionId);
    }

    public void registerSession(String targetSessionId, OpencodeSession s, SessionCallbackAdapter adapter, StreamMessageCoalescer coalescer) {
        if (targetSessionId == null || targetSessionId.isBlank()) {
            return;
        }
        boolean canonical = com.opencodebuddy.tab.SessionId.tryParse(targetSessionId) != null;
        if (!canonical) {
            TabRecord record = tabRegistry.create(TabId.of(targetSessionId),
                    s != null ? s.getCwd() : (project != null ? project.getBasePath() : null));
            record.setProvisionalResources(s, adapter, coalescer);
            tabRegistry.markCreating(TabId.of(targetSessionId));
            if (s != null && handlerContext != null) {
                handlerContext.registerSession(targetSessionId, s);
            }
            return;
        }

        if (s != null) {
            TabRecord record = tabRegistry.findBySession(targetSessionId);
            if (record != null) {
                if (adapter != null) {
                    // The tab that owns this session is known: stamp it so the
                    // adapter's events carry the tab id.
                    adapter.setTabId(record.getTabId().value());
                }
                record.setSessionResources(
                        com.opencodebuddy.tab.SessionId.of(targetSessionId),
                        s,
                        adapter != null ? adapter : record.getAdapter(),
                        coalescer != null ? coalescer : record.getCoalescer());
            }
            if (handlerContext != null) {
                handlerContext.registerSession(targetSessionId, s);
            }
            bindSessionSink(targetSessionId, s);
        }
        if (adapter != null) {
            if (adapter.getSessionId() == null || adapter.getSessionId().isBlank()) {
                adapter.setSessionId(targetSessionId);
            }
        }
        if (coalescer != null) {
            coalescer.setSessionId(targetSessionId);
        }
    }

    /**
     * Bind a session's data-plane sink so the daemon's output for that session
     * reaches that session's parser — including lines that arrive while no send
     * is in flight (title / todo / prompt-close / message-removed / late error),
     * which previously had no route and were dropped.
     *
     * <p>Called both when a session is registered and whenever its canonical
     * opencode session id is (re)discovered, so the key always matches the id
     * the daemon stamps on the wire.</p>
     */
    private void bindSessionSink(String sessionId, OpencodeSession s) {
        if (daemonBridge == null || sessionId == null || sessionId.isBlank() || s == null) {
            return;
        }
        daemonBridge.registerSessionSink(sessionId, s.getStreamRouter());
    }

    public void hydrateSessionToWebview(OpencodeSession targetSession) {
        if (targetSession == null) {
            return;
        }
        String sId = targetSession.getSessionId();
        if (sId == null || sId.isBlank()) {
            return;
        }

        try {
            SessionState.MessageWindow window = targetSession.getState().getMessageWindow();
            List<OpencodeSession.Message> confirmed = window.confirmed();
            OpencodeSession.Message live = window.live();
            String messagesJson = com.opencodebuddy.util.MessageJsonConverter.convertMessagesToJson(confirmed);
            String liveJson = live != null
                    ? com.opencodebuddy.util.MessageJsonConverter.convertMessageToJson(live) : null;

            com.google.gson.JsonObject packet = new com.google.gson.JsonObject();
            packet.addProperty("sessionId", sId);
            packet.addProperty("isStreaming", targetSession.isBusy());
            packet.addProperty("loading", targetSession.isLoading());
            if (targetSession.getState().getRevertState() != null) {
                packet.addProperty("revertBoundaryId", targetSession.getState().getRevertState().messageId);
            }
            packet.add("messages", com.google.gson.JsonParser.parseString(messagesJson));
            packet.add("live", liveJson != null
                    ? com.google.gson.JsonParser.parseString(liveJson)
                    : com.google.gson.JsonNull.INSTANCE);

            publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.hydrated").field("data", packet.toString()).build());
            LOG.info("[hydrateSession] Sent onSessionHydrated for session " + sId + " with " + confirmed.size() + " messages"
                    + (live != null ? " + live draft" : ""));
        } catch (Exception e) {
            LOG.warn("Failed to hydrate session to webview: " + sId, e);
        }
    }

    public void closeSession(String targetSessionId) {
        if (targetSessionId == null || targetSessionId.isBlank()) {
            return;
        }
        TabRecord record = tabRegistry.get(TabId.of(targetSessionId));
        if (record == null) {
            record = tabRegistry.findBySession(targetSessionId);
        }
        String canonicalSessionId = record != null ? record.getSessionIdString() : null;
        String tabKey = record != null ? record.getTabId().value() : targetSessionId;
        SessionCallbackAdapter closedAdapter = record != null ? record.getAdapter() : null;
        StreamMessageCoalescer closedCoalescer = record != null ? record.getCoalescer() : null;
        if (permissionHandler != null) {
            // The tab owns its prompts: reject exactly this tab's requests.
            permissionHandler.clearPendingRequestsForTab(record != null ? record.getTabId().value() : tabKey);
            if (canonicalSessionId != null) {
                permissionHandler.clearPendingRequests(canonicalSessionId);
            }
        }

        String metricSessionId = record != null ? record.getSessionIdString() : null;
        if (record != null) {
            tabRegistry.close(record.getTabId());
            logTabMetrics(record, metricSessionId);
        }
        if (canonicalSessionId != null && daemonBridge != null) {
            daemonBridge.unregisterSessionSink(canonicalSessionId);
        }
        if (daemonBridge != null) {
            daemonBridge.unregisterSessionSink(tabKey);
        }
        SessionCallbackAdapter adapter = closedAdapter;
        if (adapter != null) {
            adapter.dispose();
        }
        StreamMessageCoalescer coalescer = closedCoalescer;
        if (coalescer != null) {
            coalescer.dispose();
        }
        if (canonicalSessionId != null) {
            OpencodePermissionRegistry.clearSession(canonicalSessionId);
        }
        if (handlerContext != null) {
            if (canonicalSessionId != null) {
                handlerContext.removeSession(canonicalSessionId);
            }
            handlerContext.removeSession(tabKey);
        }
        if (tabKey.equals(activeTabId)) {
            activeTabId = null;
            sessionCallbackAdapter = null;
        }
    }

    /**
     * Report the bridge and turn counters for a tab that just closed.
     *
     * <p>These are the numbers the performance plan asks for: queue depth,
     * dropped/merged calls, frame size, reloads and turn duration. A log line
     * carries the tab and session id so a slow tab can be identified without
     * replaying the session.</p>
     */
    private void logTabMetrics(TabRecord record, String sessionId) {
        try {
            LOG.info("[metrics] tab=" + record.getTabId().value()
                    + " session=" + (sessionId != null ? sessionId : "(none)")
                    + " turnMs=" + record.getLastTurnDurationMs()
                    + " " + webviewEventQueue.metrics());
        } catch (RuntimeException e) {
            LOG.debug("Failed to report bridge metrics: " + e.getMessage());
        }
    }

    /**
     * Copies provider-specific preferences into a newly-created tab without
     * carrying over the source tab's conversation or runtime channel.
     */
    public void inheritSessionPreferencesFrom(OpencodeBuddyChatWindow sourceWindow) {
        if (sourceWindow == null || sourceWindow.getSession() == null || getSession() == null) {
            return;
        }

        OpencodeSession sourceSession = sourceWindow.getSession();
        copySessionPreferences(sourceSession.getState(), getSession().getState());
        if (handlerContext != null) {
            handlerContext.setCurrentProvider(sourceSession.getProvider());
            handlerContext.setCurrentModel(sourceSession.getModel());
        }
    }

    static void copySessionPreferences(SessionState source, SessionState target) {
        target.setProvider(source.getProvider());
        target.setModel(source.getModel());
        target.setPermissionMode(source.getPermissionMode());
        target.setReasoningEffort(source.getReasoningEffort());
    }

    public SessionLifecycleManager getSessionLifecycleManager() {
        return sessionLifecycleManager;
    }

    /**
     * Webview 重载或标签页重新激活后，把当前会话从服务端重新同步一次。
     *
     * 这里已经没有「开屏恢复」语义了：工具窗口打开时必定是全新会话（见
     * {@code OpencodeBuddyToolWindow.createChatWindowContent}），sessionId 只可能来自
     * 用户自己发过消息、或从历史列表主动打开过某段会话。
     *
     * 因此判据收紧为「本窗口还没有任何消息、且会话空闲」。{@code loadFromServer()}
     * 会先 clearMessages 再灌入服务端快照，若视图里已有内容（尤其正在流式输出），
     * 重载会直接把它们抹掉。
     */
    public void resyncSessionFromServerIfNeeded() {
        OpencodeSession session = getSession();
        if (session == null || !frontendReady) {
            return;
        }
        // Only a bound, idle, empty tab is re-synced. A reload of a tab that is
        // already showing messages (or streaming) would wipe them.
        if (session.getSessionId() == null || session.getSessionId().isBlank()) {
            return;
        }
        if (session.isBusy() || session.isLoading() || !session.getMessages().isEmpty()) {
            return;
        }
        if (!sessionResyncStarted.compareAndSet(false, true)) {
            return;
        }

        resyncSessionFromServerWithRetry(session, RESYNC_MAX_ATTEMPTS);
    }

    /** 重新同步的退避节奏：服务端 transcript 可能还没惰性加载出来。 */
    private static final int RESYNC_MAX_ATTEMPTS = 3;
    private static final long RESYNC_RETRY_DELAY_MS = 600;

    /**
     * 重新同步会话消息，失败或为空时退避重试。
     *
     * {@code opencode.listMessages} 在 daemon/serve 尚未就绪时会失败，而失败曾被
     * 静默压成「加载成功但消息为空」，留下一个「sessionId 已绑定 + 消息为空」的
     * 幽灵状态：界面看着是新会话，用户一发送消息就被追加到旧会话，旧对话整份冒出来。
     * 现在失败与「成功但为空」都能被识别，用于重试或解除绑定。
     *
     * @param attemptsLeft 含本次在内的剩余尝试次数
     */
    private void resyncSessionFromServerWithRetry(OpencodeSession targetSession, int attemptsLeft) {
        targetSession.loadFromServer().whenComplete((ignored, ex) -> {
            if (disposed || getSession() != targetSession) {
                return;
            }
            // 进入这里的前提是本窗口没有任何消息（见 resyncSessionFromServerIfNeeded
            // 的前置判断），所以「成功但为空」同样可疑 —— transcript 还没惰性加载完成
            // —— 与真实失败一起重试。
            boolean failed = ex != null;
            boolean empty = !failed && targetSession.getMessages().isEmpty();
            if ((failed || empty) && attemptsLeft > 1) {
                LOG.warn("[SessionResync] Session messages not available yet (attempt "
                        + (RESYNC_MAX_ATTEMPTS - attemptsLeft + 1) + "/" + RESYNC_MAX_ATTEMPTS
                        + "), retrying: " + (failed ? ex.getMessage() : "empty result"));
                CompletableFuture.delayedExecutor(RESYNC_RETRY_DELAY_MS, TimeUnit.MILLISECONDS)
                        .execute(() -> resyncSessionFromServerWithRetry(targetSession, attemptsLeft - 1));
                return;
            }
            ApplicationManager.getApplication().invokeLater(
                    () -> settleSessionResync(targetSession, failed ? ex : null, empty));
        });
    }

    /**
     * 重新同步收尾。
     *
     * 重试用尽仍拿不到消息时解除会话绑定，绝不留一个「绑着 sessionId 却没有消息」
     * 的状态 —— 否则用户下一条消息会被追加到那段会话，旧对话整份回到界面上。该会话
     * 仍保存在 opencode 服务端，可从历史列表重新打开，不会丢。
     */
    private void settleSessionResync(OpencodeSession targetSession, Throwable failure, boolean empty) {
        if (disposed || getSession() != targetSession) {
            return;
        }
        if (failure == null && !empty) {
            publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.loaded")
                    .session(targetSession.getSessionId())
                    .tab(targetSession.getSessionId() != null
                            ? findTabIdForSession(targetSession.getSessionId()) : null)
                    .field("messageCount", targetSession.getMessages().size())
                    .build());
            return;
        }

        LOG.warn("[SessionResync] Giving up on session messages: "
                + (failure != null ? failure.getMessage() : "empty result"));
        // 解除绑定：下一次发送会开一条新会话，不会把旧会话的整份消息带回来。
        targetSession.setSessionInfo(null, targetSession.getCwd());
        // 允许切回本标签页时再试一次 —— 本次失败不代表以后不行。
        sessionResyncStarted.set(false);

        String detail = (failure != null && failure.getMessage() != null)
                ? ": " + failure.getMessage() : "";
        publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.loaded").build());
        callJavaScript("addErrorMessage", JsUtils.escapeJs(
                "Failed to load session messages" + detail
                        + ". Starting a new session; the previous conversation is still available in History."));
    }

    public void addCodeSnippetFromExternal(String selectionInfo) {
        if (selectionInfo == null || selectionInfo.isEmpty()) {
            return;
        }
        // offer() returns the snippet to emit now, or null when it was deferred
        // until the frontend signals readiness (see flushPendingCodeSnippet).
        String toEmit = pendingCodeSnippetBuffer.offer(selectionInfo, frontendReady);
        if (toEmit != null) {
            addCodeSnippet(toEmit);
        }
    }

    /**
     * Add project-tree paths through the dedicated structured file-reference
     * bridge, buffering the batch until the WebView is ready when necessary.
     */
    public void addFileReferencesFromExternal(List<String> filePaths) {
        if (filePaths == null || filePaths.isEmpty()) {
            return;
        }
        List<String> toEmit = pendingFileReferencesBuffer.offer(filePaths, frontendReady);
        if (toEmit != null) {
            addFileReferences(toEmit);
        }
    }

    private void flushPendingCodeSnippet() {
        String snippet = pendingCodeSnippetBuffer.takePending();
        if (snippet != null) {
            addCodeSnippet(snippet);
        }
    }

    private void flushPendingFileReferences() {
        List<String> filePaths = pendingFileReferencesBuffer.takePending();
        if (filePaths != null) {
            addFileReferences(filePaths);
        }
    }

    private void updateFrontendReadyState(boolean ready) {
        FrontendReadyTransition transition = frontendReadyTransitions.update(ready);
        frontendReady = ready;
        if (!ready) {
            surfaceRefreshCoordinator.invalidate();
            cancelScheduledOsrSurfaceRefresh();
            return;
        }
        hasEverBeenFrontendReady = true;
        flushPendingCodeSnippet();
        flushPendingFileReferences();
        if (editorContextTracker != null) {
            editorContextTracker.scheduleContextUpdate();
        }
        // Reveal the browser before queueing the surface refresh below: the
        // reveal runs inline on this (EDT) stack, so the native component is
        // already in the hierarchy when the refresh task runs instead of the
        // tab having shown a white JCEF canvas while the page loaded.
        if (webviewInitializer != null) {
            webviewInitializer.onFrontendReady();
        }
        ApplicationManager.getApplication().invokeLater(() -> {
            completeFrontendReadyUiUpdate(
                    disposed,
                    transition.becameReady(),
                    () -> frontendReadyTransitions.isCurrentReady(transition.epoch()),
                    () -> requestSurfaceRefresh(
                            browser, transition.epoch(), 0L, "frontend_ready"),
                    this::isWebviewActive,
                    () -> tryConsumePendingSurfaceRefresh("frontend_ready"),
                    this::resyncSessionFromServerIfNeeded
            );
        });
    }

    /**
     * Starts native publication after React has committed a restored-history snapshot.
     * The event does not claim that Chromium or OSR has painted; the OSR frame fence establishes
     * that separately from real paint callbacks. The bridge generation gate rejects messages
     * from obsolete pages before this method runs, while the ready epoch rejects queued stale work.
     */
    private void onHistoryRenderComplete(long commitEpoch) {
        long readyEpoch = frontendReadyTransitions.currentEpoch();
        JBCefBrowser acknowledgingBrowser = browser;
        if (acknowledgingBrowser == null) {
            return;
        }
        CefBrowser acknowledgingCefBrowser;
        try {
            acknowledgingCefBrowser = acknowledgingBrowser.getCefBrowser();
        } catch (Exception | LinkageError e) {
            LOG.debug("Ignoring history DOM acknowledgment without a live CEF browser", e);
            return;
        }
        int acknowledgingGeneration = activePageGeneration;
        ApplicationManager.getApplication().invokeLater(() -> completeHistoryRenderUiUpdate(
                disposed,
                () -> isHistoryRenderOwnerCurrent(
                        acknowledgingBrowser,
                        acknowledgingCefBrowser,
                        acknowledgingGeneration,
                        readyEpoch),
                () -> {
                    LOG.info("[WebviewSurface] Queuing native surface refresh after history DOM commit");
                    requestSurfaceRefresh(
                            acknowledgingBrowser,
                            readyEpoch,
                            Math.max(1L, commitEpoch),
                            "history_dom_committed");
                    tryConsumePendingSurfaceRefresh("history_dom_committed");
                }
        ));
    }

    private boolean isHistoryRenderOwnerCurrent(
            JBCefBrowser acknowledgingBrowser,
            CefBrowser acknowledgingCefBrowser,
            int acknowledgingGeneration,
            long readyEpoch
    ) {
        if (disposed || !frontendReadyTransitions.isCurrentReady(readyEpoch)) {
            return false;
        }
        JBCefBrowser currentBrowser = browser;
        CefBrowser currentCefBrowser;
        try {
            currentCefBrowser = currentBrowser == null ? null : currentBrowser.getCefBrowser();
        } catch (Exception | LinkageError e) {
            return false;
        }
        return historyRenderOwnerMatches(
                acknowledgingBrowser,
                acknowledgingCefBrowser,
                acknowledgingGeneration,
                currentBrowser,
                currentCefBrowser,
                activePageGeneration);
    }

    /** Verifies browser, native browser and page-generation ownership of a queued history ack. */
    static boolean historyRenderOwnerMatches(
            Object acknowledgingBrowser,
            Object acknowledgingCefBrowser,
            int acknowledgingGeneration,
            Object currentBrowser,
            Object currentCefBrowser,
            int currentGeneration
    ) {
        return acknowledgingBrowser != null
                && acknowledgingBrowser == currentBrowser
                && acknowledgingCefBrowser != null
                && acknowledgingCefBrowser == currentCefBrowser
                && acknowledgingGeneration == currentGeneration;
    }

    /** Applies a history-render refresh only while the acknowledging page is still current. */
    static void completeHistoryRenderUiUpdate(
            boolean disposed,
            BooleanSupplier readyTransitionStillCurrent,
            Runnable requestRefresh
    ) {
        if (disposed || !readyTransitionStillCurrent.getAsBoolean()) {
            return;
        }
        requestRefresh.run();
    }

    /**
     * Applies deferred frontend-ready UI work using state re-sampled on the EDT.
     * Only the first still-active ready transition repaints the native JCEF surface.
     */
    static void completeFrontendReadyUiUpdate(
            boolean disposed,
            boolean becameReady,
            BooleanSupplier readyTransitionStillCurrent,
            Runnable requestPublication,
            BooleanSupplier webviewActive,
            Runnable tryPublish,
            Runnable postReadyWork
    ) {
        if (disposed) {
            return;
        }
        if (becameReady && readyTransitionStillCurrent.getAsBoolean()) {
            requestPublication.run();
            if (webviewActive.getAsBoolean()) {
                tryPublish.run();
            }
        }
        postReadyWork.run();
    }

    /**
     * Tracks frontend-ready transitions so deferred EDT work can reject an older page transition.
     * Repeated reports of the same state retain the current epoch.
     */
    static final class FrontendReadyTransitionTracker {
        private boolean ready;
        private long epoch;

        synchronized FrontendReadyTransition update(boolean nextReady) {
            boolean stateChanged = ready != nextReady;
            if (stateChanged) {
                ready = nextReady;
                epoch++;
            }
            return new FrontendReadyTransition(stateChanged && ready, epoch);
        }

        synchronized boolean isCurrentReady(long capturedEpoch) {
            return ready && capturedEpoch == epoch;
        }

        synchronized long currentEpoch() {
            return epoch;
        }
    }

    /** Surface action selected when an already-created chat Tab becomes active. */
    enum TabActivationSurfaceAction {
        NONE,
        PUBLISH_PENDING,
        PRESENT_CACHED,
        WINDOWED_REFRESH
    }

    /** Captures whether a transition became ready and the epoch that owns its deferred work. */
    static final class FrontendReadyTransition {
        private final boolean becameReady;
        private final long epoch;

        private FrontendReadyTransition(boolean becameReady, long epoch) {
            this.becameReady = becameReady;
            this.epoch = epoch;
        }

        boolean becameReady() {
            return becameReady;
        }

        long epoch() {
            return epoch;
        }
    }

    /**
     * Retains one native-surface refresh request until its browser and ready epoch can
     * complete a valid resize. Newer page requests replace obsolete pending work.
     */
    static final class SurfaceRefreshCoordinator {
        private PendingSurfaceRefresh pending;
        private boolean refreshInProgress;

        synchronized void request(Object browserIdentity, long readyEpoch, String reason) {
            if (browserIdentity == null) {
                return;
            }
            if (pending != null
                    && pending.browserIdentity == browserIdentity
                    && pending.readyEpoch == readyEpoch) {
                pending = new PendingSurfaceRefresh(
                        browserIdentity, readyEpoch, reason);
                return;
            }
            pending = new PendingSurfaceRefresh(browserIdentity, readyEpoch, reason);
        }

        boolean tryConsume(
                Object currentBrowserIdentity,
                long currentReadyEpoch,
                BooleanSupplier eligible,
                BooleanSupplier refreshAction
        ) {
            PendingSurfaceRefresh candidate;
            synchronized (this) {
                if (refreshInProgress) {
                    return false;
                }
                candidate = pending;
                if (candidate == null) {
                    return false;
                }
                if (candidate.browserIdentity != currentBrowserIdentity
                        || candidate.readyEpoch != currentReadyEpoch) {
                    pending = null;
                    return false;
                }
            }
            if (!eligible.getAsBoolean()) {
                return false;
            }
            synchronized (this) {
                if (refreshInProgress || pending != candidate) {
                    return false;
                }
                refreshInProgress = true;
            }

            boolean refreshed;
            try {
                refreshed = refreshAction.getAsBoolean();
            } finally {
                synchronized (this) {
                    refreshInProgress = false;
                }
            }
            synchronized (this) {
                if (!refreshed || pending != candidate) {
                    return false;
                }
                pending = null;
                return true;
            }
        }

        synchronized boolean hasPending() {
            return pending != null;
        }

        synchronized boolean hasPendingFor(Object browserIdentity, long readyEpoch) {
            if (pending == null) {
                return false;
            }
            if (pending.browserIdentity != browserIdentity
                    || pending.readyEpoch != readyEpoch) {
                pending = null;
                return false;
            }
            return true;
        }

        synchronized boolean completeCurrent(Object browserIdentity, long readyEpoch) {
            if (!hasPendingFor(browserIdentity, readyEpoch)) {
                return false;
            }
            pending = null;
            return true;
        }

        synchronized String pendingReason() {
            return pending == null ? null : pending.reason;
        }

        synchronized void invalidate() {
            pending = null;
        }
    }

    /**
     * Retains a lightweight request to present an already-published OSR backing image.
     * This state is intentionally independent from content publication serials: showing a
     * cached frame must never manufacture Chromium damage or advance SurfaceFrameFence.
     */
    static final class SurfacePresentationCoordinator {
        private PendingSurfacePresentation pending;
        private boolean presentationInProgress;

        synchronized void request(
                Object browserIdentity,
                Object cefBrowserIdentity,
                int pageGeneration,
                long readyEpoch
        ) {
            if (browserIdentity == null || cefBrowserIdentity == null) {
                return;
            }
            pending = new PendingSurfacePresentation(
                    browserIdentity, cefBrowserIdentity, pageGeneration, readyEpoch);
        }

        boolean tryConsume(
                Object currentBrowserIdentity,
                Object currentCefBrowserIdentity,
                int currentPageGeneration,
                long currentReadyEpoch,
                BooleanSupplier eligible,
                BooleanSupplier presentationAction
        ) {
            PendingSurfacePresentation candidate;
            synchronized (this) {
                if (presentationInProgress) {
                    return false;
                }
                candidate = pending;
                if (candidate == null) {
                    return false;
                }
                if (!candidate.matches(
                        currentBrowserIdentity,
                        currentCefBrowserIdentity,
                        currentPageGeneration,
                        currentReadyEpoch)) {
                    pending = null;
                    return false;
                }
            }
            if (!eligible.getAsBoolean()) {
                return false;
            }
            synchronized (this) {
                if (presentationInProgress || pending != candidate) {
                    return false;
                }
                presentationInProgress = true;
            }

            boolean presented;
            try {
                presented = presentationAction.getAsBoolean();
            } finally {
                synchronized (this) {
                    presentationInProgress = false;
                }
            }
            synchronized (this) {
                if (!presented || pending != candidate) {
                    return false;
                }
                pending = null;
                return true;
            }
        }

        synchronized boolean hasPending() {
            return pending != null;
        }

        synchronized void invalidate() {
            pending = null;
        }
    }

    /**
     * Owns exactly one timeout runnable for one concrete OSR attempt.
     * An obsolete callback can remove only its own timeout and can never cancel a newer attempt.
     */
    static final class SurfaceAttemptTimeoutOwner {
        private Object owner;
        private Runnable task;

        synchronized InstallResult install(Object expectedOwner, Runnable nextTask) {
            if (expectedOwner == null || nextTask == null) {
                return new InstallResult(false, null);
            }
            if (owner != null && owner != expectedOwner) {
                return new InstallResult(false, null);
            }
            Runnable previousTask = task;
            owner = expectedOwner;
            task = nextTask;
            return new InstallResult(true, previousTask);
        }

        synchronized boolean claim(Object expectedOwner, Runnable expectedTask) {
            if (owner != expectedOwner || task != expectedTask) {
                return false;
            }
            owner = null;
            task = null;
            return true;
        }

        synchronized Runnable remove(Object expectedOwner) {
            if (owner != expectedOwner) {
                return null;
            }
            Runnable removed = task;
            owner = null;
            task = null;
            return removed;
        }

        synchronized Runnable clear() {
            Runnable removed = task;
            owner = null;
            task = null;
            return removed;
        }

        synchronized boolean isOwnedBy(Object expectedOwner, Runnable expectedTask) {
            return owner == expectedOwner && task == expectedTask;
        }

        /** Result of installing or replacing the timeout for the same exact attempt. */
        static final class InstallResult {
            private final boolean accepted;
            private final Runnable previousTask;

            private InstallResult(boolean accepted, Runnable previousTask) {
                this.accepted = accepted;
                this.previousTask = previousTask;
            }

            boolean accepted() {
                return accepted;
            }

            Runnable previousTask() {
                return previousTask;
            }
        }
    }

    /** Timeout runnable that must atomically claim ownership before releasing its attempt. */
    private final class SurfaceTimeoutTask implements Runnable {
        private final SurfaceFrameFence.Attempt attempt;

        private SurfaceTimeoutTask(SurfaceFrameFence.Attempt attempt) {
            this.attempt = attempt;
        }

        @Override
        public void run() {
            if (surfaceAttemptTimeoutOwner.claim(attempt, this)) {
                releaseTimedOutOsrAttempt(attempt);
            }
        }
    }

    /** Identifies the browser page that owns a deferred surface refresh. */
    private static final class PendingSurfaceRefresh {
        private final Object browserIdentity;
        private final long readyEpoch;
        private final String reason;
        private PendingSurfaceRefresh(Object browserIdentity, long readyEpoch, String reason) {
            this.browserIdentity = browserIdentity;
            this.readyEpoch = readyEpoch;
            this.reason = reason;
        }
    }

    /** Identifies one cached-surface presentation without creating content publication work. */
    private static final class PendingSurfacePresentation {
        private final Object browserIdentity;
        private final Object cefBrowserIdentity;
        private final int pageGeneration;
        private final long readyEpoch;

        private PendingSurfacePresentation(
                Object browserIdentity,
                Object cefBrowserIdentity,
                int pageGeneration,
                long readyEpoch
        ) {
            this.browserIdentity = browserIdentity;
            this.cefBrowserIdentity = cefBrowserIdentity;
            this.pageGeneration = pageGeneration;
            this.readyEpoch = readyEpoch;
        }

        private boolean matches(
                Object currentBrowserIdentity,
                Object currentCefBrowserIdentity,
                int currentPageGeneration,
                long currentReadyEpoch
        ) {
            return browserIdentity == currentBrowserIdentity
                    && cefBrowserIdentity == currentCefBrowserIdentity
                    && pageGeneration == currentPageGeneration
                    && readyEpoch == currentReadyEpoch;
        }
    }

    public void updateTabStatus(ChatWindowDelegate.TabAnswerStatus status) {
        chatWindowDelegate.updateTabStatus(status);
    }

    @Deprecated
    public void updateTabLoadingState(boolean loading) {
        chatWindowDelegate.updateTabLoadingState(loading);
    }

    /** Execute raw JavaScript through the same ordered webview queue as callback events. */
    public void executeJavaScriptCode(String jsCode) {
        webviewEventQueue.enqueueRaw(jsCode);
    }

    private void executeQueuedWebviewScript(JBCefBrowser targetBrowser, String jsCode) {
        if (this.disposed || this.browser != targetBrowser) {
            return;
        }
        try {
            org.cef.browser.CefBrowser cefBrowser = targetBrowser.getCefBrowser();
            cefBrowser.executeJavaScript(jsCode, cefBrowser.getURL(), 0);
        } catch (Exception | LinkageError e) {
            LOG.warn("Failed to execute queued webview JavaScript: " + e.getMessage(), e);
        }
    }

    // ==================== JavaScript Bridge ====================

    private static final java.util.regex.Pattern SAFE_JS_FUNCTION_NAME =
            java.util.regex.Pattern.compile("^[a-zA-Z_$][a-zA-Z0-9_$.]*$");

    public HandlerContext getHandlerContext() {
        return handlerContext;
    }

    public void triggerContextUpdate() {
        if (!this.disposed && this.editorContextTracker != null) {
            this.editorContextTracker.scheduleContextUpdate();
        }
    }

    public void callJavaScript(String functionName, String... args) {
        if (functionName == null || !SAFE_JS_FUNCTION_NAME.matcher(functionName).matches()) {
            LOG.error("Invalid JavaScript function name rejected: " + functionName);
            PluginFileLogger.error("JS", "INVALID function name rejected: " + functionName);
            return;
        }

        String argsPreview = buildArgsPreview(args);
        PluginFileLogger.throttled("DEBUG", "JS", functionName,
                "call " + functionName + "(" + argsPreview + ")", 2000L);

        webviewEventQueue.enqueue(functionName, args);
    }

    /** Compact preview of JS call arguments for the trace file (never used to build JS). */
    private static String buildArgsPreview(String... args) {
        if (args == null || args.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (i > 0) { sb.append(", "); }
            String arg = args[i] == null ? "" : args[i];
            if (arg.length() > 120) {
                sb.append(arg, 0, 120).append("...");
            } else {
                sb.append(arg);
            }
        }
        return sb.toString();
    }

    void handleJavaScriptMessage(int pageGeneration, String message) {
        if (message == null) {
            return;
        }
        // Serialized against dispose() via the dispatch gate. dispose's beginTeardown() waits for
        // any in-flight dispatch to finish and blocks new ones, so no handler side effect (e.g.
        // SessionHandler scheduling an async session.send) can start after teardown has begun. The
        // gate monitor is held only across dispatch - dispose runs its heavy teardown (browser
        // disposal, process cleanup) outside it, so the JCEF thread never waits on the EDT. That
        // keeps the old dispatch/dispose lifecycle exclusion without the EDT<->JCEF deadlock.
        this.dispatchGate.runInDispatch(
                pageGeneration, () -> this.handleJavaScriptMessageLocked(message));
    }

    /**
     * Dispatch body, run under the {@link MessageDispatchGate} so it is serialized against
     * {@code dispose()}. The gate guarantees the window is not disposed for the whole call, so no
     * per-handler disposed re-check is needed here.
     */
    private void handleJavaScriptMessageLocked(String message) {
        if (message.startsWith("{\"type\":\"console.")) {
            try {
                JsonObject json = new Gson().fromJson(message, JsonObject.class);
                String logType = json.get("type").getAsString();
                JsonArray args = json.getAsJsonArray("args");

                StringBuilder logMessage = new StringBuilder("[Webview] ");
                for (int i = 0; i < args.size(); i++) {
                    if (i > 0) { logMessage.append(" "); }
                    logMessage.append(args.get(i).toString());
                }

                String logStr = logMessage.toString();
                if ("console.error".equals(logType)) {
                    if (logStr.contains("[Probe]") || logStr.contains("[cardDebug]")) {
                        LOG.debug(logStr);
                        PluginFileLogger.debug("WEBVIEW", logStr);
                    } else {
                        LOG.warn(logStr);
                        PluginFileLogger.error("WEBVIEW", logStr);
                    }
                } else if ("console.warn".equals(logType)) {
                    if (logStr.contains("[cardDebug]")) {
                        PluginFileLogger.debug("WEBVIEW", logStr);
                    } else {
                        LOG.info(logStr);
                        PluginFileLogger.warn("WEBVIEW", logStr);
                    }
                } else {
                    LOG.debug(logStr);
                    PluginFileLogger.throttled("DEBUG", "WEBVIEW", logType,
                            logStr, 1000L);
                }
            } catch (Exception e) {
                LOG.warn("Failed to parse console log: " + e.getMessage());
                PluginFileLogger.error("WEBVIEW", "Failed to parse console log: " + e.getMessage());
            }
            return;
        }

        String[] parts = message.split(":", 2);
        if (parts.length < 1) {
            LOG.error("Invalid message format");
            PluginFileLogger.error("FRONTEND->BACKEND", "Invalid message format: " + message);
            return;
        }

        String type = parts[0];
        String content = parts.length > 1 ? parts[1] : "";

        if ("cardDebug".equals(type)) {
            PluginFileLogger.info("WEBVIEW", content);
            return;
        }

        if (com.opencodebuddy.handler.core.HostCommand.TRANSPORT.equals(type)) {
            handleHostCommand(content);
            return;
        }

        PluginFileLogger.throttled("INFO", "FRONTEND->BACKEND", type,
                type + " | " + content, 1000L);

        MessageDispatcher dispatcher = this.messageDispatcher;
        if (dispatcher == null) {
            PluginFileLogger.warn("FRONTEND->BACKEND", "No dispatcher, dropped: " + type);
            return;
        }
        if (dispatcher.dispatch(type, content)) {
            return;
        }

        LOG.warn("Unknown message type: " + type);
        PluginFileLogger.warn("FRONTEND->BACKEND", "UNHANDLED type=" + type + " content=" + content);
    }

    /**
     * The uniform command envelope from the webview:
     * {@code {v, type, requestId, tabId, sessionId?, payload}}.
     *
     * <p>Every command arrives here: the envelope is validated, the request id
     * is remembered (a replayed command runs once), and the payload — with the
     * envelope's identity merged in — goes to the handler that owns the command
     * type.</p>
     */
    private void handleHostCommand(String content) {
        com.opencodebuddy.handler.core.HostCommand command;
        try {
            command = com.opencodebuddy.handler.core.HostCommand.parse(content, null, false);
        } catch (com.opencodebuddy.handler.core.HostCommand.Invalid invalid) {
            LOG.warn("[HostCommand] rejected: " + invalid.getMessage());
            publishCommandRejection(null, null, invalid.getCode(), invalid.getMessage());
            return;
        }

        if (!hostCommandIds.remember(command.getCommandId())) {
            // A replayed command: the first one already ran.
            LOG.debug("[HostCommand] ignoring the replayed command " + command.getCommandId());
            return;
        }

        // The router owns every command it registered: tab lifecycle commands
        // (tab.create, tab.activate, ...) and the session commands that must act
        // on the tab that sent them (fork / share / revert / compact). The
        // prefix is not the criterion — only the registration is, so lifecycle
        // events such as tab.loading.changed stay with the window dispatcher.
        if (tabCommandRouter.handles(command.getType())) {
            routeTabCommand(command);
            return;
        }

        MessageDispatcher dispatcher = this.messageDispatcher;
        if (dispatcher == null) {
            publishCommandRejection(command.getTabId(), command.getCommandId(),
                    "NO_DISPATCHER", "the window has no dispatcher");
            return;
        }
        if (!dispatcher.dispatch(command.getType(), command.getPayloadJson())) {
            hostCommandIds.forget(command.getCommandId());
            LOG.warn("[HostCommand] unknown command type: " + command.getType());
            publishCommandRejection(command.getTabId(), command.getCommandId(),
                    "UNKNOWN_TYPE", "unknown command " + command.getType());
        }
    }

    /** Tell the webview that a command was refused. */
    private void publishCommandRejection(String tabId, String requestId, String code, String message) {
        publishTabEvent(com.opencodebuddy.tab.TabEvent.of("command.rejected")
                .tab(tabId)
                .field("tabId", tabId != null ? tabId : "")
                .field("requestId", requestId != null ? requestId : "")
                .field("code", code)
                .field("message", message)
                .build());
    }

    /**
     * Hand a {@code tab.*} command to the router that owns the registry.
     *
     * <p>The router resolves the tab, drops a replayed request id and runs the
     * handler on that tab's actor, so two commands for one tab cannot interleave
     * and a command for a closed tab cannot revive it.</p>
     */
    private void routeTabCommand(com.opencodebuddy.handler.core.HostCommand command) {
        if (command.getTabId() == null) {
            publishCommandRejection(null, command.getCommandId(),
                    "MISSING_TAB_ID", "a tab command must name its tab");
            return;
        }
        JsonObject payload = JsonParser.parseString(command.getPayloadJson()).getAsJsonObject();
        TabCommandRouter.Result result = tabCommandRouter.route(
                new TabCommand(TabId.of(command.getTabId()), command.getType(),
                        command.getCommandId(), payload));
        if (result != TabCommandRouter.Result.ROUTED
                && result != TabCommandRouter.Result.DUPLICATE) {
            PluginFileLogger.warn("FRONTEND->BACKEND",
                    command.getType() + " tab=" + command.getTabId() + " -> " + result);
            publishCommandRejection(command.getTabId(), command.getCommandId(),
                    result.name(), "the tab command could not be routed");
        }
    }

    // ==================== Session Delegates ====================

    private void setupSessionCallbacks() {
        // A fresh window has no canonical session. Never expose the legacy
        // permission-service key as a session id: doing so created a pseudo
        // session that outlived the first real send.

        OpencodeSession curSession = getSession();
        if (curSession == null) {
            return;
        }

        TabId activeTab = tabRegistry.getActiveTabId();
        if (activeTab == null && activeTabId != null && !activeTabId.isBlank()) {
            activeTab = TabId.of(activeTabId);
        }
        TabRecord activeRecord = activeTab != null ? tabRegistry.get(activeTab) : null;

        SessionCallbackAdapter previousAdapter = this.sessionCallbackAdapter;
        SessionCallbackAdapter sessionAdapter;
        if (activeRecord != null) {
            String tabId = activeRecord.getTabId().value();
            // The bootstrap tab already owns a session, but that session was
            // created before this window had an adapter. Give it the tab's own
            // data plane now. The first send enqueues a snapshot before the
            // daemon reports a session id; only the tab id can attribute it,
            // and an unattributed snapshot is dropped.
            StreamMessageCoalescer coalescer = activeRecord.getCoalescer();
            if (coalescer == null) {
                // Reuse the window-level coalescer only for the tab it already
                // belongs to; any other tab gets its own data plane.
                String windowTabId = streamCoalescer.getTabId();
                coalescer = (windowTabId == null || windowTabId.equals(tabId))
                        ? streamCoalescer : createStreamCoalescer(tabId);
            }
            coalescer.setTabId(tabId);
            sessionAdapter = activeRecord.getAdapter() != null
                    ? activeRecord.getAdapter() : createCallbackAdapter(tabId, coalescer);
            if (previousAdapter != null && previousAdapter != sessionAdapter) {
                previousAdapter.deactivate();
            }
            activeRecord.setProvisionalResources(curSession, sessionAdapter, coalescer);
        } else {
            // Legacy/session-only window: no tab identity to stamp.
            if (previousAdapter != null) {
                previousAdapter.deactivate();
            }
            sessionAdapter = new SessionCallbackAdapter(
                    curSession.getSessionId(),
                    streamCoalescer,
                    OpencodeBuddyChatWindow.this::publishTabEvent,
                    permissionHandler,
                    () -> slashCommandsFetched,
                    this::onStreamEnded
            );
            curSession.setCallback(sessionAdapter);
        }
        this.sessionCallbackAdapter = sessionAdapter;

        String curId = curSession.getSessionId();
        if (curId != null && !curId.isBlank()) {
            registerSession(curId, curSession, sessionAdapter, streamCoalescer);
        }

        // Wire daemon events directly to frontend (bypasses adapter lifecycle).
        // Calling through sessionCallbackAdapter would silently drop the event
        // if setupSessionCallbacks() is invoked again before the title arrives
        // (adapter.deactivate() → isInactive() → event discarded).
        // Register only once per OpencodeBuddyChatWindow; subsequent setupSessionCallbacks()
        // calls reuse the existing listener so the bridge keeps a single registration
        // per window. The listener is removed in dispose().
        if (this.titleEventListener == null) {
            this.titleEventListener = (event, data) -> {
                if ("session_updated".equals(event)) {
                    // Handle inter-turn session updates (background task completion)
                    String updatedSessionId = data.has("sessionId") ? data.get("sessionId").getAsString() : null;
                    if (updatedSessionId == null) {
                        LOG.warn("[OpencodeBuddyChatWindow] session_updated event missing sessionId");
                        return;
                    }

                    // Check if session exists in our window (active or in pool)
                    OpencodeSession targetSession = getSession(updatedSessionId);
                    if (targetSession == null) {
                        return;
                    }

                    StreamMessageCoalescer coalescer = getStreamCoalescer(updatedSessionId);
                    boolean isTurnActive = targetSession.isBusy()
                            || targetSession.isLoading()
                            || (coalescer != null && coalescer.isStreamActive());
                    if (isTurnActive) {
                        deferredReload.defer(updatedSessionId);
                        scheduleDeferredReloadSafetyDrain();
                        LOG.info("[OpencodeBuddyChatWindow] session_updated during active turn for " + updatedSessionId + ", deferring reload to stream end");
                        return;
                    }

                    LOG.info("[OpencodeBuddyChatWindow] session_updated for sessionId=" + updatedSessionId + ", reloading from server");
                    requestSessionReload(updatedSessionId);
                } else if ("task_event".equals(event)) {
                    String taskSessionId = data.has("sessionId") && data.get("sessionId").isJsonPrimitive()
                            ? data.get("sessionId").getAsString() : null;
                    if (taskSessionId == null) {
                        LOG.warn("[OpencodeBuddyChatWindow] task_event event missing sessionId");
                        return;
                    }
                    var adapter = findAdapter(taskSessionId);
                    if (adapter == null) {
                        String currentSessionId = getSession() != null ? getSession().getSessionId() : null;
                        if (currentSessionId != null && currentSessionId.equals(taskSessionId)) {
                            adapter = sessionCallbackAdapter;
                        }
                    }
                    if (adapter != null && data.has("taskEvent") && !data.get("taskEvent").isJsonNull()) {
                        adapter.onTaskEvent(data.get("taskEvent").toString());
                    }
                }
            };
            this.openCodeSDKBridge.addDaemonEventListener(this.titleEventListener);
        }

    }

    /**
     * Request a reload of the current session from the server, coalescing
     * concurrent requests. Multiple session_updated events (e.g. several
     * background tasks finishing at once) must not run loadFromServer()
     * concurrently — SessionState's message list is not thread-safe and the
     * reload runs on a background thread. At most one reload is in flight;
     * requests arriving during a reload collapse into a single follow-up reload
     * that reflects the latest JSONL.
     *
     * @param targetSessionId the session id this reload is bound to. Carried
     *     through the whole coalesced chain and re-validated at every step so a
     *     reload never runs against a session the user has navigated away from
     *     (the session field is reassigned on the EDT by new-session / restart).
     */
    private void requestSessionReload(String targetSessionId) {
        synchronized (sessionReloadLock) {
            if (sessionReloadInFlight) {
                sessionReloadPending = true;
                return;
            }
            sessionReloadInFlight = true;
        }
        driveSessionReload(targetSessionId);
    }

    /**
     * Run a session_updated reload that was deferred because a turn was
     * streaming (see the session_updated handler). Called from the coalescer's
     * onStreamEnded hook when the stream goes inactive — the safe point to
     * reload, since SessionState is no longer being mutated by a streaming turn.
     * A no-op when nothing was deferred. The reload still validates the target
     * session before touching anything (driveSessionReload), so a session the
     * user has navigated away from is never reloaded.
     */
    private void drainDeferredReload() {
        String target = deferredReload.takeIfRunnable(disposed);
        if (target == null) {
            return;
        }
        LOG.info("[OpencodeBuddyChatWindow] draining deferred session_updated reload after stream end, sessionId=" + target);
        requestSessionReload(target);
    }

    /**
     * What the safety backstop should do on a tick. Pure function so the
     * park/stream/dispose state machine is unit-testable without a full
     * OpencodeBuddyChatWindow.
     *
     * <ul>
     *   <li>{@code DONE} — disposed, or nothing parked (the fast onStreamEnded
     *       path already drained it): stop polling.</li>
     *   <li>{@code RECHECK_LATER} — still parked but a stream is active:
     *       reloading now would race the streaming append, so wait and re-check.</li>
     *   <li>{@code DRAIN} — parked and the stream is idle: the safe point to
     *       drain, even though no onStreamEnded edge arrived for this defer.</li>
     * </ul>
     */
    enum SafetyDrainAction { DONE, RECHECK_LATER, DRAIN }

    static SafetyDrainAction decideDeferredReloadSafety(boolean disposed, boolean hasPending, boolean streamActive) {
        if (disposed || !hasPending) {
            return SafetyDrainAction.DONE;
        }
        return streamActive ? SafetyDrainAction.RECHECK_LATER : SafetyDrainAction.DRAIN;
    }

    static boolean shouldReconcileTranscriptAtStreamEnd(String provider, String sessionId) {
        return ("grok".equals(provider) || "opencode".equals(provider)) && sessionId != null && !sessionId.isBlank();
    }

    /** (Re)arm the safety backstop; overlapping arms collapse to one pending tick. */
    private void scheduleDeferredReloadSafetyDrain() {
        if (disposed) {
            return;
        }
        deferredReloadSafetyAlarm.cancelAllRequests();
        deferredReloadSafetyAlarm.addRequest(this::deferredReloadSafetyTick, DEFERRED_RELOAD_SAFETY_DRAIN_MS);
    }

    /**
     * Backstop tick: drain a still-parked reload once the stream is idle, or
     * re-check later while it is still streaming. Guarantees the last background
     * answer of a fan-out is never orphaned by a missed/raced onStreamEnded edge.
     * A no-op when the fast path already drained the parked reload.
     */
    private void deferredReloadSafetyTick() {
        boolean streamActive = streamCoalescer != null && streamCoalescer.isStreamActive();
        switch (decideDeferredReloadSafety(disposed, deferredReload.hasPending(), streamActive)) {
            case DRAIN:
                LOG.info("[OpencodeBuddyChatWindow] safety-draining deferred reload (no stream-end edge followed the defer)");
                drainDeferredReload();
                break;
            case RECHECK_LATER:
                scheduleDeferredReloadSafetyDrain();
                break;
            case DONE:
            default:
                break;
        }
    }

    /**
     * Coordinates a session_updated reload that arrived while a turn was
     * streaming. Reloading mid-stream is unsafe: {@code loadFromServer()} runs
     * {@code clearMessages()} on SessionState off the EDT, which would race the
     * streaming append and disturb the live streaming bubble. So the target
     * session id is parked here and drained at stream end (onStreamEnded),
     * making background-turn answers appear at the next turn boundary instead of
     * only after the user reopens the session.
     *
     * <p>Thread-safety: {@code defer} is called from the daemon event thread,
     * {@code takeIfRunnable} from the coalescer's onStreamEnded hook; both are
     * fully synchronized so a defer/drain interleave never loses or duplicates a
     * pending reload. {@code take} atomically reads-clears-and-gates in one
     * critical section (no read/clear window). Coalescing is last-writer-wins:
     * overlapping background completions collapse into a single reload, which is
     * correct because a reload always reflects the latest JSONL. Extracted as a
     * static nested class so the coordination is unit-testable without a full
     * OpencodeBuddyChatWindow (which needs a Project, JBCefBrowser, etc.).
     */
    static final class DeferredReload {
        private String pendingSessionId;

        /** Park a reload for {@code sessionId} (last writer wins). */
        synchronized void defer(String sessionId) {
            this.pendingSessionId = sessionId;
        }

        /**
         * Atomically take-and-clear the parked reload, returning its target only
         * when it should actually run: something was deferred AND the window is
         * still alive. Returns {@code null} otherwise (and still clears, so a
         * stale parked id from a disposed window is not left behind). The target
         * is re-validated against the active session later in
         * driveSessionReload(), so this only gates the coarse "is there anything
         * to drain" question.
         */
        synchronized String takeIfRunnable(boolean disposed) {
            String target = pendingSessionId;
            pendingSessionId = null;
            return (target != null && !disposed) ? target : null;
        }

        /** Visible for testing: whether a reload is currently parked. */
        synchronized boolean hasPending() {
            return pendingSessionId != null;
        }
    }

    private void driveSessionReload(String targetSessionId) {
        // Re-validate at entry: the session may have been replaced on the EDT
        // between the listener's sessionId check and this call.
        if (disposed || !isSessionActive(targetSessionId)) {
            synchronized (sessionReloadLock) {
                sessionReloadInFlight = false;
                sessionReloadPending = false;
            }
            return;
        }
        OpencodeSession current = getSession(targetSessionId);
        if (current == null) {
            current = getSession();
        }
        if (current == null) {
            synchronized (sessionReloadLock) {
                sessionReloadInFlight = false;
                sessionReloadPending = false;
            }
            return;
        }
        current.reconcileWithServer().whenComplete((updated, ex) -> {
            if (ex != null) {
                LOG.warn("[OpencodeBuddyChatWindow] session reconcile failed", ex);
            }
            boolean runAgain;
            synchronized (sessionReloadLock) {
                runAgain = decideReloadCompletion(
                        sessionReloadPending, disposed, isSessionActive(targetSessionId));
                // Always clear sessionReloadPending: on the runAgain path the
                // pending request is consumed; on the finish path any stale flag
                // (possibly bound to a session the user navigated away from) must
                // be dropped so the next same-session reload does not inherit it.
                sessionReloadPending = false;
                if (!runAgain) {
                    sessionReloadInFlight = false;
                }
            }
            if (runAgain) {
                driveSessionReload(targetSessionId);
            }
        });
    }

    /**
     * Pure decision function for what to do when an in-flight
     * {@code loadFromServer()} reload completes. Extracted so the coalescing
     * state machine is unit-testable without constructing a full
     * OpencodeBuddyChatWindow (which needs a Project, JBCefBrowser, etc.).
     *
     * <p>Returns {@code true} (run another reload) only when ALL of:
     * <ul>
     *   <li>a follow-up is pending ({@code sessionReloadPending}), AND</li>
     *   <li>the window is still alive ({@code !disposed}), AND</li>
     *   <li>the session the reload was started for is still active
     *       ({@code sessionMatches}). If the user navigated to a different
     *       session, the pending flag belongs to the old session and must not
     *       trigger a reload against the new one — the new session drives its
     *       own lifecycle.</li>
     * </ul>
     *
     * <p>Either way the caller clears {@code sessionReloadPending}; this
     * function only decides whether to re-run.
     *
     * @param pending        current value of {@code sessionReloadPending}
     * @param disposed       whether the window has been disposed
     * @param sessionMatches whether {@code session} still identifies the
     *                       session this reload was bound to
     * @return {@code true} to collapse the pending request into another reload;
     *         {@code false} to finish (the in-flight flag is cleared by the
     *         caller)
     */
    static boolean decideReloadCompletion(
            boolean pending, boolean disposed, boolean sessionMatches) {
        return pending && !disposed && sessionMatches;
    }

    /**
     * Returns true iff the window currently holds the session identified by
     * {@code sessionId} (i.e. it has not been replaced by a new-session /
     * restart flow on the EDT). The session field is volatile, so this read is
     * safe from the daemon-reader and loadFromServer() continuation threads.
     */
    private boolean isSessionActive(String sessionId) {
        if (sessionId == null) {
            return false;
        }
        if (tabRegistry.findBySession(sessionId) != null) {
            return true;
        }
        OpencodeSession current = getSession();
        return current != null && sessionId.equals(current.getSessionId());
    }

    /**
     * Apply one tab's streaming flag and return that record.
     *
     * @return the tab the flag belongs to, or null when the id resolves to no
     *         live tab (legacy session-only paths).
     */
    private TabRecord markTabStreaming(String targetSessionId, boolean streaming) {
        TabRecord record = null;
        if (targetSessionId != null && !targetSessionId.isBlank()) {
            record = tabRegistry.get(TabId.of(targetSessionId));
            if (record == null) {
                record = tabRegistry.findBySession(targetSessionId);
            }
        } else if (activeTabId != null) {
            record = tabRegistry.get(TabId.of(activeTabId));
        }
        if (record != null) {
            tabRegistry.markStreaming(record.getTabId(), streaming);
        }
        return record;
    }

    /**
     * Scheduling lane for one webview call: the tab that owns the first
     * argument (a canonical session id or a tab id). Only scheduling uses this
     * guess; ownership of a message is still decided by the daemon/session
     * routing, never by this method.
     */
    private String resolveWebviewEventLane(String[] args) {
        if (args == null || args.length == 0) {
            return BridgeScheduler.GLOBAL_LANE;
        }
        // Session-level events name their tab as the last argument. That is
        // the exact lane — even for a session that is not bound yet, whose
        // first argument would fall back to the global lane.
        String last = args[args.length - 1];
        if (last != null && TAB_ID_PATTERN.matcher(last).matches()
                && tabRegistry.get(TabId.of(last)) != null) {
            return last;
        }
        if (args[0] == null) {
            return BridgeScheduler.GLOBAL_LANE;
        }
        String first = args[0];
        if (first.startsWith("ses_")) {
            TabRecord bySession = tabRegistry.findBySession(first);
            return bySession != null ? bySession.getTabId().value() : BridgeScheduler.GLOBAL_LANE;
        }
        if (first.startsWith("tab-") && tabRegistry.get(TabId.of(first)) != null) {
            return first;
        }
        return BridgeScheduler.GLOBAL_LANE;
    }

    /**
     * The scheduler had to drop a delta for this tab. Push the authority
     * snapshot from the session object so the visible transcript converges
     * instead of staying permanently truncated.
     */
    private void onBridgeSnapshotRequired(String laneId) {
        if (laneId == null || BridgeScheduler.GLOBAL_LANE.equals(laneId)) {
            return;
        }
        TabRecord record;
        try {
            record = tabRegistry.get(TabId.of(laneId));
        } catch (IllegalArgumentException e) {
            return;
        }
        if (record == null || record.isClosed() || record.getActor().isClosed()) {
            return;
        }
        record.getActor().submit(() -> {
            OpencodeSession session = record.getSession();
            StreamMessageCoalescer coalescer = record.getCoalescer();
            if (session != null && coalescer != null) {
                coalescer.enqueue(session.getMessages());
                coalescer.flush(null);
            }
            if (webviewEventQueue != null) {
                webviewEventQueue.clearSnapshotRequired(laneId);
            }
        });
    }

    private void onStreamEnded() {
        onStreamEnded(getActiveSessionId());
    }

    private void onStreamEnded(String targetSessionId) {
        TabRecord endedTab = markTabStreaming(targetSessionId, false);
        // Clear the tab's streaming projection and then wake its outbox.
        //
        // The terminal events (`turn.ended`, `session.loading=false`,
        // `turn.settled`) are published from inside this same stream-end chain,
        // i.e. *before* the handler that owns this callback has cleared the
        // session's busy/loading flags. A settlement judged at that moment is
        // refused, and nothing used to re-check afterwards — the queue then sat
        // still until the user manually enqueued one more message, which
        // released exactly one item. Deferring the nudge to the next EDT pass
        // means it runs after those flags are authoritative.
        if (endedTab != null && tabQueuePump != null) {
            ApplicationManager.getApplication().invokeLater(() -> tabQueuePump.onTabIdle(endedTab));
        }
        OpencodeSession target = targetSessionId != null ? getSession(targetSessionId) : getSession();
        if (target == null) {
            target = getSession();
        }
        if (target == null) {
            return;
        }
        // Suppress the task-completion notification (sound + toast) when the user
        // manually stopped the turn. Only natural completions should produce a sound.
        if (target.isManuallyInterrupted()) {
            LOG.debug("Stream ended after manual interrupt - suppressing completion sound");
            return;
        }
        if (target.getError() == null) {
            com.opencodebuddy.notifications.OpencodeNotifier.showSuccess(
                project,
                com.opencodebuddy.notifications.OpencodeNotifier.buildTitleFromSession(target),
                com.opencodebuddy.notifications.OpencodeNotifier.buildPreviewFromSession(target, "Task completed"));
        }
    }

    private void initializeSessionInfo() {
        String workingDirectory = sessionLifecycleManager.determineWorkingDirectory();
        getSession().setSessionInfo(null, workingDirectory);
        LOG.info("Initialized with working directory: " + workingDirectory);
    }

    private void registerInstance() {
        OpencodeBuddyToolWindow.registerWindow(project, this);
    }

    /**
     * End the turn that asked for permission, and only that turn.
     *
     * <p>A denial used to interrupt whichever session was on screen: cancelling a
     * background tab's prompt ended the foreground conversation while the denied
     * one kept running. The ids come from the denied prompt.</p>
     */
    private void interruptDueToPermissionDenial(String sessionId, String tabId) {
        String resolvedSessionId = sessionId;
        if (resolvedSessionId == null || resolvedSessionId.isBlank()) {
            OpencodeSession byTab = tabId != null ? getSession(tabId) : null;
            resolvedSessionId = byTab != null ? byTab.getSessionId() : null;
        }
        final String sid = resolvedSessionId;
        final String resolvedTabId = tabId != null && !tabId.isBlank()
                ? tabId
                : (sid != null ? findTabIdForSession(sid) : null);
        final OpencodeSession target = sid != null ? getSession(sid) : null;

        Runnable release = () -> ApplicationManager.getApplication().invokeLater(() -> {
            publishTabEvent(com.opencodebuddy.tab.TabEvent.of("permission.denied")
                    .session(sid)
                    .tab(resolvedTabId)
                    .build());
            publishTabEvent(com.opencodebuddy.tab.TabEvent.of("turn.ended")
                    .session(sid)
                    .tab(resolvedTabId)
                    .field("sequence", -1)
                    .build());
            publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.loading")
                    .session(sid)
                    .tab(resolvedTabId)
                    .field("loading", false)
                    .build());
            com.opencodebuddy.notifications.OpencodeNotifier.clearStatus(project);
        });

        if (target != null) {
            target.interrupt().thenRun(release);
        } else {
            // The session is already gone; the tab still has to stop spinning.
            release.run();
        }
    }

    // ==================== Code Snippets ====================

    private void addCodeSnippet(String selectionInfo) {
        if (selectionInfo != null && !selectionInfo.isEmpty()) {
            // Ensure the browser has focus so the frontend can focus the input field
            if (browser != null) {
                browser.getComponent().requestFocus();
            }
            callJavaScript("addCodeSnippet", JsUtils.escapeJs(selectionInfo));
        }
    }

    private void addFileReferences(List<String> filePaths) {
        if (filePaths == null || filePaths.isEmpty()) {
            return;
        }

        // Gson emits a JavaScript array literal, preserving each complete path
        // (including spaces) as one typed callback argument.
        String pathsJson = GSON.toJson(filePaths);
        // This method can run on a bridge callback thread (frontend-ready
        // flush), so touch the Swing component on the EDT.
        ApplicationManager.getApplication().invokeLater(() -> {
            JBCefBrowser targetBrowser = this.browser;
            if (!this.disposed && targetBrowser != null) {
                targetBrowser.getComponent().requestFocus();
            }
        });
        // The webview channel that inserts Java-supplied paths into the input
        // is `handleFilePathFromJava`; `insertFileReferencesAtCursor` was never
        // implemented on the webview, so the call used to disappear.
        callJavaScript("window.handleFilePathFromJava", pathsJson);
    }

    /**
     * Focus the chat input field in the frontend.
     * Called when Ctrl+Alt+K activates the panel without a selection.
     */
    public void focusInputPane() {
        JBCefBrowser targetBrowser = this.browser;
        if (this.disposed || targetBrowser == null) {
            return;
        }
        try {
            if (this.browser != targetBrowser) {
                return;
            }
            targetBrowser.getComponent().requestFocus();
        } catch (Exception | LinkageError e) {
            LOG.debug("Skip focus input pane: webview is unavailable", e);
            return;
        }
        callJavaScript("window.focusChatInput");
    }

    // ==================== Dispose ====================

    public void dispose() {
        // Begin teardown under the dispatch gate: this waits for any in-flight dispatch to finish
        // (so no handler side effect - e.g. an async session.send - can start after this point) and
        // blocks new dispatch from entering. The gate monitor is released before the heavy teardown
        // below, so the JCEF thread never waits on the EDT - that was the original EDT<->JCEF
        // deadlock. beginTeardown() is idempotent; a repeat dispose returns immediately.
        if (!this.dispatchGate.beginTeardown()) {
            return;
        }
        this.disposed = true;
        LOG.info("[metrics] window dispose " + webviewEventQueue.metrics());
        JBCefBrowser targetBrowser = this.browser;
        cancelScheduledOsrSurfaceRefresh();
        surfaceRefreshCoordinator.invalidate();
        mainPanel.removeHierarchyListener(surfaceRefreshHierarchyListener);
        if (observedBrowserComponent != null) {
            observedBrowserComponent.removeComponentListener(surfaceRefreshComponentListener);
            observedBrowserComponent = null;
        }
        rebindNativeSurfaceComponent(null);
        if (observedSurfaceWindow != null) {
            observedSurfaceWindow.removeWindowListener(surfaceRefreshWindowListener);
            observedSurfaceWindow = null;
        }
        this.browser = null;
        if (this.handlerContext != null) {
            this.handlerContext.setDisposed(true);
            this.handlerContext.setBrowser(null);
        }
        webviewWatchdog.stop();
        // The staged attachments belong to the tabs; the window is going away.
        for (TabRecord record : tabRegistry.liveTabs()) {
            record.getAttachments().release();
        }

        try {
            if (this.webviewInitializer != null) {
                this.webviewInitializer.disposeBridges();
            }
        } catch (Exception | LinkageError e) {
            LOG.warn("Failed to dispose webview bridges: " + e.getMessage(), e);
        }

        chatWindowDelegate.dispose();
        editorContextTracker.dispose();
        streamCoalescer.dispose();
        if (this.webviewEventQueue != null) {
            this.webviewEventQueue.dispose();
        }
        // Unregister the Swing-level theme change callback to prevent background updates
        // on a disposed panel. The SettingsHandler's callback is cleaned up via chatWindowDelegate.dispose().
        if (swingThemeCallbackHandle != null) {
            ThemeConfigService.unregisterThemeChangeListener(swingThemeCallbackHandle);
            swingThemeCallbackHandle = null;
        }
        Disposer.dispose(surfaceRefreshAlarmDisposable);
        deferredReloadSafetyAlarm.cancelAllRequests();
        Disposer.dispose(safetyAlarmDisposable);
        for (TabRecord record : tabRegistry.liveTabs()) {
            StreamMessageCoalescer c = record.getCoalescer();
            if (c != null && c != streamCoalescer) {
                c.dispose();
            }
        }
        for (TabRecord record : tabRegistry.liveTabs()) {
            SessionCallbackAdapter a = record.getAdapter();
            if (a != null && a != sessionCallbackAdapter) {
                a.dispose();
            }
        }
        tabRegistry.clear();
        if (sessionCallbackAdapter != null) {
            sessionCallbackAdapter.dispose();
        }
        if (titleEventListener != null && openCodeSDKBridge != null) {
            try {
                openCodeSDKBridge.removeDaemonEventListener(titleEventListener);
            } catch (Exception e) {
                LOG.warn("Failed to remove daemon event listener: " + e.getMessage());
            }
            titleEventListener = null;
        }

        LOG.info("Starting window resource cleanup, project: " + project.getName());

        if (parentContent != null) {
            OpencodeBuddyToolWindow.unregisterContentMapping(parentContent);
            LOG.debug("[MultiTab] Removed Content -> OpencodeBuddyChatWindow mapping during dispose");
        }

        OpencodeBuddyToolWindow.unregisterWindow(project, this);

        try {
            if (getSession() != null) { getSession().interrupt(); }
        } catch (Exception e) {
            LOG.warn("Failed to clean up session: " + e.getMessage());
        }

        try {
            if (openCodeSDKBridge != null) {
                openCodeSDKBridge.stopDaemon();
            }
        } catch (Exception e) {
            LOG.warn("Failed to stop opencode daemon: " + e.getMessage());
        }

        try {
            if (targetBrowser != null) {
                targetBrowser.dispose();
            }
        } catch (Exception | LinkageError e) {
            LOG.warn("Failed to clean up browser: " + e.getMessage(), e);
        }

        if (messageDispatcher != null) {
            messageDispatcher.clear();
        }

        LOG.info("Window resources fully cleaned up, project: " + project.getName());
    }

    // ==================== Host Interface Factories ====================

    private WebviewInitializer.WebviewHost createWebviewHost() {
        return new WebviewInitializer.WebviewHost() {
            @Override
            public Project getProject() {
                return project;
            }

            @Override
            public DaemonBridge getDaemonBridge() {
                return daemonBridge;
            }

            @Override
            public JPanel getMainPanel() {
                return mainPanel;
            }

            @Override
            public HtmlLoader getHtmlLoader() {
                return htmlLoader;
            }

            @Override
            public HandlerContext getHandlerContext() {
                return handlerContext;
            }

            @Override
            public JBCefBrowser getBrowser() {
                return browser;
            }

            @Override
            public com.intellij.ui.jcef.JBCefOSRHandlerFactory getOsrHandlerFactory() {
                return null;
            }

            @Override
            public void setBrowser(JBCefBrowser b) {
                replaceBrowser(b);
            }

            @Override
            public boolean isDisposed() {
                return disposed;
            }

            @Override
            public void activatePageGeneration(int pageGeneration) {
                if (activePageGeneration != pageGeneration) {
                    surfaceRefreshCoordinator.invalidate();
                    cancelScheduledOsrSurfaceRefresh();
                    activePageGeneration = pageGeneration;
                }
                dispatchGate.activatePageGeneration(pageGeneration);
            }

            @Override
            public void handleJavaScriptMessage(int pageGeneration, String msg) {
                OpencodeBuddyChatWindow.this.handleJavaScriptMessage(pageGeneration, msg);
            }

            @Override
            public WebviewWatchdog getWebviewWatchdog() {
                return webviewWatchdog;
            }

            @Override
            public boolean isFrontendReady() {
                return frontendReady;
            }

            @Override
            public boolean hasEverBeenFrontendReady() {
                return hasEverBeenFrontendReady;
            }

            @Override
            public boolean isWebviewActive() {
                return OpencodeBuddyChatWindow.this.isWebviewActive();
            }

            @Override
            public void setFrontendReady(boolean ready) {
                updateFrontendReadyState(ready);
            }
        };
    }

    /**
     * Soft-reload the active session's transcript from the server without
     * interrupting any in-flight turn.
     * <p>Used when the user re-opens the session that is already active: instead
     * of tearing it down (interrupt + recreate), we merely refresh the transcript
     * so the latest on-disk state is reflected. Reuses the {@code session_updated}
     * reload path (coalescing + isSessionActive guard), and defers to stream end
     * when a turn is live so the streaming bubble is never disturbed.</p>
     */
    void reloadActiveSessionMessages() {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (disposed) {
                return;
            }
            OpencodeSession current = getSession();
            if (current == null) {
                publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.loaded")
                    .field("messageCount", 0)
                    .build());
                return;
            }
            String currentId = current.getSessionId();
            if (currentId == null) {
                publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.loaded")
                    .field("messageCount", 0)
                    .build());
                return;
            }
            String currentTabId = findTabIdForSession(currentId);
            boolean isTurnActive = current.isBusy()
                    || current.isLoading()
                    || (streamCoalescer != null && streamCoalescer.isStreamActive());
            if (isTurnActive) {
                deferredReload.defer(currentId);
                LOG.info("[OpencodeBuddyChatWindow] Same-session resume deferred — "
                        + "turn active, will reload at stream end, sessionId=" + currentId);
                // Frontend may have begun a transition (cleared the list). Release the
                // guard now so a later deferred reload can paint; if the list is empty
                // the stream-end drain will repopulate it.
                publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.loaded")
                    .session(currentId)
                    .tab(currentTabId)
                    .field("messageCount", current.getMessages().size())
                    .build());
                return;
            }
            LOG.info("[OpencodeBuddyChatWindow] Same-session resume soft reload (no interrupt), sessionId=" + currentId);
            // Do not only requestSessionReload: that path never signals historyLoadComplete,
            // so a frontend that cleared the list under __sessionTransitioning stays blank.
            OpencodeSession restoring = current;
            restoring.loadFromServer().thenRun(() -> ApplicationManager.getApplication().invokeLater(() -> {
                if (disposed || getSession() != restoring) {
                    publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.loaded")
                    .session(currentId)
                    .tab(currentTabId)
                    .field("messageCount", 0)
                    .build());
                    markHistoryLoaded(currentId);
                    return;
                }
                int count = restoring.getMessages().size();
                StreamMessageCoalescer targetCoalescer = getStreamCoalescer(currentId);
                if (targetCoalescer == null) {
                    targetCoalescer = streamCoalescer;
                }
                if (targetCoalescer != null) {
                    targetCoalescer.flush(seq -> {
                        if (!disposed) {
                            publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.loaded")
                        .session(currentId)
                        .tab(currentTabId)
                        .field("messageCount", count)
                        .build());
                            syncRevertStateToFrontend(restoring);
                            markHistoryLoaded(currentId);
                        }
                    });
                } else {
                    publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.loaded")
                        .session(currentId)
                        .tab(currentTabId)
                        .field("messageCount", count)
                        .build());
                    syncRevertStateToFrontend(restoring);
                    markHistoryLoaded(currentId);
                }
            })).exceptionally(ex -> {
                LOG.warn("[OpencodeBuddyChatWindow] Same-session soft reload failed: " + ex.getMessage(), ex);
                ApplicationManager.getApplication().invokeLater(() -> {
                    if (!disposed) {
                        publishTabEvent(com.opencodebuddy.tab.TabEvent.of("session.loaded").build());
                        callJavaScript("addErrorMessage",
                                JsUtils.escapeJs("Failed to reload session: " + ex.getMessage()));
                    }
                });
                return null;
            });
        });
    }

    /** The tab that owns the loaded session is no longer waiting for history. */
    private void markHistoryLoaded(String sessionId) {
        TabRecord record = tabRegistry.findBySession(sessionId);
        if (record != null) {
            tabRegistry.markBound(record.getTabId());
            // Prompts queued while the transcript was still loading wait for
            // exactly this moment. Without the wake-up they would only move on
            // the next manual enqueue, which released one item at a time.
            if (tabQueuePump != null) {
                tabQueuePump.onTabIdle(record);
            }
        }
    }

    private void syncRevertStateToFrontend(OpencodeSession restoring) {        if (restoring == null) {
            return;
        }
        SessionState.RevertState rs = restoring.getRevertState();
        JsonObject revertPayload = new JsonObject();
        revertPayload.addProperty("hasRevert", rs != null);
        if (rs != null && rs.messageId != null && !rs.messageId.isBlank()) {
            revertPayload.addProperty("messageId", rs.messageId);
        } else {
            revertPayload.add("messageId", com.google.gson.JsonNull.INSTANCE);
        }
        publishTabEvent(com.opencodebuddy.tab.TabEvent.of("revert.changed")
                .session(restoring.getSessionId())
                .tab(findTabIdForSession(restoring.getSessionId()))
                .json("state", revertPayload.toString())
                .build());
    }

    private ChatWindowDelegate.DelegateHost createDelegateHost() {
        return new ChatWindowDelegate.DelegateHost() {
            @Override
            public void onDaemonReadyDrainQueues() {
                OpencodeBuddyChatWindow.this.onDaemonReadyDrainQueues();
            }

            @Override
            public void settleStreamingTabsOnDaemonRestart() {
                OpencodeBuddyChatWindow.this.settleStreamingTabsOnDaemonRestart();
            }

            @Override
            public Project getProject() {
                return project;
            }

            @Override
            public OpenCodeSDKBridge getOpenCodeSDKBridge() {
                return openCodeSDKBridge;
            }

            @Override
            public OpencodeSession getSession() {
                return OpencodeBuddyChatWindow.this.getSession();
            }

            @Override
            public OpenCodeBuddySettingsService getSettingsService() {
                return settingsService;
            }

            @Override
            public JPanel getMainPanel() {
                return mainPanel;
            }

            @Override
            public JBCefBrowser getBrowser() {
                return browser;
            }

            @Override
            public boolean isDisposed() {
                return disposed;
            }

            @Override
            public Content getParentContent() {
                return parentContent;
            }

            @Override
            public String getOriginalTabName() {
                return originalTabName;
            }

            @Override
            public void setOriginalTabName(String name) {
                OpencodeBuddyChatWindow.this.setOriginalTabName(name);
            }

            @Override
            public String getSessionId() {
                OpencodeSession active = getSession();
        return active != null ? active.getSessionId() : null;
            }

            @Override
            public boolean isActiveContent() {
                return OpencodeBuddyChatWindow.this.isActiveContent();
            }

            @Override
            public void activateContent() {
                OpencodeBuddyChatWindow.this.activateContent();
            }

            @Override
            public HandlerContext getHandlerContext() {
                return handlerContext;
            }

            @Override
            public void setHandlerContext(HandlerContext ctx) {
                handlerContext = ctx;
                if (ctx != null) {
                    ctx.setSessionCreator(OpencodeBuddyChatWindow.this::createSessionForTab);
                    ctx.setSessionLookup(id -> {
                        TabRecord record = findTabRecord(id);
                        if (record == null) {
                            return null;
                        }
                        ensureTabOutputs(record);
                        return record.getSession();
                    });
                    // A command that names a tab resolves through the registry,
                    // so it can only ever reach the session that tab shows.
                    ctx.setTabSessionLookup(id -> {
                        TabRecord record = findTabRecord(id);
                        if (record == null) {
                            return null;
                        }
                        ensureTabOutputs(record);
                        return record.getSession();
                    });
                    // A stop pauses that tab's outbox; the queue pump never
                    // reads the active tab, so the tab id is the resolution.
                    ctx.setTabQueuePauser(OpencodeBuddyChatWindow.this::pauseTabQueue);
                    ctx.setPendingPromptLookup(id ->
                            permissionHandler != null && permissionHandler.hasPendingPrompt(id));
                }
            }

            @Override
            public void setMessageDispatcher(MessageDispatcher d) {
                messageDispatcher = d;
            }

            @Override
            public void setPermissionHandler(PermissionHandler h) {
                permissionHandler = h;
            }

            @Override
            public void setHistoryHandler(HistoryHandler h) {
                historyHandler = h;
            }

            @Override
            public SessionLifecycleManager getSessionLifecycleManager() {
                return sessionLifecycleManager;
            }

            @Override
            public StreamMessageCoalescer getStreamCoalescer() {
                return streamCoalescer;
            }

            @Override
            public WebviewWatchdog getWebviewWatchdog() {
                return webviewWatchdog;
            }

            @Override
            public PermissionHandler getPermissionHandler() {
                return permissionHandler;
            }

            @Override
            public void callJavaScript(String fn, String... args) {
                OpencodeBuddyChatWindow.this.callJavaScript(fn, args);
            }

            @Override
            public void interruptDueToPermissionDenial(String sessionId, String tabId) {
                OpencodeBuddyChatWindow.this.interruptDueToPermissionDenial(sessionId, tabId);
            }

            @Override
            public boolean isFrontendReady() {
                return frontendReady;
            }

            @Override
            public boolean isRuntimeRecoveryPage() {
                return webviewInitializer.isRuntimeRecoveryPage();
            }

            @Override
            public void setFrontendReady(boolean ready) {
                updateFrontendReadyState(ready);
            }

            @Override
            public void onHistoryRenderComplete(long commitEpoch) {
                OpencodeBuddyChatWindow.this.onHistoryRenderComplete(commitEpoch);
            }

            @Override
            public void onSurfaceDamageApplied(String token, String phase, boolean applied) {
                OpencodeBuddyChatWindow.this.onSurfaceDamageApplied(token, phase, applied);
            }

            @Override
            public void setSlashCommandsFetched(boolean fetched) {
                slashCommandsFetched = fetched;
            }

            @Override
            public void setFetchedSlashCommandsCount(int count) {
                fetchedSlashCommandsCount = count;
            }

            @Override
            public String buildTabResyncPayload() {
                return OpencodeBuddyChatWindow.this.buildTabResyncPayload();
            }

            @Override
            public String findTabIdForSession(String sessionId) {
                return OpencodeBuddyChatWindow.this.findTabIdForSession(sessionId);
            }

            @Override
            public void bindForkedSession(String targetTabId, String sessionId) {
                OpencodeBuddyChatWindow.this.bindForkedSession(targetTabId, sessionId);
            }

            @Override
            public String stageAttachment(
                    String tabId,
                    String attachmentId,
                    String fileName,
                    String mediaType,
                    String base64Data
            ) {
                return OpencodeBuddyChatWindow.this.stageAttachment(
                        tabId, attachmentId, fileName, mediaType, base64Data);
            }

            @Override
            public void releaseTabAttachments(String tabId) {
                OpencodeBuddyChatWindow.this.releaseTabAttachments(tabId);
            }

            @Override
            public void releaseAttachment(String tabId, String attachmentId) {
                OpencodeBuddyChatWindow.this.releaseAttachment(tabId, attachmentId);
            }

            @Override
            public void publishAllQueues() {
                OpencodeBuddyChatWindow.this.publishAllQueues();
            }

            @Override
            public String prepareAttachment(
                    String tabId,
                    String attachmentId,
                    String fileName,
                    String mediaType,
                    long expectedSize
            ) {
                return OpencodeBuddyChatWindow.this.prepareAttachment(
                        tabId, attachmentId, fileName, mediaType, expectedSize);
            }

            @Override
            public long appendAttachment(
                    String tabId,
                    String attachmentId,
                    long offset,
                    String base64Chunk
            ) {
                return OpencodeBuddyChatWindow.this.appendAttachment(
                        tabId, attachmentId, offset, base64Chunk);
            }

            @Override
            public boolean completeAttachment(String tabId, String attachmentId) {
                return OpencodeBuddyChatWindow.this.completeAttachment(tabId, attachmentId);
            }

            @Override
            public void abortAttachment(String tabId, String attachmentId) {
                OpencodeBuddyChatWindow.this.abortAttachment(tabId, attachmentId);
            }

            @Override
            public String readStagedAttachment(String tabId, String attachmentId) {
                return OpencodeBuddyChatWindow.this.readStagedAttachment(tabId, attachmentId);
            }

            @Override
            public void publishEvent(com.opencodebuddy.tab.TabEvent event) {
                OpencodeBuddyChatWindow.this.publishTabEvent(event);
            }

            @Override
            public void publishTabEvent(com.opencodebuddy.tab.TabEvent event) {
                OpencodeBuddyChatWindow.this.publishTabEvent(event);
            }

            @Override
            public void reloadActiveSessionMessages() {
                OpencodeBuddyChatWindow.this.reloadActiveSessionMessages();
            }

            @Override
            public void updateTabTitle(String title) {
                OpencodeBuddyChatWindow.this.updateTabTitle(title);
            }

            @Override
            public void activateTab(String tabId) {
                OpencodeBuddyChatWindow.this.activateTab(tabId);
            }

            @Override
            public void closeSession(String targetSessionId) {
                OpencodeBuddyChatWindow.this.closeSession(targetSessionId);
            }

            @Override
            public void onRefreshEditorContext() {
                if (!disposed && editorContextTracker != null) {
                    editorContextTracker.refreshCurrentEditorContext();
                }
            }

            @Override
            public void onSetTabContextEnabled(String tabId, boolean enabled) {
                TabRecord record = findTabRecord(tabId);
                if (record == null || record.isClosed()) {
                    LOG.warn("[Context] context.setEnabled for an unknown tab: " + tabId);
                    return;
                }
                record.getSettings().setAutoOpenFileEnabled(enabled);
            }

            @Override
            public boolean isAutoOpenFileEnabled(String tabId) {
                TabRecord record = findTabRecord(tabId);
                return record != null && !record.isClosed()
                        && record.getSettings().isAutoOpenFileEnabled();
            }
        };
    }
}
