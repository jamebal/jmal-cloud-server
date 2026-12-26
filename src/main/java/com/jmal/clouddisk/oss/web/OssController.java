package com.jmal.clouddisk.oss.web;

import cn.hutool.core.net.URLDecoder;
import cn.hutool.core.text.CharSequenceUtil;
import com.jmal.clouddisk.annotation.LogOperatingFun;
import com.jmal.clouddisk.annotation.Permission;
import com.jmal.clouddisk.config.Reflective;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.LogOperation;
import com.jmal.clouddisk.oss.BucketInfo;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.OssConfigService;
import com.jmal.clouddisk.oss.PartInfo;
import com.jmal.clouddisk.oss.web.model.OssConfigDTO;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import com.jmal.clouddisk.util.CaffeineUtil;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ResultUtil;
import com.jmal.clouddisk.util.UploadPaths;
import com.jmal.clouddisk.util.UrlEncodingChecker;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.jetbrains.annotations.NotNull;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("oss")
@Tag(name = "OSS管理")
@RequiredArgsConstructor
public class OssController {

    static final int MAX_MULTIPART_PARTS = 10_000;
    private static final int MAX_ENCODED_OBJECT_PATH_LENGTH =
            (UploadPaths.MAX_PATH_BYTES + UploadPaths.MAX_SEGMENT_BYTES * 2) * 3 + 3;

    private final OssConfigService ossConfigService;

    public final WebOssService webOssService;

    private final UserLoginHolder userLoginHolder;

    @Operation(summary = "获取支持的平台的列表")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    @GetMapping("getPlatformList")
    public ResponseResult<List<Map<String, String>>> getPlatformList() {
        return ResultUtil.success(webOssService.getPlatformList());
    }

    @Operation(summary = "OSS配置列表")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    @GetMapping("ossConfigList")
    @Permission(value = "cloud:oss:get")
    public ResponseResult<Object> ossConfigList() {
        return ossConfigService.ossConfigList();
    }

    @Operation(summary = "新增/修改OSS配置")
    @LogOperatingFun(logType = LogOperation.Type.OPERATION)
    @PutMapping("putOssConfig")
    @Permission(value = "cloud:oss:put")
    public ResponseResult<Object> putOssConfig(@Valid @RequestBody OssConfigDTO ossConfigDTO) {
        ossConfigService.putOssConfig(ossConfigDTO);
        return ResultUtil.success();
    }

    @Operation(summary = "删除OSS配置")
    @LogOperatingFun(logType = LogOperation.Type.OPERATION)
    @DeleteMapping("deleteOssConfig")
    @Permission(value = "cloud:oss:delete")
    public ResponseResult<Object> deleteOssConfig(@RequestParam String id) {
        return ossConfigService.deleteOssConfig(id);
    }

    @Operation(summary = "获取上传预签名URL")
    @GetMapping("/presign/upload")
    @Permission("cloud:file:upload")
    public ResponseResult<String> getUploadUrl(@RequestParam String objectName,
                                               @RequestParam(required = false) String contentType) {
        Result result = getResult(objectName);
        String url = result.ossService().getPresignedPutUrl(result.realityObjectName, contentType, 3600);
        return ResultUtil.success(url);
    }

    @Operation(summary = "获取下载预签名URL")
    @GetMapping("/presign/download")
    @Permission("cloud:file:download")
    public ResponseResult<String> getDownloadUrl(@RequestParam String objectName) {
        Result result = getResult(objectName);
        String url = result.ossService().getPresignedObjectUrl(result.realityObjectName, 3600, false);
        return ResultUtil.success(url);
    }

    @Operation(summary = "初始化分片上传")
    @PostMapping("/presign/upload/multipart/init")
    @Permission("cloud:file:upload")
    public ResponseResult<String> initMultipartUpload(@RequestParam String objectName) {
        Result result = getResult(objectName);
        return ResultUtil.success(result.ossService().initiateMultipartUpload(result.realityObjectName));
    }

