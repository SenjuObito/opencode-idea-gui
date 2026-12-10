package com.opencodebuddy.provider.opencode;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.opencodebuddy.provider.common.DaemonBridge;
import com.opencodebuddy.provider.common.MessageCallback;
import com.opencodebuddy.provider.common.SDKResult;
import com.opencodebuddy.session.OpencodeSession;
import com.opencodebuddy.tab.PendingSend;
import com.opencodebuddy.utils.PluginFileLogger;
import com.intellij.openapi.diagnostic.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * OpenCode bridge backed by the persistent ai-bridge daemon.
 *
 * <p>Chain: Java → daemon (NDJSON over stdin/stdout) → {@code opencode serve}
 * (HTTP via @opencode-ai/sdk) + SSE event subscription. The daemon normalizes
 * SDK/SSE events into marker lines; {@link OpenCodeMarkerParser} adapts those
 * into {@link MessageCallback} events.</p>
 *
 * <p>Daemon methods (see ai-bridge daemon.js): {@code opencode.send},
 * {@code opencode.shell}, {@code opencode.preconnect},
 * {@code opencode.getContextUsage}, {@code opencode.listModels} and any
 * {@code opencode.<command>} dispatched to channels/opencode-channel.js
 * (listMessages, getSessionInfo, findFiles, listAgents, listCommands,
 * listMcpServers, getMcpStatus, replyPermission, replyQuestion,
 * rejectQuestion, summarize, shareSession, unshareSession, revert, unrevert,
 * fork).</p>
 */
public class OpenCodeSDKBridge {

    public static final String PROVIDER_ID = "opencode";

    private static final Logger LOG = Logger.getInstance(OpenCodeSDKBridge.class);

    private final DaemonBridge daemon;
    private final Gson gson;
    private final OpenCodeMarkerParser markerParser;

    public OpenCodeSDKBridge(DaemonBridge daemon, Gson gson) {
        this.daemon = daemon;
        this.gson = gson;
        this.markerParser = new OpenCodeMarkerParser(gson);
    }

    // =========================================================================
    // Daemon lifecycle
    // =========================================================================

    public boolean ensureDaemonRunning() {
        return daemon.ensureRunning();
    }

    public boolean isDaemonAlive() {
        return daemon.isAlive();
    }

    /**
     * Latest engine-resolution snapshot from the daemon, or null when the daemon
     * has not reported one yet. Read-only.
     *
     * @see DaemonBridge#getEngineStatus()
     */
    public JsonObject getEngineStatus() {
        return daemon.getEngineStatus();
    }

    public void stopDaemon() {
        daemon.stop();
    }

    /**
     * Abort the current turn. Bypasses the daemon's command queue and completes
     * all in-flight request futures so Java-side callers unblock.
     */
    public void abort() {
        abort(null);
    }

    /**
     * Abort the turn for a specific session.
     */
    public void abort(String sessionId) {
        daemon.sendAbort(sessionId);
    }

    public void addDaemonEventListener(DaemonBridge.DaemonEventListener listener) {
        daemon.addEventListener(listener);
    }

    public void removeDaemonEventListener(DaemonBridge.DaemonEventListener listener) {
        daemon.removeEventListener(listener);
    }

    /**
     * Install the daemon lifecycle listener (ready/died). The bridge hosts a
     * single slot; the chat window's status pusher owns it.
     */
    public void setDaemonLifecycleListener(DaemonBridge.DaemonLifecycleListener listener) {
        daemon.setLifecycleListener(listener);
    }

    // =========================================================================
    // Generic request helpers
    // =========================================================================

    /**
     * Send a daemon request, streaming each output line to the callback.
     * The returned future completes when the daemon signals done for the request.
     */
    public CompletableFuture<Boolean> request(
            String method, JsonObject params, DaemonBridge.DaemonOutputCallback callback) {
        return daemon.sendCommand(method, params, callback);
    }

    /**
     * Convenience for request/response style commands: collects every output
     * line and parses the last JSON line as the result payload.
     */
    public CompletableFuture<JsonElement> requestJson(String method, JsonObject params) {
        List<String> lines = new ArrayList<>();
        return request(method, params, new DaemonBridge.DaemonOutputCallback() {
            @Override
            public void onLine(String line) {
                lines.add(line);
            }

            @Override
            public void onStderr(String text) {
                LOG.debug("[OpenCode] stderr: " + text);
            }

            @Override
            public void onError(String error) {
                // Completion with success=false carries the error; keep collecting.
            }

            @Override
            public void onComplete(boolean success) {
            }
        }).thenApply(success -> parseLastJson(lines, success, method));
    }

