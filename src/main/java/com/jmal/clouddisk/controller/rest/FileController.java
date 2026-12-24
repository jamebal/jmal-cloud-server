package com.jmal.clouddisk.controller.rest;

import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.core.util.BooleanUtil;
import com.jmal.clouddisk.annotation.LogOperatingFun;
import com.jmal.clouddisk.annotation.Permission;
import com.jmal.clouddisk.config.Reflective;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.interceptor.FileInterceptor;
import com.jmal.clouddisk.model.EditTagDTO;
import com.jmal.clouddisk.model.LogOperation;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.FileIntroVO;
import com.jmal.clouddisk.oss.web.WebOssService;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IFileService;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.service.ShareAccess;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.service.impl.UserFileService;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import com.jmal.clouddisk.util.FileResponsePolicy;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.FileNameUtils;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ResultUtil;
import com.jmal.clouddisk.util.UploadPaths;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * @author jmal
 * @Description 云文件管理控制器
 * @Author jmal
 * @Date 2020-01-27 12:59
 */
@Tag(name = "文件管理")
@RestController
@RequiredArgsConstructor
public class FileController {

    private final IFileService fileService;

    private final CommonFileService commonFileService;

    private final UserFileService userFileService;

    private final WebOssService webOssService;

    private final UserLoginHolder userLoginHolder;

    private final IUserService userService;

    private final FileInterceptor fileInterceptor;

    private final HttpServletRequest request;

    private FileDocument getReadableFile(String id) {
        return checkReadableFile(commonFileService.getById(id));
    }

    private FileDocument checkReadableFile(FileDocument file) {
        if (file == null) {
            throw new CommonException(ExceptionType.FILE_NOT_FIND);
        }
        String userId = userLoginHolder.getUserId();
        if (!ShareAccess.isOwner(userId, file.getUserId()) && fileInterceptor.isNotAllowAccess(file, request)) {
            throw new CommonException(ExceptionType.ACCESS_FORBIDDEN);
        }
        return file;
    }

    private void checkReadablePath(String username, String path) {
        UploadPaths.segment(username);
        Path relativePath = UploadPaths.directory(FileNameUtils.decodeAndCheckPath(path));
        if (username.equals(userLoginHolder.getUsername())) {
            return;
        }
        if (relativePath.toString().isEmpty()) {
            throw new CommonException(ExceptionType.ACCESS_FORBIDDEN);
        }
        String parent = relativePath.getParent() == null ? File.separator : relativePath.getParent().toString();
        if (!parent.startsWith(File.separator)) {
            parent = File.separator + parent;
        }
        if (!parent.endsWith(File.separator)) {
            parent += File.separator;
        }
        checkReadableFile(fileService.getFileDocumentByPathAndName(parent,
                relativePath.getFileName().toString(), username, true));
    }

    public record DownloadBeforeResult(boolean allowDownload, boolean isRedirect, String redirectUrl)
            implements Reflective {
    }

    @Operation(summary = "根据id获取文件信息")
    @GetMapping("/file_info")
    @Permission("cloud:file:list")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<FileDocument> getFileById(@RequestParam String id) {
        FileDocument file = commonFileService.getById(id);
        if (file == null) {
            throw new CommonException(ExceptionType.ACCESS_FORBIDDEN);
        }
        return ResultUtil.success(readableMetadata(checkReadableFile(file)));
    }

    private FileDocument readableMetadata(FileDocument file) {
        return ShareAccess.isOwner(userLoginHolder.getUserId(), file.getUserId())
                ? file : ShareAccess.withoutExtractionCode(file);
    }

    @Operation(summary = "文件列表")
    @GetMapping("/list")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Object> list(UploadApiParamDTO upload) {
        if (CharSequenceUtil.isNotBlank(upload.getFolder()) && !Constants.REGION_DEFAULT.equals(upload.getFolder())
                && !UploadPaths.directory(upload.getCurrentDirectory()).toString().isEmpty()) {
            FileDocument folder = getReadableFile(upload.getFolder());
            if (!Boolean.TRUE.equals(folder.getIsFolder())) {
                throw new CommonException(ExceptionType.ACCESS_FORBIDDEN);
            }
            upload.setUsername(userService.getUserNameById(folder.getUserId()));
            upload.setCurrentDirectory(folder.getPath() + folder.getName());
            upload.setFolder(null);
            upload.setProps(java.util.Map.of("fileUsername", upload.getUsername()));
        } else {
            checkReadablePath(upload.getUsername(), upload.getCurrentDirectory());
            upload.setFolder(null);
        }
        // 查询使用的 userId 必须与实际目录的 username 一致。
        upload.setUserId(userService.getUserIdByUserName(upload.getUsername()));
        if (CharSequenceUtil.isBlank(upload.getUserId())) {
            throw new CommonException(ExceptionType.ACCESS_FORBIDDEN);
        }
        if (!upload.getUserId().equals(userLoginHolder.getUserId())) {
            // 分享目录不能通过分类/回收站筛选扩大为整个用户空间的查询。
            upload.setQueryFileType(Constants.PATH_FIELD);
            upload.setIsTrash(false);
        }
        return fileService.listFiles(upload);
    }

