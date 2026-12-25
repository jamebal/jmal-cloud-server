package com.jmal.clouddisk.controller.rest;

import cn.hutool.core.text.CharSequenceUtil;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.jmal.clouddisk.annotation.LogOperatingFun;
import com.jmal.clouddisk.annotation.Permission;
import com.jmal.clouddisk.config.Reflective;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.interceptor.FileInterceptor;
import com.jmal.clouddisk.model.OperationPermission;
import com.jmal.clouddisk.model.ArticleDTO;
import com.jmal.clouddisk.model.ArticleParamDTO;
import com.jmal.clouddisk.model.LogOperation;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.UploadImageDTO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.oss.web.WebOssService;
import com.jmal.clouddisk.service.IMarkdownService;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import com.jmal.clouddisk.util.FileNameUtils;
import com.jmal.clouddisk.util.UploadPaths;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ResultUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Path;
import java.util.Arrays;

/**
 * @author jmal
 * @Description markdown
 */
@Controller
@Tag(name = "markdown管理")
@RestController
@RequiredArgsConstructor
public class MarkDownController {

    private final IMarkdownService markdownService;

    private final WebOssService webOssService;

    private final CommonFileService commonFileService;

    private final IUserService userService;

    private final FileInterceptor fileInterceptor;
    private final UserLoginHolder userLoginHolder;
    private final HttpServletRequest request;

    @Operation(summary = "获取markdown内容")
    @GetMapping("/markdown/p")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<?> getMarkDownContent(ArticleDTO articleDTO, Integer pageIndex, Integer pageSize) {
        articleDTO.setPageIndex(pageIndex);
        articleDTO.setPageSize(pageSize);
        if (CharSequenceUtil.isBlank(articleDTO.getMark())) {
            return markdownService.getMarkdownList(articleDTO);
        } else {
            return markdownService.getMarkDownOne(articleDTO);
        }
    }

    @Operation(summary = "编辑文档(根据fileId)")
    @PostMapping("/markdown/edit")
    @Permission("cloud:file:update")
    @LogOperatingFun(logType = LogOperation.Type.OPERATION)
    public ResponseResult<Object> editMarkdown(@RequestBody @Validated ArticleParamDTO upload) {
        return markdownService.editMarkdown(upload);
    }

    @Operation(summary = "修改文档排序")
    @PostMapping("/markdown/sort")
    @Permission("cloud:file:update")
    @LogOperatingFun
    public ResponseResult<Object> sortMarkdown(@RequestBody String[] fileIdList) {
        return markdownService.sortMarkdown(Arrays.asList(fileIdList));
    }

    @Operation(summary = "删除草稿")
    @DeleteMapping("/markdown/deleteDraft")
    @Permission("cloud:file:delete")
    @LogOperatingFun(logType = LogOperation.Type.OPERATION)
    public ResponseResult<Object> deleteDraft(@RequestParam String fileId, @RequestParam(required = false) String username) {
        return markdownService.deleteDraft(fileId, username);
    }

    @Operation(summary = "编辑文档(根据path)")
    @PostMapping("/markdown/edit1")
    @Permission("cloud:file:update")
    public ResponseResult<Object> editTextByPath(@RequestBody UploadApiParamDTO upload) {
        ResultUtil.checkParamIsNull(upload.getUsername(), upload.getUserId(), upload.getRelativePath(),
                upload.getContentText());
        // 操作权限只能来自已授权的分享，不能信任请求体中的权限列表。
        upload.setOperationPermissionList(null);
        if (!CharSequenceUtil.isBlank(upload.getMountFileId())) {
            FileDocument fileDocument = commonFileService.getById(upload.getMountFileId());
            if (fileDocument == null || Boolean.TRUE.equals(fileDocument.getIsFolder()) || fileDocument.getMountFileId() != null) {
                throw new CommonException(ExceptionType.FILE_NOT_FIND);
            }
            if (!fileDocument.getUserId().equals(userLoginHolder.getUserId())
                    && fileInterceptor.isNotAllowAccess(fileDocument, request)) {
                throw new CommonException(ExceptionType.ACCESS_FORBIDDEN);
            }
            upload.setUserId(fileDocument.getUserId());
            upload.setUsername(userService.getUserNameById(fileDocument.getUserId()));
            Path relative = UploadPaths.directory(fileDocument.getPath()).resolve(UploadPaths.segment(fileDocument.getName()));
            if (!relative.toString().equals(FileNameUtils.safeDecode(relative.toString()))) {
                throw new CommonException(ExceptionType.PARAMETERS_VALUE);
            }
            upload.setRelativePath(relative.toString());
            upload.setOperationPermissionList(fileDocument.getOperationPermissionList());
        }
        commonFileService.checkPermissionUsername(upload.getUsername(), upload.getOperationPermissionList(), OperationPermission.PUT);
        upload.setUserId(userService.getUserIdByUserName(upload.getUsername()));
        Path relative = UploadPaths.directory(upload.getRelativePath());
        if (relative.toString().isEmpty()) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE);
        }
        Path prePth = UploadPaths.userPath(upload.getUsername(), relative);
        String ossPath = UploadPaths.ossPath(prePth);
        if (ossPath != null) {
            webOssService.putObjectText(ossPath, prePth, upload.getContentText());
            return ResultUtil.success();
        }
        return markdownService.editTextByPath(upload);
    }

    @Operation(summary = "上传文档里的图片")
    @PostMapping("/upload-markdown-image")
    @Permission("cloud:file:upload")
    public ResponseResult<Object> uploadMarkdownImage(UploadImageDTO upload) {
        if (CharSequenceUtil.isBlank(upload.getUserId()) || CharSequenceUtil.isBlank(upload.getUsername())) {
            return ResultUtil.warning("参数里缺少 userId 或 username");
        }
        return markdownService.uploadMarkdownImage(upload);
    }

    @Operation(summary = "上传文档里链接图片")
    @PostMapping("/upload-markdown-link-image")
    @Permission("cloud:file:upload")
    @LogOperatingFun
    public ResponseResult<Object> uploadMarkdownLinkImage(@RequestBody MarkdownLinkImageRequest body) {
        UploadImageDTO upload = new UploadImageDTO();
        upload.setUrl(body.url());
        return markdownService.uploadMarkdownLinkImage(upload);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MarkdownLinkImageRequest(String url) implements Reflective {}

}
