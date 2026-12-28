package com.jmal.clouddisk.controller.rest;

import cn.hutool.core.text.CharSequenceUtil;
import com.jmal.clouddisk.annotation.LogOperatingFun;
import com.jmal.clouddisk.annotation.Permission;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.interceptor.FileInterceptor;
import com.jmal.clouddisk.interceptor.ShareFileInterceptor;
import com.jmal.clouddisk.model.OperationPermission;
import com.jmal.clouddisk.model.LogOperation;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.SharerDTO;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.oss.web.WebOssService;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IFileService;
import com.jmal.clouddisk.service.IShareService;
import com.jmal.clouddisk.service.ShareAccess;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import com.jmal.clouddisk.util.FileResponsePolicy;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ResultUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * @Description share
 * @Author jmal
 * @Date 2020-03-17 16:22
 */
@Tag(name = "文件分享")
@RestController
@RequiredArgsConstructor
public class ShareController {

    public static final String SHARE_EXPIRED = "该分享已过期";

    private final IShareService shareService;

    private final IFileService fileService;

    private final CommonFileService commonFileService;

    private final FileInterceptor fileInterceptor;

    private final WebOssService webOssService;

    private final UserLoginHolder userLoginHolder;

    private ShareDO checkShareOwner(ShareDO share) {
        String userId = userLoginHolder.getUserId();
        if (CharSequenceUtil.isBlank(userId)
                || (share != null && !userId.equals(share.getUserId()))) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        return share;
    }

    @Operation(summary = "该分享已失效")
    @GetMapping("/public/s/invalid")
    public String invalid() {
        return "该分享已失效";
    }

    @Operation(summary = "生成分享链接")
    @PostMapping("/share/generate")
    @Permission("cloud:file:update")
    @LogOperatingFun
    public ResponseResult<Object> generateLink(@RequestBody ShareDO share) {
        ResultUtil.checkParamIsNull(share.getFileId());
        return shareService.generateLink(share);
    }

    @Operation(summary = "生成shareToken")
    @GetMapping("/share/generate/share-token")
    @Permission("cloud:file:list")
    public ResponseResult<Object> generateShareToken(@RequestParam String fileId) {
        return shareService.generateShareToken(fileId);
    }

    @Operation(summary = "获取分享信息")
    @GetMapping("/get/share")
    @Permission("cloud:file:list")
    @LogOperatingFun
    public ResponseResult<ShareDO> getShare(@RequestParam String shareId) {
        return ResultUtil.success(checkShareOwner(shareService.getShare(shareId)));
    }

    @Operation(summary = "获取分享信息")
    @GetMapping("/get/share/by/fileId")
    @Permission("cloud:file:list")
    @LogOperatingFun
    public ResponseResult<ShareDO> getShareByFileId(@RequestParam String fileId) {
        return ResultUtil.success(checkShareOwner(shareService.getShareByFileId(fileId)));
    }

    @Operation(summary = "是否含有子分享")
    @GetMapping("/share/has-sub-share")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Boolean> hasSubShare(@RequestParam List<String> shareIds) {
        return ResultUtil.success(shareService.hasSubShare(shareIds));
    }

    @Operation(summary = "文件夹下是否含有子分享")
    @GetMapping("/share/folder-sub-share")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Boolean> folderSubShare(@RequestParam String fileId) {
        return ResultUtil.success(shareService.folderSubShare(fileId));
    }

    @Operation(summary = "取消分享")
    @DeleteMapping("/share/cancel")
    @Permission("cloud:file:delete")
    @LogOperatingFun
    public ResponseResult<Object> cancelShare(@RequestParam String[] shareId) {
        return shareService.cancelShare(shareId);
    }

    @Operation(summary = "分享列表")
    @GetMapping("/share/list")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Object> shareList(UploadApiParamDTO upload) {
        return shareService.shareList(upload);
    }

