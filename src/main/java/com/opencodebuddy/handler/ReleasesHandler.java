package com.opencodebuddy.handler;

import com.google.gson.JsonArray;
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
 * Host-side GitHub Releases fetcher for opencode-idea-gui.
 * Falls back to releases.atom when api.github.com is rate-limited (403).
 */
public class ReleasesHandler extends BaseMessageHandler {

    private static final Logger LOG = Logger.getInstance(ReleasesHandler.class);
    private static final String[] SUPPORTED_TYPES = {"get_github_releases"};
    private static final String GITHUB_RELEASES_API =
            "https://api.github.com/repos/SenjuObito/opencode-idea-gui/releases?per_page=30";
    private static final String GITHUB_RELEASES_ATOM =
            "https://github.com/SenjuObito/opencode-idea-gui/releases.atom";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private static final Pattern ENTRY_PATTERN = Pattern.compile("<entry>([\\s\\S]*?)</entry>", Pattern.CASE_INSENSITIVE);
    private static final Pattern ID_TAG_PATTERN = Pattern.compile("<id>[^<]*/([^/<]+)</id>", Pattern.CASE_INSENSITIVE);
    private static final Pattern UPDATED_PATTERN = Pattern.compile("<updated>([^<]+)</updated>", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONTENT_PATTERN = Pattern.compile("<content[^>]*>([\\s\\S]*?)</content>", Pattern.CASE_INSENSITIVE);

    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public ReleasesHandler(HandlerContext context) {
        super(context);
    }

    @Override
    public String[] getSupportedTypes() {
        return SUPPORTED_TYPES;
    }

    @Override
    public boolean handle(String type, String content) {
        if (!"get_github_releases".equals(type)) {
            return false;
        }
        prefetch();
        return true;
    }

    public void prefetch() {
        if (inFlight.compareAndSet(false, true)) {
            ApplicationManager.getApplication().executeOnPooledThread(this::fetchReleases);
        }
    }

    private void fetchReleases() {
        String apiError = "";
        try {
            if (!GithubRateLimit.isRateLimited()) {
                try {
                    HttpRequest req = HttpRequest.newBuilder(URI.create(GITHUB_RELEASES_API))
                            .timeout(TIMEOUT)
                            .header("Accept", "application/vnd.github+json")
                            .header("User-Agent", "opencode-idea-gui")
                            .GET()
                            .build();
                    HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                    if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                        JsonElement parsed = JsonParser.parseString(resp.body());
                        JsonArray releases = parsed.isJsonArray() ? parsed.getAsJsonArray() : new JsonArray();
                        LOG.info("Fetched " + releases.size() + " GitHub releases via API");
                        publishOk(releases);
                        return;
                    }
                    if (resp.statusCode() == 403) {
                        GithubRateLimit.recordFromHeaders(resp.headers());
                    }
                    apiError = "GitHub API " + resp.statusCode();
                    LOG.warn(apiError + ", falling back to releases.atom");
                } catch (Exception e) {
                    apiError = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    LOG.warn("Failed to fetch GitHub releases via API: " + apiError);
                }
            }

            try {
                HttpRequest atomReq = HttpRequest.newBuilder(URI.create(GITHUB_RELEASES_ATOM))
                        .timeout(TIMEOUT)
                        .header("User-Agent", "opencode-idea-gui")
                        .GET()
                        .build();
                HttpResponse<String> atomResp = httpClient.send(atomReq, HttpResponse.BodyHandlers.ofString());
                if (atomResp.statusCode() < 200 || atomResp.statusCode() >= 300) {
                    throw new IllegalStateException("releases.atom " + atomResp.statusCode());
                }
                JsonArray releases = parseReleasesAtom(atomResp.body());
                if (releases.size() > 0) {
                    LOG.info("Fetched " + releases.size() + " GitHub releases via atom feed");
                    publishOk(releases);
                    return;
                }
                throw new IllegalStateException("Empty releases.atom feed");
            } catch (Exception e) {
                String fallbackError = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                LOG.warn("Failed to fetch releases.atom: " + fallbackError);
                JsonObject result = new JsonObject();
                result.addProperty("ok", false);
                result.addProperty("error", !apiError.isEmpty() ? apiError : fallbackError);
                publish(result);
            }
        } finally {
            inFlight.set(false);
        }
    }

    private void publishOk(JsonArray releases) {
        JsonObject result = new JsonObject();
        result.addProperty("ok", true);
        result.add("releases", releases);
        publish(result);
    }

    private void publish(JsonObject result) {
        context.publishEvent(TabEvent.of("github.releases.received")
                .field("data", result.toString())
                .build());
    }

    private static JsonArray parseReleasesAtom(String xml) {
        JsonArray entries = new JsonArray();
        Matcher entryMatcher = ENTRY_PATTERN.matcher(xml);
        while (entryMatcher.find()) {
            String block = entryMatcher.group(1);
            Matcher idMatcher = ID_TAG_PATTERN.matcher(block);
            if (!idMatcher.find()) {
                continue;
            }
            String tag = decodeXmlEntities(idMatcher.group(1).trim());
            if (tag.isEmpty()) {
                continue;
            }
            Matcher updatedMatcher = UPDATED_PATTERN.matcher(block);
            String published = updatedMatcher.find() ? updatedMatcher.group(1).trim() : "";
            Matcher contentMatcher = CONTENT_PATTERN.matcher(block);
            String bodyHtml = contentMatcher.find() ? decodeXmlEntities(contentMatcher.group(1)) : "";

            JsonObject obj = new JsonObject();
            obj.addProperty("tag_name", tag);
            obj.addProperty("published_at", published);
            obj.addProperty("body", htmlToPlainText(bodyHtml));
            entries.add(obj);
        }
        return entries;
    }

    private static String decodeXmlEntities(String text) {
        return text
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    private static String htmlToPlainText(String html) {
        String text = html
                .replaceAll("(?i)<h[1-6][^>]*>([\\s\\S]*?)</h[1-6]>", "\n### $1\n")
                .replaceAll("(?i)<li[^>]*>([\\s\\S]*?)</li>", "- $1\n")
                .replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("(?i)</p>", "\n\n")
                .replaceAll("<[^>]+>", "");
        return decodeXmlEntities(text).replaceAll("\\n{3,}", "\n\n").trim();
    }
}
