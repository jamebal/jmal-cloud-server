package com.jmal.clouddisk.office;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

final class OfficeUrls {

    static final String DEFAULT_CALLBACK_BASE = "http://jmalcloud:8088/api";

    private OfficeUrls() {}

    static URI httpUri(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("Missing OnlyOffice URL");
        }
        URI uri = URI.create(url);
        if ((!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getRawFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("Invalid OnlyOffice URL");
        }
        return uri;
    }

    static boolean sameOrigin(URI first, URI second) {
        return first.getScheme().equalsIgnoreCase(second.getScheme())
                && first.getHost().equalsIgnoreCase(second.getHost()) && port(first) == port(second);
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    static String callbackBase(String configured) {
        if (configured == null || configured.isBlank()) {
            return DEFAULT_CALLBACK_BASE;
        }
        return configured.endsWith("/") ? configured.substring(0, configured.length() - 1) : configured;
    }

    static Map<String, String> query(URI uri) {
        Map<String, String> parameters = new HashMap<>();
        if (uri.getRawQuery() != null) {
            for (String raw : uri.getRawQuery().split("&")) {
                String[] pair = raw.split("=", 2);
                String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
                String value = pair.length == 2 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "";
                if (parameters.putIfAbsent(name, value) != null) {
                    throw new IllegalArgumentException("Duplicate OnlyOffice URL parameter");
                }
            }
        }
        return parameters;
    }
}
