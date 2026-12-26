package com.jmal.clouddisk.webdav;

import cn.hutool.core.lang.Console;
import cn.hutool.core.text.CharSequenceUtil;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.oss.AbstractOssObject;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.OssConfigService;
import com.jmal.clouddisk.oss.OssInputStream;
import com.jmal.clouddisk.service.IFileService;
import com.jmal.clouddisk.webdav.resource.FileResourceSet;
import com.jmal.clouddisk.webdav.resource.OssFileResource;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.apache.catalina.WebResource;
import org.apache.tomcat.util.http.parser.Ranges;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

/**
 * @author jmal
 * @Description WebdavServlet
 * @date 2023/3/27 09:35
 */
@Component
@RequiredArgsConstructor
public class MyWebdavServlet extends WebdavServlet {


    private final transient FileProperties fileProperties;

    private final transient ObjectProvider<IFileService> fileServiceObjectProvider;

    public static final String PATH_DELIMITER = "/";

    private static final Cache<String, Long> OSS_GET_TIMES = Caffeine.newBuilder().expireAfterWrite(3L, TimeUnit.SECONDS).build();

    @Override
    protected boolean filterRequest(HttpServletRequest request, HttpServletResponse response, String method, String path)
            throws IOException {
        Path resourcePath = Paths.get(path);
        // Ignore Finder metadata and throttle Finder's repeated reads only on OSS mounts.
        if ((WebdavMethod.PROPFIND.code.equals(method) || WebdavMethod.PUT.code.equals(method)) &&
                resourcePath.getFileName().toString().startsWith("._")) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return true;
        }
        return WebdavMethod.GET.code.equals(method) && FileResourceSet.getOssMount(resourcePath) != null &&
                filterTooManyRequest(request, response, path);
    }

    private static boolean filterTooManyRequest(HttpServletRequest request, HttpServletResponse response, String path)
            throws IOException {
        // MAC & OSS & GET
        String userAgent = request.getHeader(HttpHeaders.USER_AGENT);
        if (!CharSequenceUtil.isBlank(userAgent) && userAgent.contains("Darwin")) {
            if (!CharSequenceUtil.isBlank(request.getHeader("If-Range")) || !CharSequenceUtil.isBlank(request.getHeader("Range"))) {
                response.sendError(423);
                return true;
            }
            Long time = OSS_GET_TIMES.getIfPresent(path);
            if (time != null && (System.currentTimeMillis() - time) < 1000) {
                response.sendError(423);
                return true;
            }
            OSS_GET_TIMES.put(path, System.currentTimeMillis());
        }
        return false;
    }

    @Override
    protected void copy(WebResource resource, long length, ServletOutputStream outStream, Ranges.Entry range) throws IOException {
        String path = resource.getWebappPath();
        Path resourcePath = Paths.get(path);
        String ossPath = FileResourceSet.getOssMount(resourcePath);
        if (ossPath != null && resourcePath.getNameCount() > 2) {
            long rangeStart = getStart(range, length);
            long rangeEnd = getEnd(range, length);
            IOssService ossService = OssConfigService.getOssStorageService(ossPath);
            String objectName = path.substring(ossPath.length() + 1);
            AbstractOssObject rangeObject = ossService.getAbstractOssObject(objectName, rangeStart, rangeEnd);
            try {
                InputStream stream = resource instanceof OssFileResource ossResource
                        ? ossResource.openStream(rangeObject) : rangeObject.getInputStream();
                if (stream != null) {
                    super.copy(stream, outStream);
                } else {
                    throw new IOException("Could not open the OSS range");
                }
            } finally {
                closeOssObjectQuietly(rangeObject);
            }
        } else {
            super.copy(resource, length, outStream, range);
        }
    }

    private static long getStart(Ranges.Entry range, long length) {
        long start = range.getStart();
        if (start == -1L) {
            long end = range.getEnd();
            return end >= length ? 0L : length - end;
        } else {
            return start;
        }
    }

    private static long getEnd(Ranges.Entry range, long length) {
        long end = range.getEnd();
        return range.getStart() != -1L && end != -1L && end < length ? end : length - 1L;
    }

    @Override
    protected void copy(InputStream is, ServletOutputStream outStream) throws IOException {
        AbstractOssObject abstractOssObject = null;

        if (is instanceof OssInputStream ossInputStream) {
            abstractOssObject = ossInputStream.getAbstractOssObject();
        }

        try (InputStream inStream = new BufferedInputStream(is, input)) {
            IOException copyException = copyRange(inStream, outStream);
            if (copyException != null) {
                throw copyException;
            }
        } finally {
            // 确保OSS资源被清理
            if (abstractOssObject != null) {
                closeOssObjectQuietly(abstractOssObject);
            }
        }
    }

    private void closeOssObjectQuietly(AbstractOssObject ossObject) {
        if (ossObject == null) {
            return;
        }
        try {
            ossObject.closeObject();
        } catch (IOException e) {
            // 静默处理，不影响主流程
            Console.error("Failed to close OSS object: " + e.getMessage());
        }
    }

    @Override
    protected void doDelete(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        Path path = Paths.get(getRelativePath(req));
        if (path.getNameCount() == 2 && FileResourceSet.getOssMount(path) != null) {
            // 禁止删除oss根目录
            sendNotAllowed(req, resp);
            return;
        }
        super.doDelete(req, resp);
        if (resp.getStatus() == HttpServletResponse.SC_NO_CONTENT) {
            indexDeletion(path);
        }
    }

    @Override
    protected void doPut(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        super.doPut(req, resp);
        if (resp.getStatus() == HttpServletResponse.SC_CREATED) {
            indexCreation(Paths.get(getRelativePath(req)));
        }
    }

    private void indexDeletion(Path path) {
        if (isLocalIndexEntry(path)) {
            fileServiceObjectProvider.getObject().deleteFile(path.getName(0).toString(), localFile(path));
        }
    }

    private void indexCreation(Path path) {
        if (isLocalIndexEntry(path)) {
            fileServiceObjectProvider.getObject().createFile(path.getName(0).toString(), localFile(path));
        }
    }

    private static boolean isLocalIndexEntry(Path path) {
        // The user's storage root is not itself an indexed entry.
        return path.getNameCount() > 1 && FileResourceSet.getOssMount(path) == null;
    }

    private File localFile(Path path) {
        return Paths.get(fileProperties.getRootDir()).resolve(path.subpath(0, path.getNameCount())).toFile();
    }

    @Override
    protected void onMoveCompleted(String sourcePath, String destinationPath) {
        indexDeletion(Paths.get(sourcePath));
        indexCreation(Paths.get(destinationPath));
    }

    @Override
    protected void doMkcol(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        super.doMkcol(req, resp);
        if (resp.getStatus() == HttpServletResponse.SC_CREATED) {
            indexCreation(Paths.get(getRelativePath(req)));
        }
    }

    public static String getPathDelimiter(String username, String folderName) {
        return MyWebdavServlet.PATH_DELIMITER + Paths.get(username, folderName);
    }

}