    @Operation(summary = "挂载文件夹")
    @PutMapping("/share/mount-folder")
    @Permission("cloud:file:upload")
    public ResponseResult<Object> mountFile(HttpServletRequest request, @RequestBody UploadApiParamDTO upload) {
        shareService.mountFile(upload, ShareFileInterceptor.requestShareToken(request));
        return ResultUtil.success();
    }

    @Operation(summary = "验证提取码")
    @PostMapping("/public/valid-share-code")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Object> validShareCode(@RequestBody Map<String, String> body) {
        String shareId = body.get(Constants.SHARE_ID);
        String shareCode = body.get("shareCode");
        ResultUtil.checkParamIsNull(shareId, shareCode);
        return shareService.validShareCode(shareId, shareCode);
    }

    @Operation(summary = "访问分享链接")
    @GetMapping("/public/access-share")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Object> accessShare(HttpServletRequest request, @RequestParam String share, Integer pageIndex, Integer pageSize, Boolean showFolderSize) {
        ShareAccess access = authorizeShare(request, share);
        return shareService.accessShare(access, pageIndex, pageSize, showFolderSize);
    }

    @Operation(summary = "获取分享者信息")
    @GetMapping("/public/get/sharer")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<SharerDTO> getSharer(@RequestParam String shareId) {
        return shareService.getSharer(shareId);
    }

    @Operation(summary = "访问分享链接里的目录")
    @GetMapping("public/access-share/open")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Object> accessShareOpenDir(HttpServletRequest request, @RequestParam String share, @RequestParam String fileId, Integer pageIndex, Integer pageSize, Boolean showFolderSize) {
        ShareAccess access = authorizeShare(request, share);
        return shareService.accessShareOpenDir(access, fileId, pageIndex, pageSize, showFolderSize);
    }

