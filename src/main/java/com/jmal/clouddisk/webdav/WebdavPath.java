package com.jmal.clouddisk.webdav;

import com.jmal.clouddisk.webdav.resource.FileResourceSet;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.Principal;
import java.util.Enumeration;
import java.util.regex.Pattern;

/** Canonical URL validation for the WebDAV mapping only. Ownership always uses a resource path, not a raw URI. */
final class WebdavPath {

    private static final Pattern ENCODED_SEPARATOR = Pattern.compile("%2f", Pattern.CASE_INSENSITIVE);
    private static final Pattern PERCENT_ESCAPE = Pattern.compile("%[0-9a-fA-F]{2}");

    private WebdavPath() {
    }

    static boolean isDirectRequest(HttpServletRequest request) {
        // Internal dispatch can bypass the authenticator/realm and includes have a different effective mapping.
        return request.getDispatcherType() == DispatcherType.REQUEST &&
                request.getAttribute(RequestDispatcher.INCLUDE_REQUEST_URI) == null;
    }

    static boolean isCanonicalSource(HttpServletRequest request) {
        String pathInfo = request.getPathInfo();
        String rawUri = request.getRequestURI();
        if (owner(pathInfo) == null || rawUri == null) {
            return false;
        }
        try {
            URI source = new URI(rawUri);
            String decodedPath = decodePath(source);
            // Tomcat has already mapped/decoded pathInfo. The raw URL is used only to reject aliases
            // that Tomcat might otherwise normalize, never to select the tenant.
            return isOriginForm(source) && decodedPath != null &&
                    decodedPath.equals(mappingPrefix(request) + pathInfo);
        } catch (URISyntaxException | IllegalArgumentException e) {
            return false;
        }
    }

    static String owner(String path) {
        if (!isCanonicalPath(path) || path.length() == 1) {
            return null;
        }
        int end = path.indexOf('/', 1);
        return end < 0 ? path.substring(1) : path.substring(1, end);
    }

    static boolean isOwner(String path, Principal principal) {
        String owner = owner(path);
        return owner != null && principal != null && owner.equals(principal.getName());
    }

    private static boolean isCanonicalPath(String path) {
        if (path == null || !path.startsWith("/") || path.contains("//") || path.indexOf('\\') >= 0 ||
                path.indexOf(';') >= 0 || path.indexOf('\uFFFD') >= 0 || path.chars().anyMatch(Character::isISOControl)) {
            return false;
        }
        // A remaining escape is ambiguous wherever the path reaches legacy code that accepts encoded names.
        if (PERCENT_ESCAPE.matcher(path).find()) {
            return false;
        }
        for (String segment : path.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return true;
    }

    private static String decodePath(URI uri) {
        String rawPath = uri.getRawPath();
        if (rawPath == null || uri.getRawQuery() != null || uri.getRawFragment() != null ||
                ENCODED_SEPARATOR.matcher(rawPath).find()) {
            return null;
        }
        String path = uri.getPath();
        return isCanonicalPath(path) ? path : null;
    }

    private static String mappingPrefix(HttpServletRequest request) throws URISyntaxException {
        // getContextPath() may preserve URL encoding; Tomcat's getServletPath() is already decoded.
        String contextPath = request.getContextPath();
        return new URI(contextPath).getPath() + request.getServletPath();
    }

    /** Returns the exact, once-decoded resource path that the copy will use, or sends an error. */
    static String destination(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Enumeration<String> headers = request.getHeaders("Destination");
        if (headers == null || !headers.hasMoreElements()) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            return null;
        }
        String value = headers.nextElement();
        // A Destination is single-valued; reject comma-joined forms as well. A literal comma can be encoded.
        if (headers.hasMoreElements() || value == null || value.isBlank() || value.indexOf(',') >= 0) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            return null;
        }

        try {
            URI uri = new URI(value);
            String path = decodePath(uri);
            if (path == null || !validDestinationForm(uri)) {
                response.sendError(HttpServletResponse.SC_BAD_REQUEST);
                return null;
            }
            if (uri.isAbsolute() && !sameOrigin(uri, request)) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN);
                return null;
            }

            String prefix = mappingPrefix(request);
            if (!path.startsWith(prefix + '/')) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN);
                return null;
            }
            return path.substring(prefix.length());
        } catch (URISyntaxException | IllegalArgumentException e) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            return null;
        }
    }

    private static boolean validDestinationForm(URI uri) {
        if (!uri.isAbsolute()) {
            return isOriginForm(uri);
        }
        return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) &&
                uri.getHost() != null && uri.getRawUserInfo() == null &&
                uri.getPort() != 0 && uri.getPort() <= 65535 && !uri.getRawAuthority().endsWith(":");
    }

    private static boolean isOriginForm(URI uri) {
        return !uri.isAbsolute() && uri.getRawAuthority() == null &&
                !uri.getRawSchemeSpecificPart().startsWith("//");
    }

    private static boolean sameOrigin(URI uri, HttpServletRequest request) {
        int port = uri.getPort();
        if (port == -1) {
            port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
        }
        // Use the container's effective scheme/host/port (including configured trusted reverse proxies).
        return uri.getScheme().equalsIgnoreCase(request.getScheme()) &&
                uri.getHost().equalsIgnoreCase(request.getServerName()) && port == request.getServerPort();
    }

    static boolean isSameOrDescendant(String path, String parent) {
        String parentWithSlash = parent.endsWith("/") ? parent : parent + '/';
        return path.startsWith(parentWithSlash) || path.equals(parentWithSlash.substring(0, parentWithSlash.length() - 1));
    }

    static String childPath(String parent, String entry) {
        // Storage listings must supply a single name, not an absolute or relative resource path.
        if (!FileResourceSet.isChildName(entry) || !isCanonicalPath('/' + entry)) {
            return null;
        }
        return parent.endsWith("/") ? parent + entry : parent + '/' + entry;
    }
}
