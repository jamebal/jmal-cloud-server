package com.jmal.clouddisk.config;

import com.jmal.clouddisk.util.FileResponsePolicy;
import com.jmal.clouddisk.interceptor.FileInterceptor;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Keep Spring's resource resolution, method handling and range converters, but supply the final MIME type. */
final class UploadedFileResourceHandler extends ResourceHttpRequestHandler {
    private static final MediaType SVG = MediaType.parseMediaType("image/svg+xml");
    // Also isolate SVGs opened as documents, while retaining styles and embedded images.
    private static final String SVG_LOGO_CSP = "sandbox; default-src 'none'; style-src 'unsafe-inline'; img-src data:";

    private final boolean requireLocalPath;

    UploadedFileResourceHandler(boolean requireLocalPath) {
        this.requireLocalPath = requireLocalPath;
    }

    @Override
    public void handleRequest(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
        Resource resource;
        if (request.getAttribute(FileInterceptor.LOCAL_FILE) instanceof Path local) {
            resource = Files.isRegularFile(local, LinkOption.NOFOLLOW_LINKS) ? new FileSystemResource(local) : null;
        } else {
            resource = requireLocalPath ? null : super.getResource(request);
        }
        if (resource == null) {
            throw new NoResourceFoundException(HttpMethod.valueOf(request.getMethod()),
                    (String) request.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE));
        }
        boolean download = "download".equals(request.getParameter("o"));
        boolean inlineSvgLogo = requireLocalPath && !download
                && Boolean.TRUE.equals(request.getAttribute(FileInterceptor.PUBLIC_LOGO))
                && "svg".equals(FileResponsePolicy.extension(resource.getFilename()));
        var representation = inlineSvgLogo ? new FileResponsePolicy.Representation(SVG, null, false)
                : FileResponsePolicy.stored(resource.getFilename(), download,
                        (String) request.getAttribute(FileResponsePolicy.DECLARED_TYPE_ATTRIBUTE));
        representation.apply(response);
        if (inlineSvgLogo) {
            response.setHeader("Content-Security-Policy", SVG_LOGO_CSP);
        }
        super.handleRequest(new ResolvedRequest(request, resource, representation), response);
    }

    @Override
    protected Resource getResource(HttpServletRequest request) {
        return ((ResolvedRequest) request).resource;
    }

    @Override
    protected MediaType getMediaType(HttpServletRequest request, Resource resource) {
        return ((ResolvedRequest) request).representation.type();
    }

    private static final class ResolvedRequest extends HttpServletRequestWrapper {
        private final Resource resource;
        private final FileResponsePolicy.Representation representation;

        private ResolvedRequest(HttpServletRequest request, Resource resource, FileResponsePolicy.Representation representation) {
            super(request);
            this.resource = resource;
            this.representation = representation;
        }

        @Override
        public String getHeader(String name) {
            String value = super.getHeader(name);
            // HEAD never sends a body. For forced downloads, keep the top-level type octet-stream:
            // Spring would otherwise replace it with multipart/byteranges for a multi-range GET.
            if (value != null && HttpHeaders.RANGE.equalsIgnoreCase(name)
                    && (HttpMethod.HEAD.matches(getMethod()) || super.getHeader(HttpHeaders.IF_RANGE) != null
                    || (representation.forcedDownload() && value.contains(",")))) {
                return null;
            }
            return value;
        }
    }
}