    @Operation(summary = "打包下载")
    @GetMapping("/public/s/packageDownload")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public void publicPackageDownload(HttpServletRequest request, HttpServletResponse response, @RequestParam String shareId, @RequestParam String[] fileIds) {
        if (fileIds == null || fileIds.length == 0) {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS);
        }
        ShareAccess access = authorizeDownload(request, shareId);
        List<FileDocument> files = Arrays.stream(fileIds).distinct()
                .map(fileId -> shareService.requireSharedFile(access, fileId)).toList();
        fileService.publicPackageDownload(request, response, files);
    }

    @Operation(summary = "打包下载")
    @GetMapping("/public/s/packageDownload/{filename}")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public void publicPackageDownloadOne(HttpServletRequest request, HttpServletResponse response, @RequestParam String fileId, @PathVariable String filename) {
        String shareId = request.getParameter(Constants.SHARE_ID);
        if (shareId == null && CharSequenceUtil.isNotBlank(fileId)) {
            FileDocument file = commonFileService.getById(fileId);
            shareId = file == null ? null : file.getShareId();
        }
        ShareAccess access = authorizeDownload(request, shareId);
        FileDocument file = shareService.requireSharedFile(access, fileId);
        fileService.publicPackageDownload(request, response, List.of(file));
    }

    @Operation(summary = "显示缩略图")
    @GetMapping("/articles/s/view/thumbnail")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseEntity<InputStreamResource> articlesThumbnail(String id, Boolean showCover) {
        return thumbnail(id, showCover, null);
    }

    @Operation(summary = "显示缩略图")
    @GetMapping("/public/s/view/thumbnail")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseEntity<InputStreamResource> publicThumbnail(String id, Boolean showCover, HttpServletRequest request) {
        return thumbnail(id, showCover, request);
    }

    @Operation(summary = "显示缩略图")
    @GetMapping("/public/s/view/thumbnail/{filename}")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseEntity<InputStreamResource> publicThumbnailName(String id, Boolean showCover, HttpServletRequest request) {
        return publicThumbnail(id, showCover, request);
    }

    @Operation(summary = "显示缩略图(媒体封面)")
    @GetMapping("/public/s/view/cover")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseEntity<InputStreamResource> coverOfMedia(String id, String name, HttpServletRequest request) {
        ResultUtil.checkParamIsNull(id, name);
        if (fileInterceptor.isNotAllowAccess(commonFileService.getById(id), request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        Optional<FileDocument> file = fileService.coverOfMedia(id, name);
        return file.map(fileService::getImageInputStreamResourceEntity).orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).build());
    }

    private ResponseEntity<InputStreamResource> thumbnail(String id, Boolean showCover, HttpServletRequest request) {
        ResultUtil.checkParamIsNull(id);
        Optional<FileDocument> file = fileService.thumbnail(id, showCover);
        if (fileInterceptor.isNotAllowAccess(file.orElse(null), request)) {
            return null;
        }
        String ossPath = CaffeineUtil.getOssPath(Paths.get(id));
        if (ossPath != null) {
            return webOssService.thumbnail(ossPath, id);
        }
        return file.map(fileService::getImageInputStreamResourceEntity).orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).build());
    }

    @Operation(summary = "读取simText文件")
    @GetMapping("/public/s/preview/text")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Object> preview(HttpServletRequest request, @RequestParam String shareId, @RequestParam String fileId, Boolean content) {
        FileDocument file = requireSharedFile(request, shareId, fileId);
        Path prePth = Paths.get(file.getId());
        String ossPath = CaffeineUtil.getOssPath(prePth);
        if (ossPath != null) {
            return ResultUtil.success(webOssService.readToText(ossPath, prePth, content));
        }
        return ResultUtil.success(fileService.getById(file.getId(), content).map(ShareAccess::withoutExtractionCode));
    }

    @Operation(summary = "流式读取simText文件")
    @GetMapping("/public/s/preview/text/stream")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseEntity<StreamingResponseBody> previewTextStream(HttpServletRequest request, @RequestParam String shareId, @RequestParam String fileId) {
        FileDocument file = requireSharedFile(request, shareId, fileId);
        Path prePth = Paths.get(file.getId());
        String ossPath = CaffeineUtil.getOssPath(prePth);
        StreamingResponseBody responseBody;
        if (ossPath != null) {
            responseBody = webOssService.readToTextStream(ossPath, prePth);
        } else {
            responseBody = fileService.getStreamById(file.getId());
        }
        return FileResponsePolicy.textStream(responseBody);
    }

    private ShareAccess authorizeDownload(HttpServletRequest request, String shareId) {
        ShareAccess access = authorizeShare(request, shareId);
        if (!access.allowsAny(OperationPermission.DOWNLOAD)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        return access;
    }

    private ShareAccess authorizeShare(HttpServletRequest request, String shareId) {
        return shareService.authorizeShare(ShareFileInterceptor.requestShareToken(request), shareId);
    }

    private FileDocument requireSharedFile(HttpServletRequest request, String shareId, String fileId) {
        return shareService.requireSharedFile(authorizeShare(request, shareId), fileId);
    }

    @Operation(summary = "根据id获取分享的文件信息")
    @GetMapping("/public/file_info")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Object> getFileById(HttpServletRequest request, @RequestParam String fileId, @RequestParam String shareId) {
        return ResultUtil.success(ShareAccess.withoutExtractionCode(requireSharedFile(request, shareId, fileId)));
    }

    @Operation(summary = "挂用户获取分享文件信息")
    @GetMapping("/mount/file_info")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Map<String, String>> getMountFileInfo(HttpServletRequest request, @RequestParam String fileId) {
        return ResultUtil.success(shareService.getMountFileInfo(fileId, ShareFileInterceptor.requestShareToken(request)));
    }

    @Operation(summary = "挂用户获取目录Id")
    @GetMapping("/mount/folder/id")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<String> getMountFolderId(HttpServletRequest request, @RequestParam String otherFileId, @RequestParam String path) {
        return ResultUtil.success(shareService.getMountFolderId(path, otherFileId, ShareFileInterceptor.requestShareToken(request)));
    }

}
