package com.jmal.clouddisk.office;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

final class OfficeCallbackToken {

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    record Claims(String key, int status, String url, BigDecimal issuedAt) {}

    private OfficeCallbackToken() {}

    static Claims verify(String token, String secret, Instant now) throws IOException, GeneralSecurityException {
        if (secret == null || secret.isBlank() || token == null || token.length() > 65536) {
            throw invalidToken();
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty()) {
            throw invalidToken();
        }
        Base64.Decoder decoder = Base64.getUrlDecoder();
        JsonNode header = JSON.readTree(decoder.decode(parts[0]));
        if (header == null || !header.isObject() || !"HS256".equals(header.path("alg").asText()) || header.has("crit")) {
            throw invalidToken();
        }
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] expected = mac.doFinal((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        if (!MessageDigest.isEqual(expected, decoder.decode(parts[2]))) {
            throw invalidToken();
        }

        JsonNode claims = JSON.readTree(decoder.decode(parts[1]));
        if (claims == null || !claims.isObject()) {
            throw invalidToken();
        }
        BigDecimal epoch = BigDecimal.valueOf(now.getEpochSecond());
        BigDecimal issuedAt = validateTime(claims, epoch);
        JsonNode payload = claims.has("payload") ? claims.get("payload") : claims;
        if (!payload.isObject()) {
            throw invalidToken();
        }
        if (payload != claims) {
            BigDecimal payloadIssuedAt = validateTime(payload, epoch);
            if (payloadIssuedAt != null && (issuedAt == null || payloadIssuedAt.compareTo(issuedAt) > 0)) {
                issuedAt = payloadIssuedAt;
            }
        }
        JsonNode key = payload.path("key");
        JsonNode status = payload.path("status");
        JsonNode url = payload.path("url");
        if (!key.isTextual() || key.asText().isBlank() || !status.isIntegralNumber() || !status.canConvertToInt()
                || (!url.isMissingNode() && !url.isNull() && !url.isTextual())) {
            throw invalidToken();
        }
        return new Claims(key.asText(), status.intValue(), url.textValue(), issuedAt);
    }

    private static BigDecimal validateTime(JsonNode claims, BigDecimal now) {
        BigDecimal expires = timeClaim(claims, "exp");
        BigDecimal notBefore = timeClaim(claims, "nbf");
        BigDecimal issuedAt = timeClaim(claims, "iat");
        if ((expires != null && expires.compareTo(now) <= 0)
                || (notBefore != null && notBefore.compareTo(now) > 0)
                || (issuedAt != null && issuedAt.compareTo(now) > 0)) {
            throw invalidToken();
        }
        return issuedAt;
    }

    private static BigDecimal timeClaim(JsonNode claims, String name) {
        JsonNode value = claims.get(name);
        if (value == null) {
            return null;
        }
        if (!value.isNumber()) {
            throw invalidToken();
        }
        return value.decimalValue();
    }

    private static IllegalArgumentException invalidToken() {
        return new IllegalArgumentException("Invalid OnlyOffice callback token");
    }
}
