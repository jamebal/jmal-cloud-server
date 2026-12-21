package com.jmal.clouddisk.controller;

import com.jmal.clouddisk.annotation.LogOperatingFun;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.interceptor.ShareFileInterceptor;
import com.jmal.clouddisk.model.LogOperation;
import com.jmal.clouddisk.model.OperationPermission;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.service.IFileService;
import com.jmal.clouddisk.service.IShareService;
import com.jmal.clouddisk.service.ShareAccess;
import com.jmal.clouddisk.util.ResultUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * @author jmal
 * @Description 文件资源管理
 * @Date 2020/10/19 3:55 下午
 */
@Tag(name = "文件资源管理")
@Controller
@RequiredArgsConstructor
public class FileViewController {

    private final IFileService fileService;

    private final IShareService shareService;

    @Operation(summary = "预览文档里的图片")
    @GetMapping("/api/public/view")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public String imageRelativePath(@RequestParam String relativePath,@RequestParam String userId) {
        ResultUtil.checkParamIsNull(relativePath,userId);
        return fileService.publicViewFile(relativePath, userId);
    }

    @Operation(summary = "分享：预览文件")
    @GetMapping("/api/public/s/preview/{filename}")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public String publicPreview(HttpServletRequest request, @RequestParam String fileId, @RequestParam String shareId, @RequestParam String shareToken) {
        return viewSharedFile(request, shareToken, shareId, fileId, "preview");
    }

    @Operation(summary = "分享：下载单个文件")
    @GetMapping("/api/public/s/download/{filename}")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public String publicDownload(HttpServletRequest request, @RequestParam String fileId, @RequestParam String shareId, @RequestParam String shareToken) {
        return viewSharedFile(request, shareToken, shareId, fileId, "download");
    }

    private String viewSharedFile(HttpServletRequest request, String token, String shareId, String fileId, String operation) {
        ShareAccess access = shareService.authorizeShare(token, shareId);
        if ("download".equals(operation) && !access.allowsAny(OperationPermission.DOWNLOAD)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        FileDocument file = shareService.requireSharedFile(access, fileId);
        request.setAttribute(ShareFileInterceptor.AUTHORIZED_SHARE_FILE, file);
        return fileService.viewFile(file.getId(), file.getId(), token, operation);
    }

}
