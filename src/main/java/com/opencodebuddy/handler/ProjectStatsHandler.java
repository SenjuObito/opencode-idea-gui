package com.opencodebuddy.handler;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.opencodebuddy.handler.core.BaseMessageHandler;
import com.opencodebuddy.handler.core.HandlerContext;
import com.opencodebuddy.tab.TabEvent;
import com.opencodebuddy.util.GithubRateLimit;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Host-side fetcher for JetBrains Marketplace downloads & GitHub stars.
 * Falls back to shields.io when api.github.com is rate-limited (403).
 */
public class ProjectStatsHandler extends BaseMessageHandler {

    private static final Logger LOG = Logger.getInstance(ProjectStatsHandler.class);
    private static final String[] SUPPORTED_TYPES = {"get_project_stats"};
    private static final String JETBRAINS_PLUGIN_API = "https://plugins.jetbrains.com/api/plugins/34304";
    private static final String GITHUB_REPO_API = "https://api.github.com/repos/SenjuObito/opencode-idea-gui";
    private static final String SHIELDS_STARS_API =
            "https://img.shields.io/github/stars/SenjuObito/opencode-idea-gui.json";
    private static final Duration TIMEOUT = Duration.ofSeconds(6);
    private static final long CACHE_TTL_MS = 10 * 60 * 1000L;
    private static final Pattern COMPACT_COUNT = Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)([kKmM])?$");

    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    private volatile JsonObject cache;
    private volatile long cacheTimeMs = 0L;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public ProjectStatsHandler(HandlerContext context) {
        super(context);
    }

    @Override
    public String[] getSupportedTypes() {
        return SUPPORTED_TYPES;
    }

    @Override
    public boolean handle(String type, String content) {
        if (!"get_project_stats".equals(type)) {
            return false;
        }
        prefetch();
        return true;
    }

    /**
     * SWR prefetch: push persisted cache immediately when available, then refresh
     * in the background if stale or missing key fields.
     */
    public void prefetch() {
        JsonObject stored = this.cache;
        long storedTime = this.cacheTimeMs;
        if (stored == null) {
            try {
                JsonObject disk = context.getSettingsService().getProjectStatsCache();
                if (disk != null) {
                    stored = disk;
                    storedTime = disk.has("fetchedAt") && disk.get("fetchedAt").isJsonPrimitive()
                            ? disk.get("fetchedAt").getAsLong()
                            : 0L;
                    this.cache = stored;
                    this.cacheTimeMs = storedTime;
                }
            } catch (Exception ignored) {
                // Non-fatal: fall through to fresh fetch.
            }
        }
        if (stored != null) {
            publish(stored);
        }
        boolean isFresh = stored != null
                && stored.has("downloads")
                && stored.has("stars")
                && System.currentTimeMillis() - storedTime < CACHE_TTL_MS;
        if (!isFresh && inFlight.compareAndSet(false, true)) {
            ApplicationManager.getApplication().executeOnPooledThread(this::fetchStats);
        }
    }

    private void fetchStats() {
        try {
            Long downloads = fetchMarketplaceDownloads();
            Long stars = fetchGithubStars();
            JsonObject payload = new JsonObject();
            if (downloads != null) {
                payload.addProperty("downloads", downloads);
            }
            if (stars != null) {
                payload.addProperty("stars", stars);
            }
            payload.addProperty("fetchedAt", System.currentTimeMillis());
            if (downloads != null || stars != null) {
                this.cache = payload;
                this.cacheTimeMs = System.currentTimeMillis();
                try {
                    context.getSettingsService().setProjectStatsCache(payload);
                } catch (Exception e) {
                    LOG.warn("Failed to persist project stats cache: " + e.getMessage());
                }
            }
            LOG.info("Stats fetched: downloads=" + downloads + " stars=" + stars);
            publish(payload);
        } finally {
            inFlight.set(false);
        }
    }

    private Long fetchMarketplaceDownloads() {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(JETBRAINS_PLUGIN_API))
                    .timeout(TIMEOUT)
                    .header("Accept", "application/json")
                    .header("User-Agent", "opencode-idea-gui")
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("JetBrains API " + resp.statusCode());
            }
            JsonObject data = JsonParser.parseString(resp.body()).getAsJsonObject();
            if (data.has("downloads") && data.get("downloads").isJsonPrimitive()) {
                return data.get("downloads").getAsLong();
            }
            return null;
        } catch (Exception e) {
            LOG.warn("Failed to fetch JetBrains Marketplace stats: " + e.getMessage());
            return null;
        }
    }

    private Long fetchGithubStars() {
        java.util.concurrent.CompletableFuture<Long> apiFuture = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            if (GithubRateLimit.isRateLimited()) {
                return null;
            }
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(GITHUB_REPO_API))
                        .timeout(TIMEOUT)
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "opencode-idea-gui")
                        .GET()
                        .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    JsonObject data = JsonParser.parseString(resp.body()).getAsJsonObject();
                    if (data.has("stargazers_count") && data.get("stargazers_count").isJsonPrimitive()) {
                        return data.get("stargazers_count").getAsLong();
                    }
                }
                if (resp.statusCode() == 403) {
                    GithubRateLimit.recordFromHeaders(resp.headers());
                }
                LOG.warn("GitHub API returned " + resp.statusCode());
            } catch (Exception e) {
                LOG.warn("Failed to fetch GitHub stars via API: " + e.getMessage());
            }
            return null;
        });

        java.util.concurrent.CompletableFuture<Long> shieldsFuture = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(SHIELDS_STARS_API))
                        .timeout(TIMEOUT)
                        .header("Accept", "application/json")
                        .header("User-Agent", "opencode-idea-gui")
                        .GET()
                        .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IllegalStateException("shields.io " + resp.statusCode());
                }
                JsonObject data = JsonParser.parseString(resp.body()).getAsJsonObject();
                String raw = readString(data, "value");
                if (raw.isEmpty()) {
                    raw = readString(data, "message");
                }
                return parseCompactCount(raw);
            } catch (Exception e) {
                LOG.warn("Failed to fetch GitHub stars via shields.io: " + e.getMessage());
                return null;
            }
        });

        java.util.concurrent.CompletableFuture<Long> winner = new java.util.concurrent.CompletableFuture<>();
        java.util.function.Consumer<Long> completeIfPresent = value -> {
            if (value != null) {
                winner.complete(value);
            }
        };
        apiFuture.thenAccept(completeIfPresent);
        shieldsFuture.thenAccept(completeIfPresent);
        java.util.concurrent.CompletableFuture.allOf(apiFuture, shieldsFuture)
                .thenRun(() -> winner.complete(null));
        return winner.join();
    }

    private void publish(JsonObject payload) {
        context.publishEvent(TabEvent.of("project.stats.received")
                .field("data", payload.toString())
                .build());
    }

    private static String readString(JsonObject obj, String key) {
        if (!obj.has(key)) {
            return "";
        }
        JsonElement el = obj.get(key);
        return el.isJsonPrimitive() ? el.getAsString().trim() : "";
    }

    private static Long parseCompactCount(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        Matcher m = COMPACT_COUNT.matcher(raw.replace(",", ""));
        if (!m.matches()) {
            return null;
        }
        double value = Double.parseDouble(m.group(1));
        String suffix = m.group(2);
        if ("k".equalsIgnoreCase(suffix)) {
            return Math.round(value * 1_000.0);
        }
        if ("m".equalsIgnoreCase(suffix)) {
            return Math.round(value * 1_000_000.0);
        }
        return Math.round(value);
    }
}
