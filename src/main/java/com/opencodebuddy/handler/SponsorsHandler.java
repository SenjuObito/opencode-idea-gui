package com.opencodebuddy.handler;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.opencodebuddy.handler.core.BaseMessageHandler;
import com.opencodebuddy.handler.core.HandlerContext;
import com.opencodebuddy.tab.TabEvent;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Host-side online SPONSORS.md fetcher for opencode-idea-gui.
 * Emits `sponsors.received` with parsed sponsor entries; on failure emits
 * `{ ok: false }` so the webview silently falls back to bundled sponsors.ts.
 */
public class SponsorsHandler extends BaseMessageHandler {

    private static final Logger LOG = Logger.getInstance(SponsorsHandler.class);
    private static final String[] SUPPORTED_TYPES = {"get_sponsors"};
    private static final String GITHUB_SPONSORS_RAW_URL =
            "https://raw.githubusercontent.com/SenjuObito/opencode-idea-gui/main/SPONSORS.md";
    private static final Duration TIMEOUT = Duration.ofSeconds(6);

    private static final Pattern ZH_DATE_PATTERN = Pattern.compile("(\\d{4})年(\\d{1,2})月(\\d{1,2})日");
    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("(\\d{4})-(\\d{1,2})-(\\d{1,2})");
    private static final Pattern NUMBER_PATTERN = Pattern.compile("(\\d+(?:\\.\\d+)?)");

    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public SponsorsHandler(HandlerContext context) {
        super(context);
    }

    @Override
    public String[] getSupportedTypes() {
        return SUPPORTED_TYPES;
    }

    @Override
    public boolean handle(String type, String content) {
        if (!"get_sponsors".equals(type)) {
            return false;
        }
        prefetch();
        return true;
    }

    public void prefetch() {
        if (inFlight.compareAndSet(false, true)) {
            ApplicationManager.getApplication().executeOnPooledThread(this::fetchSponsors);
        }
    }

    private void fetchSponsors() {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(GITHUB_SPONSORS_RAW_URL))
                    .timeout(TIMEOUT)
                    .header("Accept", "text/plain; charset=utf-8")
                    .header("User-Agent", "opencode-idea-gui")
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("SPONSORS.md HTTP " + resp.statusCode());
            }
            JsonArray sponsors = parseSponsorsMarkdown(resp.body());
            if (sponsors.size() == 0) {
                throw new IllegalStateException("Parsed 0 sponsor entries from SPONSORS.md");
            }
            LOG.info("Fetched " + sponsors.size() + " sponsors from GitHub");
            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            result.add("sponsors", sponsors);
            publish(result);
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            LOG.warn("Failed to fetch online SPONSORS.md: " + msg);
            JsonObject result = new JsonObject();
            result.addProperty("ok", false);
            result.addProperty("error", msg);
            publish(result);
        } finally {
            inFlight.set(false);
        }
    }

    private void publish(JsonObject result) {
        context.publishEvent(TabEvent.of("sponsors.received")
                .field("data", result.toString())
                .build());
    }

    static JsonArray parseSponsorsMarkdown(String raw) {
        JsonArray entries = new JsonArray();
        String[] lines = raw.split("\\r?\\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("|") || !trimmed.endsWith("|")) {
                continue;
            }
            String inner = trimmed.substring(1, trimmed.length() - 1);
            String[] rawCells = inner.split("\\|", -1);
            if (rawCells.length < 3) {
                continue;
            }
            String name = rawCells[0].trim();
            String amountLabel = rawCells[1].trim();
            String dateCell = rawCells[2].trim();

            if (name.isEmpty() || "名称".equals(name) || "name".equalsIgnoreCase(name)) {
                continue;
            }
            boolean isSeparator = true;
            for (String c : rawCells) {
                if (!c.trim().matches(":?-{2,}:?")) {
                    isSeparator = false;
                    break;
                }
            }
            if (isSeparator) {
                continue;
            }

            double amount = parseAmount(amountLabel);
            String date = parseDate(dateCell);
            int order = entries.size() + 1;

            JsonObject obj = new JsonObject();
            obj.addProperty("id", "sponsor-" + order + "-" + (date != null ? date : "legacy"));
            obj.addProperty("order", order);
            obj.addProperty("name", name);
            obj.addProperty("amount", amount);
            obj.addProperty("amountLabel", amountLabel);
            if (date != null) {
                obj.addProperty("date", date);
            } else {
                obj.add("date", com.google.gson.JsonNull.INSTANCE);
            }
            entries.add(obj);
        }
        return entries;
    }

    private static double parseAmount(String label) {
        Matcher m = NUMBER_PATTERN.matcher(label.replace(",", ""));
        if (!m.find()) {
            return 0;
        }
        try {
            return Double.parseDouble(m.group(1));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String parseDate(String raw) {
        String value = raw.trim();
        if (value.isEmpty() || "-".equals(value) || "—".equals(value)) {
            return null;
        }
        Matcher zh = ZH_DATE_PATTERN.matcher(value);
        if (zh.find()) {
            return String.format("%s-%02d-%02d",
                    zh.group(1), Integer.parseInt(zh.group(2)), Integer.parseInt(zh.group(3)));
        }
        Matcher iso = ISO_DATE_PATTERN.matcher(value);
        if (iso.find()) {
            return String.format("%s-%02d-%02d",
                    iso.group(1), Integer.parseInt(iso.group(2)), Integer.parseInt(iso.group(3)));
        }
        return null;
    }
}