    @Operation(summary = "查找下级目录")
    @GetMapping("/query-file-tree")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Object> queryFileTree(UploadApiParamDTO upload, String fileId) {
        return fileService.queryFileTree(upload, fileId);
    }

    @Operation(summary = "搜索文件")
    @GetMapping("/search-file")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<List<FileIntroVO>> searchFile(UploadApiParamDTO upload, String keyword) {
        return fileService.searchFile(upload, keyword);
    }

    @Operation(summary = "搜索文件并打开文件夹")
    @GetMapping("/search-file-open")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Object> searchFileAndOpenDir(UploadApiParamDTO upload, String id, String folder) {
        return fileService.searchFileAndOpenDir(upload, id, folder);
    }

    @Operation(summary = "图片上传(Typora自定义命令上传图片接口)")
    @PostMapping("/img-upload")
    @LogOperatingFun
    @Permission("cloud:file:upload")
    public String imgUpload(HttpServletRequest request, MultipartFile file) {
        if (file == null) {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS.getCode(), "缺少文件参数, file");
        }
        String filepath = request.getHeader(Constants.FILE_PATH);
        if (CharSequenceUtil.isBlank(filepath)) {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS.getCode(),
                    "headers里缺少参数, filepath: 远程目标文件夹, 例如: '/Image/Typora/Public/Images'");
        }
        String baseUrl = request.getHeader("baseurl");
        if (CharSequenceUtil.isBlank(baseUrl)) {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS.getCode(),
                    "headers里缺少参数, baseUrl: 远程服务器地址, 例如: 'https://www.jmal.top/api'");
        }
        return fileService.imgUpload(baseUrl, filepath, file);
    }

    @Operation(summary = "文件上传")
    @PostMapping("upload")
    @Permission("cloud:file:upload")
    public ResponseResult<Object> uploadPost(UploadApiParamDTO upload) throws IOException {
        return fileService.upload(upload);
    }

    @Operation(summary = "文件夹上传")
    @PostMapping("upload-folder")
    @Permission("cloud:file:upload")
    public ResponseResult<Object> uploadFolder(UploadApiParamDTO upload) {
        return fileService.uploadFolder(upload);
    }

    @Operation(summary = "新建文件夹")
    @PostMapping("new_folder")
    @Permission("cloud:file:upload")
    public ResponseResult<Object> newFolder(UploadApiParamDTO upload) {
        return fileService.newFolder(upload);
    }

    @Operation(summary = "检查文件/分片是否存在")
    @GetMapping("upload")
    @Permission("cloud:file:upload")
    public ResponseResult<Object> checkUpload(UploadApiParamDTO upload) throws IOException {
        return fileService.checkChunkUploaded(upload);
    }

    @Operation(summary = "检查文件是否存在")
    @PostMapping("checkExist")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    @Permission("cloud:file:upload")
    public ResponseResult<Object> checkFileExist(@RequestBody UploadApiParamDTO upload) throws IOException {
        return fileService.checkChunkUploaded(upload);
    }

    @Operation(summary = "合并文件")
    @PostMapping("merge")
    @Permission("cloud:file:upload")
    public ResponseResult<Object> merge(UploadApiParamDTO upload) throws IOException {
        return fileService.merge(upload);
    }

    @Operation(summary = "读取simText文件")
    @GetMapping("/preview/text")
    @Permission("cloud:file:list")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Object> previewText(@RequestParam String id, @RequestParam String path,
            @RequestParam String fileName, Boolean content) {
        getReadableFile(id);
        String ossPath = CaffeineUtil.getOssPath(Paths.get(id));
        if (ossPath != null) {
            Path prePth = Paths.get(id);
            return ResultUtil.success(webOssService.readToText(ossPath, prePth, content));
        }
        return ResultUtil.success(fileService.getById(id, content).map(this::readableMetadata));
    }

    @Operation(summary = "流式读取simText文件")
    @GetMapping("/preview/text/stream")
    @Permission("cloud:file:list")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseEntity<StreamingResponseBody> previewTextStream(@RequestParam String id, @RequestParam String path,
            @RequestParam String fileName) {
        getReadableFile(id);
        String ossPath = CaffeineUtil.getOssPath(Paths.get(id));
        StreamingResponseBody responseBody;
        if (ossPath != null) {
            Path prePth = Paths.get(id);
            responseBody = webOssService.readToTextStream(ossPath, prePth);
        } else {
            responseBody = fileService.getStreamById(id);
        }
        return FileResponsePolicy.textStream(responseBody);
    }

    @Operation(summary = "根据path读取simText文件")
    @GetMapping("/preview/path/text")
    @Permission("cloud:file:list")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Object> previewTextByPath(@RequestParam String path, @RequestParam String username) {
        checkReadablePath(username, path);
        Path prePth = Paths.get(username, path);
        String ossPath = CaffeineUtil.getOssPath(prePth);
        if (ossPath != null) {
            return ResultUtil.success(webOssService.readToText(ossPath, prePth, false));
        }
        return ResultUtil.success(fileService.previewTextByPath(FileNameUtils.decodeAndCheckPath(path), username));
    }

    @Operation(summary = "根据path流式读取simText文件")
    @GetMapping("/preview/path/text/stream")
    @Permission("cloud:file:list")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseEntity<StreamingResponseBody> previewTextByPathStream(@RequestParam String path,
            @RequestParam String username) {
        checkReadablePath(username, path);
        Path prePth = Paths.get(username, path);
        String ossPath = CaffeineUtil.getOssPath(prePth);
        StreamingResponseBody responseBody;
        if (ossPath != null) {
            responseBody = webOssService.readToTextStream(ossPath, prePth);
        } else {
            responseBody = fileService.previewTextByPathStream(FileNameUtils.decodeAndCheckPath(path), username);
        }
        return FileResponsePolicy.textStream(responseBody);
    }

    @Operation(summary = "是否允许下载")
    @GetMapping("/isAllowDownload")
    @Permission("cloud:file:download")
    public ResponseResult<DownloadBeforeResult> isAllowDownload(@RequestParam List<String> fileIds) {
        return fileService.isAllowDownload(fileIds);
    }

    @Operation(summary = "是否允许批量下载")
    @GetMapping("/isAllowPackageDownload")
    @Permission("cloud:file:packageDownload")
    public ResponseResult<FileController.DownloadBeforeResult> isAllowPackageDownload(
            @RequestParam List<String> fileIds) {
        return fileService.isAllowPackageDownload(fileIds);
    }

    @Operation(summary = "打包下载")
    @GetMapping("/packageDownload")
    @Permission("cloud:file:packageDownload")
    @LogOperatingFun
    public void packageDownload(HttpServletRequest request, HttpServletResponse response,
            @RequestParam String[] fileIds) {
        if (fileIds != null && fileIds.length > 0) {
            List<String> fileIdList = Arrays.asList(fileIds);
            fileService.packageDownload(request, response, fileIdList);
        } else {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS.getCode(),
                    ExceptionType.MISSING_PARAMETERS.getMsg());
        }
    }

    @Operation(summary = "显示缩略图")
    @GetMapping("/view/thumbnail")
    @Permission("cloud:file:list")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseEntity<InputStreamResource> thumbnail(@RequestParam String id, Boolean showCover) {
        if (CharSequenceUtil.isBlank(id)) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        getReadableFile(id);
        String ossPath = CaffeineUtil.getOssPath(Paths.get(id));
        if (ossPath != null) {
            return webOssService.thumbnail(ossPath, id);
        }
        Optional<FileDocument> file = fileService.thumbnail(id, showCover);
        return file.map(fileService::getImageInputStreamResourceEntity)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).build());
    }

    @Operation(summary = "显示缩略图")
    @GetMapping("/view/thumbnail/user/{username}")
    @Permission("cloud:file:list")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseEntity<InputStreamResource> thumbnailByUsername(@PathVariable String username, Boolean showCover) {
        String avatar = userService.getAvatarByUsername(username);
        return thumbnail(avatar, showCover);
    }

    @Operation(summary = "显示缩略图")
    @GetMapping("/view/thumbnail/{filename}")
    @Permission("cloud:file:list")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseEntity<InputStreamResource> thumbnailName(@RequestParam String id, Boolean showCover) {
        return thumbnail(id, showCover);
    }

    @Operation(summary = "显示缩略图(媒体封面)")
    @GetMapping("/view/cover")
    @Permission("cloud:file:list")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseEntity<InputStreamResource> coverOfMedia(String id) {
        ResultUtil.checkParamIsNull(id);
        getReadableFile(id);
        Optional<FileDocument> file = fileService.coverOfMedia(id, null);
        return file.map(fileService::getImageInputStreamResourceEntity)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).build());
    }

    @Operation(summary = "收藏文件或文件夹")
    @PostMapping("/favorite")
    @LogOperatingFun
    @Permission("cloud:file:update")
    public ResponseResult<Object> favorite(@RequestParam String[] fileIds) {
        if (fileIds != null && fileIds.length > 0) {
            List<String> list = Arrays.asList(fileIds);
            return fileService.favorite(list);
        } else {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS.getCode(),
                    ExceptionType.MISSING_PARAMETERS.getMsg());
        }
    }

    @Operation(summary = "设置文件标签")
    @PostMapping("/setTag")
    @LogOperatingFun
    @Permission("cloud:file:update")
    public ResponseResult<Object> setTag(@RequestBody @Validated EditTagDTO editTagDTO) {
        return fileService.setTag(editTagDTO);
    }

    @Operation(summary = "设置文件标签颜色")
    @PutMapping("/updateTag")
    @LogOperatingFun
    @Permission("cloud:file:update")
    public ResponseResult<Object> updateTag(@RequestParam String tagId, @RequestParam String name,
            @RequestParam String color) {
        return fileService.setTag(tagId, name, color);
    }

    @Operation(summary = "删除文件标签")
    @DeleteMapping("/deleteTag")
    @LogOperatingFun
    @Permission("cloud:file:update")
    public ResponseResult<Object> deleteTag(@RequestParam String tagId) {
        return fileService.deleteTag(tagId);
    }

    @Operation(summary = "设为公共文件")
    @PutMapping("/setPublic")
    @LogOperatingFun
    @Permission("cloud:file:update")
    public ResponseResult<Object> setPublic(@RequestParam String fileId) {
        userFileService.setPublic(fileId);
        return ResultUtil.success();
    }

    @Operation(summary = "取消收藏")
    @PostMapping("/unFavorite")
    @LogOperatingFun
    @Permission("cloud:file:update")
    public ResponseResult<Object> unFavorite(@RequestParam String[] fileIds) {
        if (fileIds != null && fileIds.length > 0) {
            List<String> list = Arrays.asList(fileIds);
            return fileService.unFavorite(list);
        } else {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS.getCode(),
                    ExceptionType.MISSING_PARAMETERS.getMsg());
        }
    }

    @Operation(summary = "删除文件")
    @DeleteMapping("/delete")
    @Permission("cloud:file:delete")
    public ResponseResult<Object> delete(@RequestParam String username, @RequestParam String[] fileIds,
            @RequestParam String currentDirectory, Boolean sweep) {
        if (fileIds != null && fileIds.length > 0) {
            List<String> list = Arrays.asList(fileIds);
            return fileService.delete(username, currentDirectory, list, userLoginHolder.getUsername(),
                    BooleanUtil.isTrue(sweep));
        } else {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS.getCode(),
                    ExceptionType.MISSING_PARAMETERS.getMsg());
        }
    }

    @Operation(summary = "放回原处")
    @PostMapping("/restore")
    @Permission("cloud:file:upload")
    public ResponseResult<Object> restore(@RequestParam String[] fileIds) {
        if (fileIds != null && fileIds.length > 0) {
            List<String> list = Arrays.asList(fileIds);
            return fileService.restore(list, userLoginHolder.getUsername());
        } else {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS.getCode(),
                    ExceptionType.MISSING_PARAMETERS.getMsg());
        }
    }

    @Operation(summary = "彻底删除")
    @DeleteMapping("/sweep")
    @Permission("cloud:file:delete")
    public ResponseResult<Object> sweep(@RequestParam String[] fileIds) {
        if (fileIds != null && fileIds.length > 0) {
            List<String> list = Arrays.asList(fileIds);
            return fileService.sweep(list, userLoginHolder.getUsername());
        } else {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS.getCode(),
                    ExceptionType.MISSING_PARAMETERS.getMsg());
        }
    }

    @Operation(summary = "清空回收站")
    @DeleteMapping("/clear-trash")
    @LogOperatingFun
    @Permission("cloud:file:delete")
    public ResponseResult<Object> clearTrash() {
        return fileService.clearTrash(userLoginHolder.getUsername());
    }

    @Operation(summary = "重命名")
    @GetMapping("/rename")
    @LogOperatingFun
    @Permission("cloud:file:update")
    public ResponseResult<Object> rename(@RequestParam String newFileName, @RequestParam String username,
            @RequestParam String id, String folder) {
        return fileService.rename(FileNameUtils.decodeAndCheckPath(newFileName), username, id, folder);
    }

    @Operation(summary = "移动或复制前检查目标目录是否存在要移动或复制的文件")
    @GetMapping("/check-move-copy")
    @Permission("cloud:file:update")
    public ResponseResult<List<FileDocument>> checkMoveOrCopy(UploadApiParamDTO upload, @RequestParam String[] froms,
            String to) throws IOException {
        if (froms != null && froms.length > 0) {
            List<String> list = Arrays.asList(froms);
            return fileService.checkMoveOrCopy(upload, list, to, request.getHeader(Constants.SHARE_TOKEN));
        } else {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS.getCode(),
                    ExceptionType.MISSING_PARAMETERS.getMsg());
        }
    }

    @Operation(summary = "移动文件/文件夹")
    @GetMapping("/move")
    @Permission("cloud:file:update")
    public ResponseResult<Object> move(UploadApiParamDTO upload, @RequestParam String[] froms, String to)
            throws IOException {
        if (froms != null && froms.length > 0) {
            List<String> list = Arrays.asList(froms);
            return fileService.move(upload, list, to, request.getHeader(Constants.SHARE_TOKEN));
        } else {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS.getCode(),
                    ExceptionType.MISSING_PARAMETERS.getMsg());
        }
    }

    @Operation(summary = "复制文件/文件夹")
    @GetMapping("/copy")
    @Permission("cloud:file:update")
    public ResponseResult<Object> copy(UploadApiParamDTO upload, @RequestParam String[] froms, String to)
            throws IOException {
        if (froms != null && froms.length > 0) {
            List<String> list = Arrays.asList(froms);
            return fileService.copy(upload, list, to, request.getHeader(Constants.SHARE_TOKEN));
        } else {
            throw new CommonException(ExceptionType.MISSING_PARAMETERS.getCode(),
                    ExceptionType.MISSING_PARAMETERS.getMsg());
        }
    }

    @Operation(summary = "创建副本")
    @GetMapping("/duplicate")
    @Permission("cloud:file:update")
    public ResponseResult<Object> duplicate(@RequestParam String fileId, @RequestParam String newFilename) {
        return fileService.duplicate(fileId, newFilename);
    }

    @Operation(summary = "解压zip文件")
    @GetMapping("/unzip")
    @Permission("cloud:file:update")
    public ResponseResult<Object> unzip(@RequestParam String fileId, String destFileId) {
        return fileService.unzip(fileId, destFileId);
    }

    @Operation(summary = "获取目录下的文件")
    @GetMapping("/listfiles")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Object> listFiles(@RequestParam String path, @RequestParam String username, Boolean tempDir) {
        Boolean dir = tempDir;
        if (dir == null) {
            dir = false;
        }
        return fileService.listFiles(FileNameUtils.decodeAndCheckPath(path), username, dir);
    }

    @Operation(summary = "获取上级文件列表")
    @GetMapping("/upper-level-list")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<Object> upperLevelList(@RequestParam String path, @RequestParam String username) {
        return fileService.upperLevelList(FileNameUtils.decodeAndCheckPath(path), username);
    }

    @Operation(summary = "根据path删除文件/文件夹")
    @DeleteMapping("/delFile")
    @Permission("cloud:file:delete")
    public ResponseResult<Object> delFile(@RequestParam String path, @RequestParam String username) {
        return fileService.delFile(FileNameUtils.decodeAndCheckPath(path), username);
    }

    @Operation(summary = "根据path重命名")
    @GetMapping("/rename/path")
    @Permission("cloud:file:update")
    public ResponseResult<Object> renameByPath(@RequestParam String newFileName, @RequestParam String username,
            @RequestParam String path) {
        return fileService.renameByPath(FileNameUtils.decodeAndCheckPath(newFileName), username,
                FileNameUtils.decodeAndCheckPath(path));
    }

    @Operation(summary = "根据path添加文件/文件夹")
    @PostMapping("/addfile")
    @Permission("cloud:file:upload")
    public ResponseResult<FileIntroVO> addFile(@RequestParam String fileName, @RequestParam Boolean isFolder,
            @RequestParam String username, @RequestParam String parentPath, String folder) {
        return fileService.addFile(FileNameUtils.decodeAndCheckPath(fileName), isFolder, username,
                FileNameUtils.decodeAndCheckPath(parentPath), folder);
    }
}