    private JsonElement parseLastJson(List<String> lines, boolean success, String method) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            String trimmed = lines.get(i).trim();
            if (trimmed.isEmpty() || trimmed.charAt(0) != '{' && trimmed.charAt(0) != '[') {
                continue;
            }
            try {
                return JsonParser.parseString(trimmed);
            } catch (Exception ignored) {
            }
        }
        JsonObject fallback = new JsonObject();
        fallback.addProperty("success", success);
        return fallback;
    }

    // =========================================================================
    // Streaming send
    // =========================================================================

    /**
     * Send a user message (or slash command with {@code command}) through the
     * daemon's persistent opencode turn. Streams markers to the callback.
     *
     * @param model "provider/model" id or "" for the opencode-configured default
     * @param agent opencode agent id (build/plan) or null
     */
    public CompletableFuture<SDKResult> sendMessage(
            String message,
            String sessionId,
            String cwd,
            String model,
            String reasoningEffort,
            List<OpencodeSession.Attachment> attachments,
            String permissionMode,
            String agent,
            String command,
            String commandArguments,
            MessageCallback callback
    ) {
        return sendMessage(message, sessionId, cwd, model, reasoningEffort, attachments,
                permissionMode, agent, command, commandArguments, callback, null);
    }

    public CompletableFuture<SDKResult> sendMessage(
            String message,
            String sessionId,
            String cwd,
            String model,
            String reasoningEffort,
            List<OpencodeSession.Attachment> attachments,
            String permissionMode,
            String agent,
            String command,
            String commandArguments,
            MessageCallback callback,
            Consumer<String> requestIdListener
    ) {
        JsonObject params = new JsonObject();
        params.addProperty("message", message != null ? message : "");
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("cwd", cwd != null ? cwd : "");
        params.addProperty("model", model != null ? model : "");
        params.addProperty("reasoningEffort", reasoningEffort != null ? reasoningEffort : "");
        String mode = permissionMode != null && !permissionMode.isBlank() ? permissionMode.trim() : "default";
        params.addProperty("permissionMode", mode);
        params.addProperty("mode", mode);
        if (agent != null && !agent.isBlank()) {
            params.addProperty("agent", agent);
        }
        if (command != null && !command.isBlank()) {
            // Slash commands go through /session/{id}/command; the message text
            // is ignored by the daemon in that case.
            params.addProperty("command", command);
            params.addProperty("commandArguments", commandArguments != null ? commandArguments : "");
        }
        if (attachments != null && !attachments.isEmpty()) {
            params.add("attachments", buildAttachmentArray(attachments));
        }

        LOG.info("[OpenCode] send sessionId="
                + (sessionId != null && !sessionId.isEmpty() ? sessionId : "(new)")
                + " model=" + (model != null && !model.isEmpty() ? model : "(default)")
                + " agent=" + (agent != null ? agent : "(default)")
                + " command=" + (command != null ? command : "-")
                + " permissionMode=" + mode
                + " attachments=" + (attachments != null ? attachments.size() : 0));

        SDKResult result = new SDKResult();
        OpenCodeMarkerParser.StreamContext context = new OpenCodeMarkerParser.StreamContext();
        DaemonBridge.DaemonOutputCallback output = new DaemonBridge.DaemonOutputCallback() {
            @Override
            public void onLine(String line) {
                markerParser.processOutputLine(line, callback, result, context);
            }

            @Override
            public void onStderr(String text) {
                callback.onMessage("node_log", text);
            }

            @Override
            public void onError(String error) {
                if (!context.hadSendError.get()) {
                    result.success = false;
                    result.error = error;
                    callback.onError(error);
                }
            }

            @Override
            public void onComplete(boolean success) {
                result.success = success && !context.hadSendError.get();
                result.messageCount = result.messages.size();
                callback.onComplete(result);
            }
        };
        // A send that already names a session has nothing to bootstrap: the
        // daemon stamps every line of such a request with that session, so the
        // [SESSION_ID] marker is routed straight to the session sink and never
        // reaches the PendingSend below. Arming the 30 s bootstrap timer anyway
        // made it fire inside every turn longer than 30 s: the timeout called
        // back into the message handler as a fatal error, which ended the
        // stream and cleared the frontend's generating state while the daemon
        // was still producing output. The buffer itself still helps as a
        // request-id fallback for a session whose sink is not registered yet.
        final boolean needsSessionBootstrap = sessionId == null || sessionId.isBlank();

        AtomicReference<PendingSend> pending = new AtomicReference<>();
        return daemon.sendCommand("opencode.send", params, output, requestId -> {
            if (requestIdListener != null) {
                requestIdListener.accept(requestId);
            }
            PendingSend send = new PendingSend(requestId, null, output::onLine);
            if (!needsSessionBootstrap) {
                send.disableBootstrapTimeout();
            }
            pending.set(send);
            daemon.registerPendingSend(send);
        }).whenComplete((ok, err) -> {
            PendingSend send = pending.get();
            if (send != null) {
                daemon.unregisterPendingSend(send);
            }
        }).thenApply(v -> result);
    }

    /**
     * Run a {@code !}-style shell command inside the current opencode session.
     */
    public CompletableFuture<SDKResult> shell(String sessionId, String cwd, String command, MessageCallback callback) {
        return shell(sessionId, cwd, command, null, null, callback);
    }

    /**
     * Run a {@code !}-style shell command inside the current opencode session with explicit model/agent.
     */
    public CompletableFuture<SDKResult> shell(
            String sessionId,
            String cwd,
            String command,
            String model,
            String agent,
            MessageCallback callback
    ) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("cwd", cwd != null ? cwd : "");
        params.addProperty("command", command != null ? command : "");
        if (model != null && !model.isEmpty()) {
            params.addProperty("model", model);
        }
        if (agent != null && !agent.isEmpty()) {
            params.addProperty("agent", agent);
        }

        SDKResult result = new SDKResult();
        OpenCodeMarkerParser.StreamContext context = new OpenCodeMarkerParser.StreamContext();
        DaemonBridge.DaemonOutputCallback output = new DaemonBridge.DaemonOutputCallback() {
            @Override
            public void onLine(String line) {
                markerParser.processOutputLine(line, callback, result, context);
            }

            @Override
            public void onStderr(String text) {
                callback.onMessage("node_log", text);
            }

            @Override
            public void onError(String error) {
                if (!context.hadSendError.get()) {
                    result.success = false;
                    result.error = error;
                    callback.onError(error);
                }
            }

            @Override
            public void onComplete(boolean success) {
                result.success = success && !context.hadSendError.get();
                result.messageCount = result.messages.size();
                callback.onComplete(result);
            }
        };
        // Same bootstrap rule as sendMessage: a turn on a known session must not
        // arm a 30 s [SESSION_ID] deadline that would fail it mid-turn.
        final boolean needsSessionBootstrap = sessionId == null || sessionId.isBlank();

        AtomicReference<PendingSend> pending = new AtomicReference<>();
        return daemon.sendCommand("opencode.shell", params, output, requestId -> {
            PendingSend send = new PendingSend(requestId, null, output::onLine);
            if (!needsSessionBootstrap) {
                send.disableBootstrapTimeout();
            }
            pending.set(send);
            daemon.registerPendingSend(send);
        }).whenComplete((ok, err) -> {
            PendingSend send = pending.get();
            if (send != null) {
                daemon.unregisterPendingSend(send);
            }
        }).thenApply(v -> result);
    }

    public CompletableFuture<Boolean> shell(String sessionId, String cwd, String command) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("cwd", cwd != null ? cwd : "");
        params.addProperty("command", command != null ? command : "");
        return request("opencode.shell", params, noopCallback());
    }

    /**
     * Warm up the daemon: start/attach {@code opencode serve} plus the
     * directory-scoped SSE subscription, and resolve/create the session.
     */
    public CompletableFuture<Boolean> preconnect(String sessionId, String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("cwd", cwd != null ? cwd : "");
        PluginFileLogger.info("DAEMON", "preconnect request: cwd=" + (cwd != null ? cwd : "")
                + ", sessionId=" + (sessionId != null ? sessionId : ""));
        CompletableFuture<Boolean> future = request("opencode.preconnect", params, noopCallback());
        future.whenComplete((ok, err) -> PluginFileLogger.info("DAEMON",
                "preconnect result=" + ok + (err != null ? ", error=" + err.getMessage() : "")));
        return future;
    }

    // =========================================================================
    // Query helpers used by handlers
    // =========================================================================

    public CompletableFuture<JsonElement> listModels() {
        return requestJson("opencode.listModels", new JsonObject());
    }

    /**
     * The whole transcript, oldest trade-off: a 1000-message session needs
     * many round-trips, so this is only for callers that really need every
     * record (export, "latest user message" lookup) — never for opening a tab.
     */
    public CompletableFuture<JsonElement> listMessages(String sessionId, String cwd) {
        return listMessagePage(sessionId, cwd, 0, null, null, null, true)
                .thenApply(MessagePage::messages);
    }

    /**
     * @param limit newest N messages; 0 means the newest page (the server
     *              defaults to 50). A polling subagent uses a tail window so a
     *              long transcript is not re-read and re-converted every two
     *              seconds; export uses {@link #listMessages(String, String)}.
     */
    public CompletableFuture<JsonElement> listMessages(String sessionId, String cwd, int limit) {
        return listMessagePage(sessionId, cwd, limit, null, null, null)
                .thenApply(MessagePage::messages);
    }

    /**
     * One page of a session transcript.
     *
     * <p>opencode 2.x pages {@code /api/session/{id}/message} (default 50, max
     * 200, cursor based), so a single response is only a window into the
     * transcript. Callers that treat one page as the whole session truncate
     * long histories silently; the cursor returned here is the only way to
     * read further back.</p>
     *
     * @param limit  page size (0 = server default), max 200 server-side
     * @param cursor {@code cursor.next} of a previous page, or null for the
     *               newest page
     * @param type   optional message-type filter ({@code user}); the filtered
     *               end still reports a cursor, so stop on an empty page
     * @param order  optional {@code asc|desc}; must not be combined with a
     *               cursor (the server rejects that)
     */
    public CompletableFuture<MessagePage> listMessagePage(
            String sessionId,
            String cwd,
            int limit,
            String cursor,
            String type,
            String order) {
        return listMessagePage(sessionId, cwd, limit, cursor, type, order, false);
    }

    /**
     * @param all  read the entire transcript in one daemon call ({@code all:
     *             true}). Only export / latest-message lookups use it: the
     *             daemon walks every page internally and the response is the
     *             whole transcript.
     */
    private CompletableFuture<MessagePage> listMessagePage(
            String sessionId,
            String cwd,
            int limit,
            String cursor,
            String type,
            String order,
            boolean all) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("directory", cwd != null ? cwd : "");
        if (limit > 0) {
            params.addProperty("limit", limit);
        }
        if (cursor != null && !cursor.isBlank()) {
            params.addProperty("cursor", cursor);
        }
        if (type != null && !type.isBlank()) {
            params.addProperty("type", type);
        }
        if (order != null && !order.isBlank()) {
            params.addProperty("order", order);
        }
        if (all) {
            params.addProperty("all", true);
        }
        JsonArray entries = new JsonArray();
        // daemon 在第一条数据行之前会广播 {messagesStart:true,count:N}。这是唯一
        // 能区分「这个会话真的没有消息」和「消息发了却没被收到」的信号——
        // 2026-10-17 的线上故障正是后者：daemon 正常播报 N 条，宿主一条都没收集到，
        // 却照样返回成功，用户看到的是一个空白标签页且没有任何报错。
        AtomicInteger announcedCount = new AtomicInteger(-1);
        AtomicReference<String> nextCursor = new AtomicReference<>();
        AtomicReference<String> previousCursor = new AtomicReference<>();
        AtomicBoolean hasEarlier = new AtomicBoolean(false);
        // daemon 报回的「这一页服务端返回了多少条」（过滤 idle/synthetic 之前），
        // 新版 core 才提供；旧 daemon 保持 null。
        AtomicReference<Integer> rawPageCount = new AtomicReference<>();
        // 失败必须传出去：过去 onError/onComplete 都是空实现，thenApply 又无条件
        // 返回「已收集到的部分条目」，于是 daemon/serve 未就绪导致的查询失败被静默
        // 降级成「这个会话没有消息」——打开标签页得到一片空白，且没有任何提示，
        // 用户一发送消息旧对话又整份冒出来。
        AtomicReference<String> failure = new AtomicReference<>();
        return request("opencode.listMessages", params, new DaemonBridge.DaemonOutputCallback() {
            @Override
            public void onLine(String line) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.charAt(0) != '{') {
                    return;
                }
                try {
                    JsonObject obj = JsonParser.parseString(trimmed).getAsJsonObject();
                    if (obj.has("messagesStart") && obj.get("messagesStart").getAsBoolean()) {
                        announcedCount.set(obj.has("count") && !obj.get("count").isJsonNull()
                                ? obj.get("count").getAsInt() : -1);
                    } else if (obj.has("messagesDone") && obj.get("messagesDone").getAsBoolean()) {
                        // 游标只在这条终态行上；缺省（旧 daemon）时退化为「无更早页」。
                        if (obj.has("nextCursor") && !obj.get("nextCursor").isJsonNull()) {
                            nextCursor.set(obj.get("nextCursor").getAsString());
                        }
                        if (obj.has("previousCursor") && !obj.get("previousCursor").isJsonNull()) {
                            previousCursor.set(obj.get("previousCursor").getAsString());
                        }
                        hasEarlier.set(obj.has("hasEarlier") && obj.get("hasEarlier").getAsBoolean());
                        if (obj.has("rawCount") && !obj.get("rawCount").isJsonNull()) {
                            rawPageCount.set(obj.get("rawCount").getAsInt());
                        }
                    } else if (obj.has("messageEntry") && obj.get("messageEntry").isJsonObject()) {
                        entries.add(obj.getAsJsonObject("messageEntry"));
                    } else if (obj.has("messages") && obj.get("messages").isJsonArray()) {
                        entries.addAll(obj.getAsJsonArray("messages"));
                    }
                } catch (Exception ignored) {
                }
            }

            @Override
            public void onStderr(String text) {
                LOG.debug("[OpenCode] stderr: " + text);
            }

            @Override
            public void onError(String error) {
                if (error != null && !error.isBlank()) {
                    failure.compareAndSet(null, error);
                }
            }

            @Override
            public void onComplete(boolean success) {
                if (!success) {
                    failure.compareAndSet(null, "opencode.listMessages did not complete successfully");
                }
            }
        }).thenApply(success -> {
            String error = failure.get();
            if (error != null || !success) {
                throw new IllegalStateException(
                        error != null ? error : "opencode.listMessages failed");
            }
            int announced = announcedCount.get();
            if (announced > 0 && entries.size() != announced) {
                // 播报与实收不一致 = 响应行在路上被弄丢了（典型原因：被按 session
                // 路由到了别处）。必须报错：静默返回空列表会把「加载失败」伪装成
                // 「空会话」，用户看到空白页面且无从判断。
                PluginFileLogger.error("DAEMON", "opencode.listMessages announced " + announced
                        + " entries for session " + sessionId + " but collected " + entries.size()
                        + " — response lines were routed elsewhere");
                throw new IllegalStateException(
                        "opencode.listMessages for session " + sessionId + " announced " + announced
                                + " entries but collected " + entries.size());
            }
            String next = nextCursor.get();
            // 「还有更早」不能数 entries：daemon 已经把 idle/synthetic 等非转录
            // 记录过滤掉，一页满 200 条到这里可能只剩 190 条，于是满页被误判成
            // 末页，历史在点了第一次「更早」之后就再也翻不动。
            //
            // 新版 core 用 rawCount（过滤前的服务端条数）给出精确的 hasEarlier；
            // 旧 core 没有这个字段时退回 VSCode 的口径（有游标就当有更早，翻到
            // 空页再收口）——这些引擎的最后一页也可能给游标，最坏多点一次。
            boolean earlier = rawPageCount.get() != null
                    ? hasEarlier.get()
                    : (hasEarlier.get() || (next != null && !next.isEmpty()));
            return new MessagePage(
                    entries,
                    next == null ? null : next,
                    previousCursor.get(),
                    earlier);
        });
    }

    /** A page of the transcript plus the cursors that walk the transcript. */
    public record MessagePage(
            JsonArray messages,
            String nextCursor,
            String previousCursor,
            boolean hasEarlier) {
    }

    public CompletableFuture<JsonElement> getSessionInfo(String sessionId, String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("directory", cwd != null ? cwd : "");
        return requestJson("opencode.getSessionInfo", params);
    }

    public CompletableFuture<JsonElement> findFiles(String query, String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("query", query != null ? query : "");
        params.addProperty("directory", cwd != null ? cwd : "");
        return requestJson("opencode.findFiles", params);
    }

    /**
     * List one directory level of the project (opencode `fs.list`).
     *
     * <p>This is the "@" navigation half: an empty query has no fuzzy text and
     * {@code fs.find} answers with an empty array, so the directory must be
     * enumerated by the server instead of the IDE.</p>
     *
     * @param path directory relative to {@code cwd}; {@code ""} is the root
     * @param cwd  project directory the listing is scoped to
     */
    public CompletableFuture<JsonElement> listFiles(String path, String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("path", path != null ? path : "");
        params.addProperty("directory", cwd != null ? cwd : "");
        return requestJson("opencode.listFiles", params);
    }

    public CompletableFuture<JsonElement> listAgents(String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("directory", cwd != null ? cwd : "");
        return requestJson("opencode.listAgents", params);
    }

    public CompletableFuture<JsonElement> listCommands(String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("directory", cwd != null ? cwd : "");
        return requestJson("opencode.listCommands", params);
    }

    public CompletableFuture<JsonElement> listMcpServers(String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("directory", cwd != null ? cwd : "");
        return requestJson("opencode.listMcpServers", params);
    }

    public CompletableFuture<JsonElement> getMcpStatus(String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("directory", cwd != null ? cwd : "");
        return requestJson("opencode.getMcpStatus", params);
    }

    public CompletableFuture<JsonElement> listSessions(String cwd, int limit) {
        JsonObject params = new JsonObject();
        params.addProperty("directory", cwd != null ? cwd : "");
        if (limit > 0) {
            params.addProperty("limit", limit);
        }
        return requestJson("opencode.listSessions", params);
    }

    /**
     * Sessions spawned by {@code parentSessionId}. Used only for subagent
     * transcripts: the parent tool part carries the child id once it settles,
     * and this query covers the window while it is still running.
     */
    public CompletableFuture<JsonElement> listChildSessions(String parentSessionId, String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("directory", cwd != null ? cwd : "");
        params.addProperty("parentID", parentSessionId != null ? parentSessionId : "");
        params.addProperty("limit", 200);
        return requestJson("opencode.listSessions", params);
    }

    /**
     * Canonical subagent transcript + status.
     *
     * <p>core owns the child-session lookup, the transcript read, and the
     * terminal-state rule, because it is the only layer that knows the opencode
     * version and the SSE lifecycle. The host forwards the result unchanged.</p>
     */
    public CompletableFuture<JsonElement> getSubagentHistory(
            String parentSessionId,
            String toolUseId,
            String description,
            String cwd,
            boolean poll
    ) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", parentSessionId != null ? parentSessionId : "");
        params.addProperty("toolUseId", toolUseId != null ? toolUseId : "");
        params.addProperty("directory", cwd != null ? cwd : "");
        if (description != null && !description.isBlank()) {
            params.addProperty("description", description);
        }
        if (poll) {
            params.addProperty("poll", true);
        }
        return requestJson("opencode.getSubagentHistory", params);
    }

    /**
     * Canonical status for every background subagent in one session.
     *
     * <p>Called once per history load: a transcript only persists the launch
     * acknowledgement, so a reopened session would otherwise show a finished
     * child as running forever. Core owns the child-session lookup; the host
     * never branches on the engine.</p>
     */
    public CompletableFuture<JsonElement> getSessionSubagents(String sessionId, String cwd, int limit) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("directory", cwd != null ? cwd : "");
        if (limit > 0) {
            params.addProperty("limit", limit);
        }
        return requestJson("opencode.getSessionSubagents", params);
    }

    public CompletableFuture<JsonElement> deleteSession(String sessionId, String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("directory", cwd != null ? cwd : "");
        return requestJson("opencode.deleteSession", params);
    }

    public CompletableFuture<JsonElement> updateSessionTitle(String sessionId, String title, String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("title", title != null ? title : "");
        params.addProperty("directory", cwd != null ? cwd : "");
        return requestJson("opencode.updateSessionTitle", params);
    }

    public CompletableFuture<JsonElement> toggleFavorite(String sessionId, Boolean isFavorited, String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        if (isFavorited != null) {
            params.addProperty("isFavorited", isFavorited);
        }
        params.addProperty("directory", cwd != null ? cwd : "");
        return requestJson("opencode.toggleFavorite", params);
    }

    public CompletableFuture<Boolean> replyPermission(String sessionId, String requestId, String reply, String message, String directory) {
        JsonObject params = new JsonObject();
        // Daemon channel protocol (opencode-channel.js 'replyPermission'):
        // { sessionId, permissionID, reply: allow|allowAlways|deny, rejectMessage }
        // — the channel maps this vocabulary to the SDK's once/always/reject
        // and looks up the workspace directory from the session registry.
        if (sessionId != null && !sessionId.isBlank()) {
            params.addProperty("sessionId", sessionId);
        }
        if (directory != null && !directory.isBlank()) {
            params.addProperty("directory", directory);
        }
        params.addProperty("permissionID", requestId != null ? requestId : "");
        params.addProperty("reply", reply != null ? reply : "allow");
        if (message != null && !message.isBlank()) {
            params.addProperty("rejectMessage", message);
        }
        return request("opencode.replyPermission", params, noopCallback());
    }

    public CompletableFuture<Boolean> replyQuestion(String sessionId, String questionId, JsonArray answers, String directory) {
        JsonObject params = new JsonObject();
        if (sessionId != null && !sessionId.isBlank()) {
            params.addProperty("sessionId", sessionId);
        }
        if (directory != null && !directory.isBlank()) {
            params.addProperty("directory", directory);
        }
        params.addProperty("questionID", questionId != null ? questionId : "");
        params.addProperty("requestId", questionId != null ? questionId : "");
        if (answers != null) {
            params.add("answers", answers);
        }
        return request("opencode.replyQuestion", params, noopCallback());
    }

    public CompletableFuture<Boolean> replyQuestion(String requestId, JsonArray answers) {
        return replyQuestion(null, requestId, answers, null);
    }

    public CompletableFuture<Boolean> rejectQuestion(String sessionId, String questionId, String directory) {
        JsonObject params = new JsonObject();
        if (sessionId != null && !sessionId.isBlank()) {
            params.addProperty("sessionId", sessionId);
        }
        if (directory != null && !directory.isBlank()) {
            params.addProperty("directory", directory);
        }
        params.addProperty("questionID", questionId != null ? questionId : "");
        params.addProperty("requestId", questionId != null ? questionId : "");
        return request("opencode.rejectQuestion", params, noopCallback());
    }

    public CompletableFuture<Boolean> rejectQuestion(String requestId) {
        return rejectQuestion(null, requestId, null);
    }

    public CompletableFuture<Boolean> summarize(String sessionId, String cwd, String providerId, String modelId) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("directory", cwd != null ? cwd : "");
        params.addProperty("providerID", providerId != null ? providerId : "");
        params.addProperty("modelID", modelId != null ? modelId : "");
        return request("opencode.summarize", params, noopCallback());
    }

    public CompletableFuture<Boolean> revert(String sessionId, String cwd, String messageID) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("directory", cwd != null ? cwd : "");
        if (messageID != null) {
            params.addProperty("messageID", messageID);
        }
        return request("opencode.revert", params, noopCallback());
    }

    public CompletableFuture<Boolean> unrevert(String sessionId, String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("directory", cwd != null ? cwd : "");
        return request("opencode.unrevert", params, noopCallback());
    }

    public CompletableFuture<Boolean> fork(String sessionId, String cwd, String messageID) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("directory", cwd != null ? cwd : "");
        if (messageID != null) {
            params.addProperty("messageID", messageID);
        }
        return request("opencode.fork", params, noopCallback());
    }

    public CompletableFuture<JsonElement> getContextUsage(String sessionId, String cwd) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId != null ? sessionId : "");
        params.addProperty("directory", cwd != null ? cwd : "");
        return requestJson("opencode.getContextUsage", params);
    }

    private JsonArray buildAttachmentArray(List<OpencodeSession.Attachment> attachments) {
        JsonArray arr = new JsonArray();
        for (OpencodeSession.Attachment attachment : attachments) {
            if (attachment == null) {
                continue;
            }
            JsonObject o = new JsonObject();
            o.addProperty("fileName", attachment.fileName != null ? attachment.fileName : "");
            o.addProperty("mediaType", attachment.mediaType != null ? attachment.mediaType : "");
            o.addProperty("data", attachment.data != null ? attachment.data : "");
            arr.add(o);
        }
        return arr;
    }

    private static DaemonBridge.DaemonOutputCallback noopCallback() {
        return new DaemonBridge.DaemonOutputCallback() {
            @Override
            public void onLine(String line) {
            }

            @Override
            public void onStderr(String text) {
            }

            @Override
            public void onError(String error) {
            }

            @Override
            public void onComplete(boolean success) {
            }
        };
    }
}
