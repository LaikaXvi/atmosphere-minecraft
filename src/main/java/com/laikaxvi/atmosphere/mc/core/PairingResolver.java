package com.laikaxvi.atmosphere.mc.core;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves Atmosphere pairing payloads 1:1 with Android (`PairingHelper.kt`), Windows (`AppModels.cs`),
 * and Slideout (`sidebar-ui.js`):
 *  - 6-character pairing codes across `ntfy.sh` (`atmpair-<code>` / `agpair-<code>`),
 *    `spoo.me` (`/stats/<code>` + non-redirecting `Location` inspection so `/pair#<b64>` fragments are preserved),
 *    `dpaste.org` (`/<code>/raw`), `is.gd`, and `da.gd` (case-tolerant for uppercase/lowercase input)
 *  - Ticket redemption via `<host>/p/<ticket>?format=json` (with HTML `atmpair://` fallback)
 *  - Offline `atmpair://<base64url>`, `agpair://<base64url>`, `https://<host>/pair#<base64url>`,
 *    two-line `https://...` + `Token: ...`, `local` localhost discovery, and raw JSON payloads
 *  - HMAC-SHA256 verified `atmsync-<sha256_24>` tunnel beacon recovery when Quick Tunnels rotate (`HTTP 530`)
 */
public final class PairingResolver {

    public record ResolvedWorld(String endpointUrl, String lanEndpointUrl, String token, String name) {
        public ResolvedWorld(String endpointUrl, String token, String name) {
            this(endpointUrl, "", token, name);
        }
    }

    public record RecoveredEndpoints(String tunnelUrl, String lanUrl) {}

    private record HealthProbeResult(boolean ok, String publicEndpointUrl, String lanEndpointUrl, String name) {}

