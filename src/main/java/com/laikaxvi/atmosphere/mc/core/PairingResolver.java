package com.laikaxvi.atmosphere.mc.core;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

/**
 * Resolves Atmosphere pairing payloads 1:1 with Android, Windows, and Slideout:
 *  - `atmpair://<base64url_json>`
 *  - `https://<host>/pair#<base64url_json>`
 *  - 6-character `spoo.me` short pairing codes (e.g. `A7K9P2`) or `/p/<ticket>` URLs
 *  - Raw `{ "url": "...", "token": "...", "name": "..." }` JSON
 */
public final class PairingResolver {

    public record ResolvedWorld(String endpointUrl, String token, String name) {}

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private PairingResolver() {}

    public static ResolvedWorld resolve(String rawInput) throws Exception {
        if (rawInput == null || rawInput.isBlank()) {
            throw new IllegalArgumentException("Empty pairing code or URL");
        }
        String s = rawInput.trim();

        // 1. Raw JSON
        if (s.startsWith("{") && s.endsWith("}")) {
            return parseJsonPayload(s);
        }

        // 2. atmpair:// or legacy agpair://
        if (s.regionMatches(true, 0, "atmpair://", 0, 10)) {
            return decodeBase64Payload(s.substring(10).trim());
        }
        if (s.regionMatches(true, 0, "agpair://", 0, 9)) {
            return decodeBase64Payload(s.substring(9).trim());
        }

        // 3. /pair#<base64url>
        int hashIdx = s.indexOf('#');
        if (hashIdx > 0 && s.substring(0, hashIdx).contains("/pair")) {
            return decodeBase64Payload(s.substring(hashIdx + 1).trim());
        }

        // 4. Bare 6-10 char short code -> https://spoo.me/<code>
        String targetUrl;
        if (s.matches("^[A-Za-z0-9_-]{4,12}$")) {
            targetUrl = "https://spoo.me/" + s;
        } else if (s.startsWith("spoo.me/")) {
            targetUrl = "https://" + s;
        } else if (s.startsWith("http://") || s.startsWith("https://")) {
            targetUrl = s;
        } else {
            return decodeBase64Payload(s);
        }

        HttpRequest req = HttpRequest.newBuilder(URI.create(targetUrl))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json, text/plain, */*")
                .header("User-Agent", "Atmosphere-Minecraft/1.0")
                .GET()
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("Pairing lookup HTTP " + resp.statusCode());
        }
        String body = resp.body() == null ? "" : resp.body().trim();
        if (body.startsWith("{")) {
            return parseJsonPayload(body);
        }
        if (body.contains("atmpair://")) {
            int idx = body.indexOf("atmpair://");
            int end = idx;
            while (end < body.length() && !Character.isWhitespace(body.charAt(end)) && body.charAt(end) != '"' && body.charAt(end) != '<') {
                end++;
            }
            return resolve(body.substring(idx, end));
        }
        throw new IllegalStateException("Unrecognized pairing response from " + targetUrl);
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
        String url = getStr(obj, "url", getStr(obj, "u", getStr(obj, "endpoint", "")));
        String tok = getStr(obj, "token", getStr(obj, "t", ""));
        String name = getStr(obj, "name", getStr(obj, "n", "Atmosphere World"));
        if (url.isBlank()) {
            throw new IllegalArgumentException("Pairing payload missing 'url'");
        }
        url = url.replaceAll("/chat/?$", "").replaceAll("/+$", "");
        return new ResolvedWorld(url, tok, name);
    }

    private static String getStr(JsonObject obj, String key, String def) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString().trim() : def;
    }
}