    @Operation(summary = "获取分片上传预签名URLs")
    @GetMapping("/presign/upload/multipart/presign-urls")
    @Permission("cloud:file:upload")
    public ResponseResult<Map<Integer, String>> getMultipartPresignUrls(@RequestParam String objectName, @RequestParam String uploadId, @RequestParam int totalParts) {
        Result result = getResult(objectName);
        if (totalParts < 1 || totalParts > MAX_MULTIPART_PARTS) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE.getCode(), "分片数量必须在1到10000之间");
        }
        Map<Integer, String> urls = result.ossService().getPresignedUploadPartUrls(result.realityObjectName, uploadId, totalParts, 3600);
        return ResultUtil.success(urls);
    }

    @Operation(summary = "完成分片上传")
    @PostMapping("/presign/upload/multipart/complete")
    @Permission("cloud:file:upload")
    public ResponseResult<Object> completeMultipartUpload(@RequestBody CompleteMultipartUploadRequest completeMultipartUploadRequest) {
        Result result = getResult(completeMultipartUploadRequest.getObjectName());
        result.ossService().completeMultipartUploadWithParts(result.realityObjectName, completeMultipartUploadRequest.getUploadId(), completeMultipartUploadRequest.getParts(), completeMultipartUploadRequest.getFileTotalSize());
        return ResultUtil.success();
    }

    @Data
    public static class CompleteMultipartUploadRequest {
        private String objectName;
        private String uploadId;
        private List<PartInfo> parts;
        private Long fileTotalSize;
    }

    @Operation(summary = "取消分片上传")
    @PostMapping("/presign/upload/multipart/abort")
    @Permission("cloud:file:upload")
    public ResponseResult<Object> abortMultipartUpload(@RequestParam String objectName, @RequestParam String uploadId) {
        Result result = getResult(objectName);
        result.ossService().abortMultipartUpload(result.realityObjectName, uploadId);
        return ResultUtil.success();
    }

    @NotNull
    private Result getResult(String objectName) {
        String username = userLoginHolder.getUsername();
        if (CharSequenceUtil.isBlank(username)) {
            throw new CommonException(ExceptionType.LOGIN_EXCEPTION);
        }
        if (CharSequenceUtil.isBlank(objectName) || objectName.length() > MAX_ENCODED_OBJECT_PATH_LENGTH) {
            throw invalidObjectPath();
        }

        // 按同一组路径段校验挂载点并提取 key，不进行路径归一化或二次解码。
        String[] segments = (objectName.startsWith("/") ? objectName.substring(1) : objectName).split("/", -1);
        if (segments.length < 3 || segments.length - 2 > UploadPaths.MAX_PATH_DEPTH) {
            throw invalidObjectPath();
        }
        for (int i = 0; i < segments.length; i++) {
            String segment = decodeObjectPathSegment(segments[i]);
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment) || segment.indexOf('/') >= 0
                    || segment.indexOf('\\') >= 0 || segment.indexOf('\0') >= 0
                    || segment.length() > UploadPaths.MAX_SEGMENT_BYTES
                    || segment.getBytes(StandardCharsets.UTF_8).length > UploadPaths.MAX_SEGMENT_BYTES
                    || UrlEncodingChecker.isUrlEncoded(segment)) {
                throw invalidObjectPath();
            }
            segments[i] = segment;
        }

        String realityObjectName = String.join("/", Arrays.copyOfRange(segments, 2, segments.length));
        if (CharSequenceUtil.isBlank(segments[1]) || CharSequenceUtil.isBlank(realityObjectName)
                || realityObjectName.length() > UploadPaths.MAX_PATH_BYTES
                || realityObjectName.getBytes(StandardCharsets.UTF_8).length > UploadPaths.MAX_PATH_BYTES) {
            throw invalidObjectPath();
        }
        if (!username.equals(segments[0])) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        String ossPath = "/" + segments[0] + "/" + segments[1];
        BucketInfo bucketInfo = CaffeineUtil.getOssDiameterPrefixCache(ossPath);
        if (bucketInfo == null) {
            throw new CommonException(ExceptionType.WARNING.getCode(), "无法获取文件的OSS存储路径");
        }
        if (!username.equals(bucketInfo.getUsername())) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        return new Result(OssConfigService.getOssStorageService(ossPath), realityObjectName);
    }

    private static String decodeObjectPathSegment(String segment) {
        if (!UrlEncodingChecker.isUrlEncoded(segment)) {
            return segment;
        }
        try {
            // 保留字面量 '+'，也不允许无效 UTF-8 被替换成另一个合法 key。
            byte[] decoded = URLDecoder.decode(segment.getBytes(StandardCharsets.UTF_8), false);
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(decoded)).toString();
        } catch (CharacterCodingException e) {
            throw invalidObjectPath();
        }
    }

    private static CommonException invalidObjectPath() {
        return new CommonException(ExceptionType.PARAMETERS_VALUE.getCode(), "无效的OSS对象路径");
    }

    private record Result(IOssService ossService, String realityObjectName) implements Reflective {}


}