    private static final HttpClient HTTP_NO_REDIRECT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(8))
            .build();

    private static final HttpClient HTTP_FOLLOW = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private static final Pattern P_ATM_URI = Pattern.compile("(?:atm|ag)pair://([A-Za-z0-9_\\-+/=]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern P_PAIR_FRAG = Pattern.compile("/pair#([A-Za-z0-9_\\-+/=]+)");
    private static final Pattern P_TICKET_URL = Pattern.compile("https?://\\S+/p/[A-Za-z0-9_-]+(?:\\?\\S*)?");
    private static final Pattern P_SPOO = Pattern.compile("(?:https?://)?(?:www\\.)?spoo\\.me/([A-Za-z0-9_-]{1,12})", Pattern.CASE_INSENSITIVE);
    private static final Pattern P_DPASTE = Pattern.compile("(?:https?://)?(?:www\\.)?dpaste\\.org/([A-Za-z0-9_-]{1,12})", Pattern.CASE_INSENSITIVE);
    private static final Pattern P_ISGD = Pattern.compile("(?:https?://)?(?:www\\.)?is\\.gd/([A-Za-z0-9_-]{1,12})", Pattern.CASE_INSENSITIVE);
    private static final Pattern P_DAGD = Pattern.compile("(?:https?://)?(?:www\\.)?da\\.gd/([A-Za-z0-9_-]{1,12})", Pattern.CASE_INSENSITIVE);
    private static final Pattern P_HINT_CODE = Pattern.compile(
            "(?:pair\\s*code\\s*:|code\\s*:|wi-fi\\s*code\\s*[·:-]\\s*(?:type\\s+)?|type(?:\\s+code)?\\s+)\\s*([A-Za-z0-9]{4,8})\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern P_BARE_CODE = Pattern.compile("^[A-Za-z0-9_-]{4,10}$");
    private static final Pattern P_HTTP_URL = Pattern.compile("https?://\\S+");
    private static final Pattern P_TOKEN_LINE = Pattern.compile("Token:\\s*(\\S+)", Pattern.CASE_INSENSITIVE);

    private PairingResolver() {}

    public static ResolvedWorld resolve(String rawInput) throws Exception {
        if (rawInput == null || rawInput.isBlank()) {
            throw new IllegalArgumentException("Empty pairing code or URL");
        }
        String trimmed = rawInput.trim();
        // Strip surrounding quotes if the player ran `/atm pair "k7m4p9"`
        if (trimmed.length() >= 2 && ((trimmed.startsWith("\"") && trimmed.endsWith("\""))
                || (trimmed.startsWith("'") && trimmed.endsWith("'")))) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }

        // 0. Localhost convenience shortcut (`/atm pair local`) for pairing to Atmosphere on the same PC
        if (trimmed.equalsIgnoreCase("local") || trimmed.equalsIgnoreCase("localhost")) {
            return probeLocalWorld();
        }

        // 1. Offline payload (`atmpair://`, `agpair://`, `/pair#<b64>`, raw JSON, or `URL\nToken: ...`)
        ResolvedWorld offline = tryParseOfflinePayload(trimmed);
        if (offline != null) {
            return offline;
        }

        // 2. Direct ticket URL (`https://<host>/p/<ticket>`)
        Matcher ticketMatcher = P_TICKET_URL.matcher(trimmed);
        if (ticketMatcher.find()) {
            return redeemTicketUrl(ticketMatcher.group());
        }

        // 3. Explicit short-link URLs (`spoo.me/...`, `dpaste.org/...`, `is.gd/...`, `da.gd/...`) or bare 6-char code
        String expanded = null;

        Matcher spooM = P_SPOO.matcher(trimmed);
        Matcher dpasteM = P_DPASTE.matcher(trimmed);
        Matcher isGdM = P_ISGD.matcher(trimmed);
        Matcher daGdM = P_DAGD.matcher(trimmed);
        Matcher hintM = P_HINT_CODE.matcher(trimmed);

        if (spooM.find()) {
            String slug = spooM.group(1);
            String lower = slug.toLowerCase(Locale.ROOT);
            expanded = expandSpooMe(slug);
            if (expanded == null && !slug.equals(lower)) expanded = expandSpooMe(lower);
            if (expanded == null) expanded = expandNtfy(lower);
        } else if (dpasteM.find()) {
            expanded = expandDpaste(dpasteM.group(1));
        } else if (isGdM.find()) {
            expanded = expandIsGd(isGdM.group(1));
        } else if (daGdM.find()) {
            expanded = expandDaGd(daGdM.group(1));
        } else if (P_BARE_CODE.matcher(trimmed).matches() || hintM.find()) {
            String code = P_BARE_CODE.matcher(trimmed).matches() ? trimmed : hintM.group(1);
            expanded = expandShortCodeAcrossProviders(code);
        } else if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            // Direct World base URL (`http://192.168.1.50:8766` or `http://127.0.0.1:8768`)
            return probeDirectEndpoint(trimmed);
        } else {
            // Last-chance raw base64url decode
            try {
                return decodeBase64Payload(trimmed);
            } catch (Exception ignored) {
                throw new IllegalArgumentException("Unrecognized pairing code format: " + trimmed);
            }
        }

        if (expanded == null || expanded.isBlank()) {
            throw new IllegalStateException(
                    "Pairing code '" + trimmed + "' was not found or has expired. Tap Refresh Code in your Atmosphere World and try again."
            );
        }

        return resolveExpandedTarget(expanded);
    }

    /**
     * Resolves an expanded URL/payload returned by any short-code provider (`ntfy.sh`, `spoo.me`, `dpaste.org`, etc.).
     */
    public static ResolvedWorld resolveExpandedTarget(String target) throws Exception {
        if (target == null || target.isBlank()) {
            throw new IllegalStateException("Expanded pairing target was empty");
        }
        String t = target.trim();
        ResolvedWorld offline = tryParseOfflinePayload(t);
        if (offline != null) {
            return maybeRecoverEndpointIfStale(offline);
        }
        if (t.contains("/p/")) {
            return redeemTicketUrl(t);
        }
        if (t.startsWith("http://") || t.startsWith("https://")) {
            return probeDirectEndpoint(t);
        }
        throw new IllegalStateException("Unrecognized expanded pairing payload: " + t);
    }

    /**
     * Tries every Atmosphere short-code relay in priority order with exact + lowercase normalization:
     *  1. `ntfy.sh` (`atmpair-<lower>`, `agpair-<lower>`, plus exact case if mixed) — universal relay used by
     *     both Android and Windows Worlds (and mirrored even when `spoo.me` succeeds)
     *  2. `spoo.me` (`/stats/<code>` JSON + non-redirecting `Location` header so `#<b64>` fragments survive)
     *  3. `dpaste.org` (`/<code>/raw`)
     *  4. `is.gd` & `da.gd`
     *  5. Single 1.2s retry on `ntfy.sh` to absorb fresh publish propagation delay
     */
    private static String expandShortCodeAcrossProviders(String code) {
        String clean = code.trim();
        String lower = clean.toLowerCase(Locale.ROOT);

        // 1. ntfy.sh (instant for LAN Wi-Fi, Windows hosts, and Quick Tunnels mirrored by Android)
        String hit = expandNtfyOnce(lower, clean);
        if (hit != null) return hit;

        // 2. spoo.me (exact case first, then lowercase if player typed uppercase e.g. K7M4P9)
        hit = expandSpooMe(clean);
        if (hit != null) return hit;
        if (!clean.equals(lower)) {
            hit = expandSpooMe(lower);
            if (hit != null) return hit;
        }

        // 3. dpaste.org (slugs can be mixed-case e.g. o88C1)
        hit = expandDpaste(clean);
        if (hit != null) return hit;
        if (!clean.equals(lower)) {
            hit = expandDpaste(lower);
            if (hit != null) return hit;
        }

        // 4. is.gd & da.gd
        hit = expandIsGd(clean);
        if (hit != null) return hit;
        hit = expandDaGd(clean);
        if (hit != null) return hit;

        // 5. Final ntfy.sh retry after brief propagation pause (matches PairingHelper.kt)
        try {
            Thread.sleep(1100L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return expandNtfyOnce(lower, clean);
    }

    private static String expandSpooMe(String slug) {
        String enc = urlEncode(slug);
        // Method A: POST https://spoo.me/stats/<slug> (returns {"url": "..."} without consuming or stripping fragments)
        for (String method : new String[]{"POST", "GET"}) {
            try {
                HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create("https://spoo.me/stats/" + enc))
                        .timeout(Duration.ofSeconds(7))
                        .header("Accept", "application/json")
                        .header("User-Agent", "atmosphere/1.0");
                if ("POST".equals(method)) {
                    rb.POST(HttpRequest.BodyPublishers.noBody());
                } else {
                    rb.GET();
                }
                HttpResponse<String> resp = HTTP_FOLLOW.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                String body = resp.body() == null ? "" : resp.body().trim();
                if (resp.statusCode() >= 200 && resp.statusCode() < 300 && body.startsWith("{")) {
                    JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
                    String u = getStr(obj, "url", "");
                    if (isValidExpandedTarget(u)) return u;
                }
            } catch (Exception ignored) {}
        }

        // Method B: Inspect HTTP 301/302 Location header WITHOUT following redirects!
        // Following redirects would drop `#<base64>` fragments on `/pair#<b64>` URLs and hit `/pair` -> 404.
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://spoo.me/" + enc))
                    .timeout(Duration.ofSeconds(7))
                    .header("User-Agent", "atmosphere/1.0")
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP_NO_REDIRECT.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            Optional<String> loc = resp.headers().firstValue("Location");
            if (loc.isPresent() && isValidExpandedTarget(loc.get().trim())) {
                return loc.get().trim();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String expandNtfy(String slug) {
        String lower = slug.toLowerCase(Locale.ROOT);
        String hit = expandNtfyOnce(lower, slug);
        if (hit != null) return hit;
        try {
            Thread.sleep(1100L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return expandNtfyOnce(lower, slug);
    }

    private static String expandNtfyOnce(String lowerSlug, String exactSlug) {
        String encLower = urlEncode(lowerSlug);
        String[] topics = lowerSlug.equals(exactSlug)
                ? new String[]{"atmpair-" + encLower, "agpair-" + encLower}
                : new String[]{"atmpair-" + encLower, "atmpair-" + urlEncode(exactSlug), "agpair-" + encLower};

        for (String topic : topics) {
            // 1. NDJSON cache query (`?poll=1&since=all`)
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create("https://ntfy.sh/" + topic + "/json?poll=1&since=all"))
                        .timeout(Duration.ofSeconds(7))
                        .header("Accept", "application/x-ndjson, application/json")
                        .header("User-Agent", "atmosphere/1.0")
                        .GET()
                        .build();
                HttpResponse<String> resp = HTTP_FOLLOW.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                String body = resp.body() == null ? "" : resp.body().trim();
                if (resp.statusCode() >= 200 && resp.statusCode() < 300 && !body.isEmpty()) {
                    String latest = extractLatestNtfyMessage(body);
                    if (latest != null) return latest;
                }
            } catch (Exception ignored) {}

            // 2. Raw fallback (`/raw?poll=1&since=all`) matching Windows AppModels.cs
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create("https://ntfy.sh/" + topic + "/raw?poll=1&since=all"))
                        .timeout(Duration.ofSeconds(6))
                        .header("User-Agent", "atmosphere/1.0")
                        .GET()
                        .build();
                HttpResponse<String> resp = HTTP_FOLLOW.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                String body = resp.body() == null ? "" : resp.body().trim();
                if (resp.statusCode() >= 200 && resp.statusCode() < 300 && !body.isEmpty()) {
                    String[] lines = body.split("\\r?\\n");
                    for (int i = lines.length - 1; i >= 0; i--) {
                        String cand = lines[i].trim();
                        if (isValidExpandedTarget(cand)) return cand;
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    static String extractLatestNtfyMessage(String ndjsonBody) {
        String latest = null;
        for (String line : ndjsonBody.split("\\r?\\n")) {
            String t = line.trim();
            if (!t.startsWith("{")) continue;
            try {
                JsonObject obj = JsonParser.parseString(t).getAsJsonObject();
                if ("message".equals(getStr(obj, "event", ""))) {
                    String msg = getStr(obj, "message", "");
                    if (isValidExpandedTarget(msg)) {
                        latest = msg;
                    }
                }
            } catch (Exception ignored) {}
        }
        return latest;
    }

    private static String expandDpaste(String slug) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://dpaste.org/" + urlEncode(slug) + "/raw"))
                    .timeout(Duration.ofSeconds(7))
                    .header("User-Agent", "atmosphere/1.0")
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP_FOLLOW.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null) {
                String first = resp.body().lines().findFirst().orElse("").trim();
                if (isValidExpandedTarget(first)) return first;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String expandIsGd(String slug) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://is.gd/forward.php?format=json&shorturl=" + urlEncode(slug)))
                    .timeout(Duration.ofSeconds(6))
                    .header("Accept", "application/json")
                    .header("User-Agent", "atmosphere/1.0")
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP_FOLLOW.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String body = resp.body() == null ? "" : resp.body().trim();
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && body.startsWith("{")) {
                String u = getStr(JsonParser.parseString(body).getAsJsonObject(), "url", "");
                if (isValidExpandedTarget(u)) return u;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String expandDaGd(String slug) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://da.gd/coshorten/" + urlEncode(slug)))
                    .timeout(Duration.ofSeconds(6))
                    .header("User-Agent", "atmosphere/1.0")
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP_FOLLOW.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null) {
                String first = resp.body().lines().findFirst().orElse("").trim();
                if (isValidExpandedTarget(first)) return first;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static ResolvedWorld redeemTicketUrl(String ticketUrl) throws Exception {
        String cleanUrl = ticketUrl.trim();
        String withJson = cleanUrl.contains("format=json")
                ? cleanUrl
                : cleanUrl + (cleanUrl.contains("?") ? "&" : "?") + "format=json";

        HttpRequest req = HttpRequest.newBuilder(URI.create(withJson))
                .timeout(Duration.ofSeconds(12))
                .header("Accept", "application/json")
                .header("User-Agent", "atmosphere/1.0")
                .GET()
                .build();
        HttpResponse<String> resp = HTTP_FOLLOW.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        int status = resp.statusCode();
        String body = resp.body() == null ? "" : resp.body().trim();

        if (status == 410) {
            throw new IllegalStateException("Pairing ticket expired — tap Refresh Code on your Atmosphere World and pair again.");
        }
        if (status == 530 || status == 502 || status == 504) {
            throw new IllegalStateException("World Quick Tunnel rotated (HTTP " + status + ") — tap Refresh Code on your Atmosphere World and pair again.");
        }
        if (status < 200 || status >= 300) {
            throw new IllegalStateException("World ticket endpoint returned HTTP " + status + " (" + cleanUrl + ")");
        }

        ResolvedWorld parsed = tryParseOfflinePayload(body);
        if (parsed != null) {
            return maybeRecoverEndpointIfStale(parsed);
        }
        throw new IllegalStateException("Unrecognized ticket response from World (" + cleanUrl + ")");
    }

    private static ResolvedWorld probeLocalWorld() throws Exception {
        int[] ports = new int[]{8768, 8766};
        for (int port : ports) {
            String base = "http://127.0.0.1:" + port;
            try {
                return probeDirectEndpoint(base);
            } catch (Exception ignored) {}
        }
        throw new IllegalStateException("No local Atmosphere World detected on 127.0.0.1:8768 or 127.0.0.1:8766.");
    }

    private static ResolvedWorld probeDirectEndpoint(String endpointUrl) throws Exception {
        String clean = normalizeEndpointUrl(endpointUrl);
        for (String path : new String[]{"/node-info", "/health", "/"}) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(clean + path))
                        .timeout(Duration.ofSeconds(5))
                        .header("Accept", "application/json")
                        .GET()
                        .build();
                HttpResponse<String> resp = HTTP_FOLLOW.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    String name = "Atmosphere World";
                    String body = resp.body() == null ? "" : resp.body().trim();
                    if (body.startsWith("{")) {
                        JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
                        name = getStr(obj, "name", name);
                    }
                    return new ResolvedWorld(clean, "", name);
                }
            } catch (Exception ignored) {}
        }
        throw new IllegalStateException("Could not reach Atmosphere World at " + clean);
    }

    /**
     * Parses any self-contained offline pairing string (`atmpair://`, `agpair://`, `/pair#<b64>`,
     * raw JSON `{ "url": ... }`, or two-line `https://...\nToken: ...`) without network I/O.
     */
    public static ResolvedWorld tryParseOfflinePayload(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();

        // 1. Raw JSON object
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            try {
                return parseJsonPayload(trimmed);
            } catch (Exception ignored) {}
        }

        // 2. atmpair://<b64> or agpair://<b64> anywhere in text/HTML
        Matcher atmM = P_ATM_URI.matcher(trimmed);
        if (atmM.find()) {
            try {
                return decodeBase64Payload(atmM.group(1));
            } catch (Exception ignored) {}
        }

        // 3. /pair#<b64> fragment anywhere in URL/text
        Matcher fragM = P_PAIR_FRAG.matcher(trimmed);
        if (fragM.find()) {
            try {
                return decodeBase64Payload(fragM.group(1));
            } catch (Exception ignored) {}
        }

        // 4. Two-line "https://.../chat\nToken: ..."
        Matcher urlM = P_HTTP_URL.matcher(trimmed);
        Matcher tokM = P_TOKEN_LINE.matcher(trimmed);
        if (urlM.find() && tokM.find()) {
            return new ResolvedWorld(normalizeEndpointUrl(urlM.group()), tokM.group(1).trim(), "Atmosphere World");
        }

        return null;
    }

    public static ResolvedWorld decodeBase64Payload(String b64) {
        String clean = b64.trim().replace('-', '+').replace('_', '/');
        int mod = clean.length() % 4;
        if (mod > 0) clean += "====".substring(mod);
        byte[] bytes = Base64.getDecoder().decode(clean);
        return parseJsonPayload(new String(bytes, StandardCharsets.UTF_8));
    }

    private static ResolvedWorld parseJsonPayload(String jsonStr) {
        JsonObject obj = JsonParser.parseString(jsonStr).getAsJsonObject();
        String url = getStr(obj, "url",
                getStr(obj, "endpointUrl",
                        getStr(obj, "endpoint",
                                getStr(obj, "u", ""))));
        String tok = getStr(obj, "token",
                getStr(obj, "apiKey",
                        getStr(obj, "t", "")));
        String name = getStr(obj, "name",
                getStr(obj, "label",
                        getStr(obj, "n", "Atmosphere World")));
        String lan = getStr(obj, "lanUrl",
                getStr(obj, "lanEndpointUrl",
                        getStr(obj, "lanEndpoint", "")));
        if (url.isBlank() && !lan.isBlank()) {
            url = lan;
        }
        if (url.isBlank()) {
            throw new IllegalArgumentException("Pairing payload missing 'url'");
        }
        String normUrl = normalizeEndpointUrl(url);
        String normLan = lan.isBlank() ? "" : normalizeEndpointUrl(lan);
        if (normLan.equals(normUrl)) normLan = "";
        return new ResolvedWorld(normUrl, normLan, tok, name);
    }

    /**
     * Live verification & endpoint selection used by `/atm pair` and short-code expansion:
     *  1. If `lanEndpointUrl` is present (same Wi-Fi LAN), probes it first (2.0s) — direct LAN gives 1ms latency
     *     and never breaks when Cloudflare Quick Tunnels rotate or APK updates restart the tunnel.
     *  2. Probes `endpointUrl` (`/health` with Bearer token, capturing fresh `publicEndpointUrl` / `lanEndpointUrl`).
     *  3. If neither responds (e.g. cold-start 3s warmup tunnel just recycled, or APK update rotated the tunnel),
     *     queries the HMAC-signed `atmsync-` beacon on `ntfy.sh` (with 1.5s retry) and probes the recovered URLs.
     */
    public static ResolvedWorld verifyAndSelectLiveWorld(ResolvedWorld rw) {
        return maybeRecoverEndpointIfStale(rw);
    }

    private static ResolvedWorld maybeRecoverEndpointIfStale(ResolvedWorld rw) {
        if (rw == null) return null;
        String tok = rw.token() == null ? "" : rw.token().trim();
        String primary = rw.endpointUrl() == null ? "" : rw.endpointUrl().trim();
        String lan = rw.lanEndpointUrl() == null ? "" : rw.lanEndpointUrl().trim();

        // 1. Prefer direct LAN endpoint when on the same Wi-Fi network
        if (!lan.isEmpty()) {
            HealthProbeResult lanProbe = probeHealthWithAuth(lan, tok, 2200);
            if (lanProbe.ok()) {
                String pubBackup = !lanProbe.publicEndpointUrl().isEmpty() ? lanProbe.publicEndpointUrl() : primary;
                String bestName = !lanProbe.name().isEmpty() ? lanProbe.name() : rw.name();
                return new ResolvedWorld(lan, pubBackup, tok, bestName);
            }
        }

        // 2. Probe primary endpoint
        if (!primary.isEmpty()) {
            int timeout = isLoopbackUrl(primary) ? 1200 : 4500;
            HealthProbeResult priProbe = probeHealthWithAuth(primary, tok, timeout);
            if (priProbe.ok()) {
                String freshLan = !priProbe.lanEndpointUrl().isEmpty() ? priProbe.lanEndpointUrl() : lan;
                // If `/health` advertised a reachable LAN IP on our Wi-Fi, test it quickly so we can upgrade to direct LAN!
                if (!freshLan.isEmpty() && !freshLan.equals(primary)) {
                    if (probeHealthWithAuth(freshLan, tok, 1500).ok()) {
                        return new ResolvedWorld(freshLan, primary, tok, rw.name());
                    }
                }
                return new ResolvedWorld(primary, freshLan, tok, rw.name());
            }
        }

        // 3. Primary & LAN both unreachable or rotated (e.g. APK update MY_PACKAGE_REPLACED or 3s warmup recycle):
        //    query the World's HMAC-SHA256 signed `atmsync-` beacon on ntfy.sh!
        if (!tok.isEmpty()) {
            for (int attempt = 0; attempt < 2; attempt++) {
                RecoveredEndpoints rec = recoverRotatedEndpoints(tok);
                if (rec != null) {
                    if (!rec.lanUrl().isEmpty() && !isLoopbackUrl(rec.lanUrl())) {
                        if (probeHealthWithAuth(rec.lanUrl(), tok, 2000).ok()) {
                            String backup = !rec.tunnelUrl().isEmpty() ? rec.tunnelUrl() : primary;
                            return new ResolvedWorld(rec.lanUrl(), backup, tok, rw.name());
                        }
                    }
                    if (!rec.tunnelUrl().isEmpty()) {
                        if (probeHealthWithAuth(rec.tunnelUrl(), tok, 5000).ok() || attempt == 1) {
                            String backupLan = !rec.lanUrl().isEmpty() ? rec.lanUrl() : lan;
                            return new ResolvedWorld(rec.tunnelUrl(), backupLan, tok, rw.name());
                        }
                    }
                }
                if (attempt == 0) {
                    try {
                        Thread.sleep(1500L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        return rw;
    }

    /**
     * Self-heals `config.worldEndpoint` / `config.worldLanEndpoint` mid-session whenever a `/chat` or `/mc/sync`
     * request hits a dead/rotated tunnel or unreachable IP after an APK update or Wi-Fi change.
     * Returns the newly selected working base URL, or null if no alternate live endpoint could be verified.
     */
    public static String resolveWorkingEndpoint(AtmosphereConfig config, String failedEndpoint) {
        if (config == null) return null;
        String tok = config.worldToken == null ? "" : config.worldToken.trim();
        String curPri = config.worldEndpoint == null ? "" : normalizeEndpointUrl(config.worldEndpoint);
        String curLan = config.worldLanEndpoint == null ? "" : normalizeEndpointUrl(config.worldLanEndpoint);
        String failed = failedEndpoint == null ? "" : normalizeEndpointUrl(failedEndpoint);

        // 1. Try stored alternate endpoint (LAN <-> Tunnel) immediately
        for (String alt : new String[]{curLan, curPri}) {
            if (!alt.isEmpty() && !alt.equals(failed)) {
                HealthProbeResult pr = probeHealthWithAuth(alt, tok, 2500);
                if (pr.ok()) {
                    promoteWorkingEndpoint(config, alt, alt.equals(curLan) ? curPri : curLan, pr);
                    return config.worldEndpoint;
                }
            }
        }

        // 2. Query HMAC-signed `atmsync-` beacon on ntfy.sh (recovers new tunnel & LAN IP published after APK updates)
        if (!tok.isEmpty()) {
            RecoveredEndpoints rec = recoverRotatedEndpoints(tok);
            if (rec != null) {
                if (!rec.lanUrl().isEmpty() && !isLoopbackUrl(rec.lanUrl())) {
                    HealthProbeResult lanPr = probeHealthWithAuth(rec.lanUrl(), tok, 2200);
                    if (lanPr.ok()) {
                        String backup = !rec.tunnelUrl().isEmpty() ? rec.tunnelUrl() : curPri;
                        promoteWorkingEndpoint(config, rec.lanUrl(), backup, lanPr);
                        return config.worldEndpoint;
                    }
                }
                if (!rec.tunnelUrl().isEmpty()) {
                    HealthProbeResult tunPr = probeHealthWithAuth(rec.tunnelUrl(), tok, 5000);
                    if (tunPr.ok() || !rec.tunnelUrl().equals(failed)) {
                        String backup = !rec.lanUrl().isEmpty() ? rec.lanUrl() : curLan;
                        promoteWorkingEndpoint(config, rec.tunnelUrl(), backup, tunPr);
                        return config.worldEndpoint;
                    }
                }
            }
        }
        return null;
    }

    private static void promoteWorkingEndpoint(
            AtmosphereConfig config,
            String livePrimary,
            String alternateUrl,
            HealthProbeResult probe
    ) {
        config.worldEndpoint = normalizeEndpointUrl(livePrimary);
        String nextAlt = alternateUrl == null ? "" : normalizeEndpointUrl(alternateUrl);
        if (probe != null) {
            if (!probe.lanEndpointUrl().isEmpty() && !probe.lanEndpointUrl().equals(config.worldEndpoint)) {
                nextAlt = probe.lanEndpointUrl();
            } else if (!probe.publicEndpointUrl().isEmpty() && !probe.publicEndpointUrl().equals(config.worldEndpoint)) {
                nextAlt = probe.publicEndpointUrl();
            }
        }
        if (!nextAlt.isEmpty() && !nextAlt.equals(config.worldEndpoint)) {
            config.worldLanEndpoint = nextAlt;
        }
        config.save();
    }

    private static HealthProbeResult probeHealthWithAuth(String baseUrl, String token, int timeoutMs) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return new HealthProbeResult(false, "", "", "");
        }
        String clean = normalizeEndpointUrl(baseUrl);
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(clean + "/health"))
                    .timeout(Duration.ofMillis(Math.max(800, timeoutMs)))
                    .header("Accept", "application/json")
                    .header("User-Agent", "atmosphere/1.0")
                    .GET();
            if (token != null && !token.isBlank()) {
                rb.header("Authorization", "Bearer " + token.trim());
            }
            HttpResponse<String> resp = HTTP_FOLLOW.send(rb.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                String body = resp.body() == null ? "" : resp.body().trim();
                String pubEp = "";
                String lanEp = "";
                String name = "";
                if (body.startsWith("{")) {
                    JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
                    if (!obj.has("ok") || !obj.get("ok").getAsBoolean()) {
                        return new HealthProbeResult(false, "", "", "");
                    }
                    // Guard against phone-minted `http://127.0.0.1:8766` matching an unrelated local node on the PC
                    if (isLoopbackUrl(clean) && token != null && !token.isBlank() && !obj.has("tunnelStatus")) {
                        HttpRequest authCheck = HttpRequest.newBuilder(URI.create(clean + "/node-info"))
                                .timeout(Duration.ofMillis(1200))
                                .header("Authorization", "Bearer " + token.trim())
                                .GET()
                                .build();
                        HttpResponse<String> authResp = HTTP_FOLLOW.send(authCheck, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                        if (authResp.statusCode() == 401 || authResp.statusCode() == 403) {
                            return new HealthProbeResult(false, "", "", "");
                        }
                    }
                    String rawPub = getStr(obj, "publicEndpointUrl", "");
                    String rawLan = getStr(obj, "lanEndpointUrl", "");
                    if (!rawPub.isEmpty()) pubEp = normalizeEndpointUrl(rawPub);
                    if (!rawLan.isEmpty()) lanEp = normalizeEndpointUrl(rawLan);
                    name = getStr(obj, "name", "");
                }
                return new HealthProbeResult(true, pubEp, lanEp, name);
            }
        } catch (Exception ignored) {}
        return new HealthProbeResult(false, "", "", "");
    }

    private static boolean isLoopbackUrl(String url) {
        String low = url.toLowerCase(Locale.ROOT);
        return low.startsWith("http://127.0.0.1") || low.startsWith("http://localhost");
    }

    public static String recoverRotatedTunnelEndpoint(String token) {
        RecoveredEndpoints rec = recoverRotatedEndpoints(token);
        if (rec == null) return null;
        return !rec.tunnelUrl().isEmpty() ? rec.tunnelUrl() : (!rec.lanUrl().isEmpty() ? rec.lanUrl() : null);
    }

    /**
     * Queries the World's deterministic `atmsync-<sha256_24>` `ntfy.sh` beacon topic and verifies BOTH
     * HMAC-SHA256 signatures (`sig` for `url` AND `lanSig` for `lanUrl`) published by `PairingHelper.publishTunnelBeacon`.
     */
    public static RecoveredEndpoints recoverRotatedEndpoints(String token) {
        if (token == null || token.isBlank()) return null;
        String cleanTok = token.trim();
        try {
            String topic = deriveTunnelBeaconTopic(cleanTok);
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://ntfy.sh/" + topic + "/json?poll=1&since=all"))
                    .timeout(Duration.ofSeconds(7))
                    .header("Accept", "application/x-ndjson")
                    .header("User-Agent", "atmosphere/1.0")
                    .GET()
                    .build();
            HttpResponse<String> resp = HTTP_FOLLOW.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300 || resp.body() == null) return null;

            String latestValidUrl = "";
            String latestValidLan = "";
            long latestTs = -1L;
            for (String line : resp.body().split("\\r?\\n")) {
                String t = line.trim();
                if (!t.startsWith("{")) continue;
                try {
                    JsonObject ev = JsonParser.parseString(t).getAsJsonObject();
                    if (!"message".equals(getStr(ev, "event", ""))) continue;
                    String msgStr = getStr(ev, "message", "");
                    if (!msgStr.startsWith("{")) continue;
                    JsonObject payload = JsonParser.parseString(msgStr).getAsJsonObject();
                    String u = getStr(payload, "url", "");
                    String sig = getStr(payload, "sig", "");
                    JsonElement tsEl = payload.get("ts");
                    if (u.isEmpty() || sig.isEmpty() || tsEl == null) continue;
                    long ts = tsEl.getAsLong();
                    String expectedSig = hmacSha256Hex(cleanTok, u + "|" + ts);
                    if (MessageDigest.isEqual(
                            expectedSig.getBytes(StandardCharsets.UTF_8),
                            sig.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8)
                    ) && ts >= latestTs) {
                        latestTs = ts;
                        latestValidUrl = normalizeEndpointUrl(u);
                        latestValidLan = "";
                        String lanU = getStr(payload, "lanUrl", "");
                        String lanS = getStr(payload, "lanSig", "");
                        if (!lanU.isEmpty() && !lanS.isEmpty()) {
                            String expectedLanSig = hmacSha256Hex(cleanTok, lanU + "|" + ts);
                            if (MessageDigest.isEqual(
                                    expectedLanSig.getBytes(StandardCharsets.UTF_8),
                                    lanS.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8)
                            )) {
                                latestValidLan = normalizeEndpointUrl(lanU);
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }
            if (latestValidUrl.isEmpty() && latestValidLan.isEmpty()) return null;
            return new RecoveredEndpoints(latestValidUrl, latestValidLan);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static String deriveTunnelBeaconTopic(String token) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(("atmosphere-tunnel-beacon-v1:" + token.trim()).getBytes(StandardCharsets.UTF_8));
        return "atmsync-" + bytesToHex(digest).substring(0, 24);
    }

    static String hmacSha256Hex(String secret, String message) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return bytesToHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        final String hex = "0123456789abcdef";
        for (byte b : bytes) {
            int v = b & 0xFF;
            sb.append(hex.charAt(v >>> 4)).append(hex.charAt(v & 0x0F));
        }
        return sb.toString();
    }

    public static String normalizeEndpointUrl(String url) {
        return url.trim().replaceAll("/chat/?$", "").replaceAll("/+$", "");
    }

    private static boolean isValidExpandedTarget(String s) {
        if (s == null || s.isBlank()) return false;
        String t = s.trim();
        return t.startsWith("http://")
                || t.startsWith("https://")
                || t.regionMatches(true, 0, "atmpair://", 0, 10)
                || t.regionMatches(true, 0, "agpair://", 0, 9);
    }

    private static String urlEncode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String getStr(JsonObject obj, String key, String def) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString().trim() : def;
    }
}
