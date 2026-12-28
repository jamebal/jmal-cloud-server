package com.jmal.clouddisk.interceptor;

import cn.hutool.core.io.IoUtil;
import cn.hutool.core.net.URLDecoder;
import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.core.util.BooleanUtil;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.config.WebConfig;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.media.ImageMagickProcessor;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.service.ShareAccess;
import com.jmal.clouddisk.oss.web.WebOssService;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IFileService;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.util.FileResponsePolicy;
import com.jmal.clouddisk.util.FileNameUtils;
import com.jmal.clouddisk.util.UploadPaths;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Pattern;

/**
 * @author jmal
 * @Description 文件鉴权拦截器
 * @Date 2020-01-31 22:04
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FileInterceptor implements HandlerInterceptor {

    /***
     * 下载操作
     */
    private static final String DOWNLOAD = "download";
    /**
     * 预览
     */
    private static final String PREVIEW = "preview";
    /***
     * 剪裁图片
     */
    private static final String CROP = "crop";
    /***
     * 缩略图
     */
    private static final String THUMBNAIL = "thumbnail";
    /***
     * webp
     */
    private static final String WEBP = "webp";
    /***
     * 操作参数
     */
    private static final String OPERATION = "o";
    /***
     * fileId参数
     */
    private static final String SHARE_KEY = "shareKey";
    /***
     * 路径最小层级
     */
    private static final int MIN_COUNT = 3;

    private static final Pattern ROOT_LOGO_PATH = Pattern.compile(WebConfig.API_FILE_PREFIX + Constants.LOGO_NAME_PREFIX
            + "[0-9]+\\.(?i:avif|bmp|gif|ico|jpe?g|png|svg|webp)");

    public static final String LOCAL_FILE = FileInterceptor.class.getName() + ".localFile";
    public static final String PUBLIC_LOGO = FileInterceptor.class.getName() + ".publicLogo";

    private static final String VALIDATED_PATH = FileInterceptor.class.getName() + ".path";

    private final FileProperties fileProperties;

    private final IFileService fileService;

    private final CommonFileService commonFileService;

    private final AuthInterceptor authInterceptor;

    private final ShareFileInterceptor shareFileInterceptor;

    private final WebOssService webOssService;

    @Override
    public boolean preHandle(@NotNull HttpServletRequest request, @NotNull HttpServletResponse response, @NotNull Object handler) throws IOException {
        Path validatedPath;
        try {
            String decodedPath = URLDecoder.decodeForPath(request.getRequestURI(), StandardCharsets.UTF_8);
            FileNameUtils.checkPath(decodedPath);
            validatedPath = Paths.get(decodedPath).normalize();
            if (validatedPath.getNameCount() < MIN_COUNT) {
                response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                return false;
            }
        } catch (CommonException | IllegalArgumentException e) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            return false;
        }
        // 鉴权和本地读取必须使用同一份已校验路径，包括内部转发。
        request.setAttribute(VALIDATED_PATH, validatedPath);
        String operation = request.getParameter(OPERATION);
        boolean original = operation == null || operation.isBlank() || PREVIEW.equals(operation) || DOWNLOAD.equals(operation);
        if (!internalValid(request, response)) {
            if (fileAuthError(request, response, original)) {
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                return false;
            }
        }
        Path relativePath = validatedPath.subpath(MIN_COUNT - 1, validatedPath.getNameCount());
        String ossPath = null;
        boolean upload = "api".equals(validatedPath.getName(0).toString()) && "file".equals(validatedPath.getName(1).toString());
        if (upload || !original) {
            try {
                ossPath = upload && original ? UploadPaths.ossPath(relativePath) : null;
                if (ossPath == null) {
                    Path root = Path.of(fileProperties.getRootDir()).toRealPath();
                    Path local = UploadPaths.local(root, UploadPaths.relative(relativePath.toString()), false);
                    request.setAttribute(LOCAL_FILE, local);
                }
            } catch (CommonException | IOException | IllegalArgumentException e) {
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                return false;
            }
        }
        FileDocument document = getFileDocument(validatedPath);
        String declaredType = document != null ? document.getContentType() : null;
        request.setAttribute(FileResponsePolicy.DECLARED_TYPE_ATTRIBUTE, declaredType);
        if (original) {
            if (CharSequenceUtil.isNotBlank(ossPath)) {
                String filename = DOWNLOAD.equals(operation) ? validatedPath.getFileName().toString() : null;
                webOssService.download(ossPath, relativePath, request, response, filename);
                return false;
            }
            String extension = FileResponsePolicy.extension(validatedPath.getFileName().toString());
            if (!DOWNLOAD.equals(operation) && ("dng".equals(extension) || "heic".equals(extension)
                    || "heif".equals(extension) || "tiff".equals(extension))) {
                previewImageFile(request, response);
                return false;
            }
        } else {
            switch (operation) {
                case CROP -> handleCrop(request, response);
                case THUMBNAIL -> thumbnail(request, response);
                case WEBP -> webp(request, response);
                default -> { return true; }
            }
            return false;
        }
        return true;
    }

    private void previewImageFile(HttpServletRequest request, HttpServletResponse response) throws IOException {
        File file = getFileByRequest(request);
        if (!file.isFile() || !file.canRead()) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        FileResponsePolicy.generatedRaster(MediaType.parseMediaType("image/webp")).apply(response);
        if (!HttpMethod.HEAD.matches(request.getMethod())) {
            ImageMagickProcessor.toWebp(file, response.getOutputStream());
        }
    }

    /**
     * 内部请求校验
     */
    private boolean internalValid(@NotNull HttpServletRequest request, @NotNull HttpServletResponse response) {
        String requestId = (String) request.getAttribute("requestId");
        String internalToken = (String) request.getAttribute("internalToken");

        if (CharSequenceUtil.isNotBlank(requestId) && CharSequenceUtil.isNotBlank(internalToken)) {
            if (!PreFileInterceptor.isValidInternalTokenCache(requestId, internalToken)) {
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                return false;
            }
            return true;
        }
        return false;
    }

    /***
     * 文件鉴权是否失败
     * 当有shareKey参数时说明是分享文件的访问
     * shareKey 代表一个分享的文件或文件夹
     * 判断当前uri所属的文件是否为该分享的文件或其子文件
     * @return true 鉴权失败，false 鉴权成功
     */
    private boolean fileAuthError(HttpServletRequest request, HttpServletResponse response, boolean original) {
        String path = (String) request.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE);
        request.setAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE, URLDecoder.decodeForPath(path, StandardCharsets.UTF_8));
        Path uriPath = (Path) request.getAttribute(VALIDATED_PATH);
        if (request.getAttribute(ShareFileInterceptor.AUTHORIZED_SHARE_FILE) instanceof FileDocument authorized) {
            FileDocument target = getFileDocument(uriPath);
            return target == null || !authorized.getId().equals(target.getId()) || !ShareAccess.contains(authorized, target);
        }
        String shareKey = request.getParameter(SHARE_KEY);
        if (!CharSequenceUtil.isBlank(shareKey)) {
            return validShareFile(request, uriPath, shareKey);
        } else {
            if (original && (HttpMethod.GET.matches(request.getMethod()) || HttpMethod.HEAD.matches(request.getMethod()))
                    && ROOT_LOGO_PATH.matcher(request.getRequestURI()).matches()) {
                request.setAttribute(PUBLIC_LOGO, true);
                return false;
            }
            String username = authInterceptor.getUserNameByHeader(request, response);
            if (!CharSequenceUtil.isBlank(username)) {
                authInterceptor.setAuthorities(username);
            }
            int nameCount = uriPath.getNameCount();
            if (nameCount < MIN_COUNT) {
                return true;
            }
            if (!CharSequenceUtil.isBlank(username) && username.equals(uriPath.getName(MIN_COUNT - 1).toString())) {
                return false;
            }
            return isNotAllowAccess(getFileDocument(uriPath), request);
        }
    }

    private boolean validShareFile(HttpServletRequest request, Path uriPath, String shareKey) {
        FileDocument fileDocument = commonFileService.getById(shareKey);
        return isNotAllowAccess(fileDocument, request) || !ShareAccess.contains(fileDocument, getFileDocument(uriPath));
    }

    /***
     * 判断文件是否不允许访问
     * 如果为公共文件，或者分享有效期内的文件，则允许访问
     * @return true 不允许访问，false 允许访问
     */
    public boolean isNotAllowAccess(FileDocument fileDocument, HttpServletRequest request) {
        if (fileDocument == null) {
            return true;
        }
        if (BooleanUtil.isTrue(fileDocument.getIsPublic())) {
            return false;
        }
        // 分享文件
        if (BooleanUtil.isTrue(fileDocument.getIsShare())) {
            return shareFileInterceptor.validShareFile(fileDocument, null, request);
        }
        return true;
    }

    private void webp(HttpServletRequest request, HttpServletResponse response) throws IOException {
        File file = getFileByRequest(request);
        FileResponsePolicy.generatedRaster(MediaType.parseMediaType("image/webp")).apply(response);
        if (!HttpMethod.HEAD.matches(request.getMethod())) {
            try (InputStream inputStream = new FileInputStream(file)) {
                ImageMagickProcessor.convertToWebp(inputStream, response.getOutputStream());
            }
        }
    }

    private void thumbnail(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Path uriPath = (Path) request.getAttribute(VALIDATED_PATH);
        FileDocument fileDocument = getFileDocument(uriPath, false);
        if (fileDocument == null) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        File file = getFileByRequest(request);
        InputStream stream = fileDocument.getInputStream();
        if (stream != null) {
            stream = FileResponsePolicy.generatedImageStream(stream);
        } else if (!file.isFile() || !file.canRead()) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        } else {
            stream = new FileInputStream(file);
        }
        try (InputStream inputStream = stream) {
            FileResponsePolicy.imageOrOriginal(inputStream, file.getName(), fileDocument.getContentType()).apply(response);
            if (!HttpMethod.HEAD.matches(request.getMethod())) {
                IoUtil.copy(inputStream, response.getOutputStream());
            }
        }
    }

    private FileDocument getFileDocument(Path uriPath, boolean excludeContent) {
        String username = uriPath.getName(MIN_COUNT - 1).toString();
        if (uriPath.getNameCount() <= MIN_COUNT) {
            return null;
        }
        String path = File.separator;
        if (uriPath.getNameCount() > MIN_COUNT + 1) {
            path = File.separator + uriPath.subpath(MIN_COUNT, uriPath.getNameCount()).getParent().toString() + File.separator;
        }
        String name = uriPath.getFileName().toString();
        return fileService.getFileDocumentByPathAndName(path, name, username, excludeContent);
    }

    private FileDocument getFileDocument(Path uriPath) {
        return getFileDocument(uriPath, true);
    }

    private void handleCrop(HttpServletRequest request, HttpServletResponse response) throws IOException {
        File file = getFileByRequest(request);
        String q = request.getParameter("q");
        String w = request.getParameter("w");
        String h = request.getParameter("h");
        FileResponsePolicy.generatedRaster(MediaType.IMAGE_PNG).apply(response);
        if (!HttpMethod.HEAD.matches(request.getMethod())) {
            try (InputStream inputStream = new FileInputStream(file)) {
                ImageMagickProcessor.cropImage(inputStream, q, w, h, response.getOutputStream());
            }
        }
    }

    private File getFileByRequest(HttpServletRequest request) {
        if (request.getAttribute(LOCAL_FILE) instanceof Path local) {
            return local.toFile();
        }
        Path uriPath = (Path) request.getAttribute(VALIDATED_PATH);
        uriPath = uriPath.subpath(MIN_COUNT - 1, uriPath.getNameCount());
        return Paths.get(fileProperties.getRootDir(), uriPath.toString()).toFile();
    }

}
