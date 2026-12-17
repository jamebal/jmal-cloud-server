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
        var representation = FileResponsePolicy.stored(resource.getFilename(), "download".equals(request.getParameter("o")),
                (String) request.getAttribute(FileResponsePolicy.DECLARED_TYPE_ATTRIBUTE));
        representation.apply(response);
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
