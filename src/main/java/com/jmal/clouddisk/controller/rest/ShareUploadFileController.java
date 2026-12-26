package com.jmal.clouddisk.controller.rest;

import cn.hutool.core.text.CharSequenceUtil;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.OperationPermission;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IFileService;
import com.jmal.clouddisk.service.IShareService;
import com.jmal.clouddisk.service.ShareAccess;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.util.FileNameUtils;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.UploadPaths;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.File;
import java.io.IOException;
import java.util.Objects;


@Tag(name = "分享链接里的上传接口")
@RestController
@RequiredArgsConstructor
public class ShareUploadFileController {

    private final IFileService fileService;

    private final IShareService shareService;

    private final IUserService userService;

    private final CommonFileService commonFileService;


    @Operation(summary = "检查文件是否存在")
    @PostMapping("/public/checkExist")
    public ResponseResult<Object> publicCheckFileExist(HttpServletRequest request, @RequestBody UploadApiParamDTO upload) throws IOException {
        setUploadParameter(request, upload);
        if (upload.getFilenames() != null && !upload.getFilenames().isEmpty()) {
            upload.getFilenames().forEach(name -> UploadPaths.relative(FileNameUtils.safeDecode(name)));
        } else {
            UploadPaths.file(upload);
        }
        return fileService.checkChunkUploaded(upload);
    }

    @Operation(summary = "检查文件/分片是否存在")
    @GetMapping("/public/upload")
    public ResponseResult<Object> checkUpload(HttpServletRequest request, UploadApiParamDTO upload) throws IOException {
        return publicCheckFileExist(request, upload);
    }

    @Operation(summary = "文件上传")
    @PostMapping("/public/upload")
    public ResponseResult<Object> uploadPost(HttpServletRequest request, UploadApiParamDTO upload) throws IOException {
        setUploadParameter(request, upload);
        UploadPaths.file(upload);
        return fileService.upload(upload);
    }

    @Operation(summary = "文件夹上传")
    @PostMapping("/public/upload-folder")
    public ResponseResult<Object> uploadFolder(HttpServletRequest request, UploadApiParamDTO upload) {
        setUploadParameter(request, upload);
        UploadPaths.folder(upload);
        return fileService.uploadFolder(upload);
    }

    @Operation(summary = "合并文件")
    @PostMapping("/public/merge")
    public ResponseResult<Object> merge(HttpServletRequest request, UploadApiParamDTO upload) throws IOException {
        setUploadParameter(request, upload);
        UploadPaths.file(upload);
        return fileService.merge(upload);
    }

    private void setUploadParameter(HttpServletRequest request, UploadApiParamDTO upload) {
        if (request.getHeader(Constants.SHARE_ID) == null || request.getHeader(Constants.SHARE_TOKEN) == null) {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS);
        }
        ShareDO share = shareService.getShare(request.getHeader(Constants.SHARE_ID));
        if (share == null || CharSequenceUtil.isBlank(share.getFileId())) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
        shareService.validShare(request.getHeader(Constants.SHARE_TOKEN), share);
        if (share.getOperationPermissionList() == null || !share.getOperationPermissionList().contains(OperationPermission.UPLOAD)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }

        FileDocument root = requireFolderDocument(share.getFileId());
        String fileId = upload.getFileId();
        FileDocument destination = CharSequenceUtil.isBlank(fileId) || "null".equals(fileId) || share.getFileId().equals(fileId)
                ? root : requireFolderDocument(fileId);
        if (!Objects.equals(share.getUserId(), root.getUserId()) || !ShareAccess.contains(root, destination)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }

        String username = userService.getUserNameById(root.getUserId());
        UploadPaths.segment(username);
        upload.authorizeShareUpload(username, root.getUserId(), File.separator + UploadPaths.documentFolder(destination));
    }

    private FileDocument requireFolderDocument(String fileId) {
        FileDocument document = commonFileService.getFileDocumentById(fileId, true);
        if (document == null || !fileId.equals(document.getId()) || !Boolean.TRUE.equals(document.getIsFolder())) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
        return document;
    }
}
