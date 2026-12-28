package com.jmal.clouddisk.office;

import com.jmal.clouddisk.annotation.Permission;
import com.jmal.clouddisk.interceptor.ShareFileInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import com.jmal.clouddisk.office.model.OfficeConfigDTO;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.impl.ShareServiceImpl;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ResultUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * @author jmal
 * @Description office文件管理
 * @date 2022/8/11 16:29
 */
@Tag(name = "office文件管理")
@Slf4j
@RestController
@RequiredArgsConstructor
public class OfficeController {

    private final OfficeDocuments documents;

    private final ShareServiceImpl shareService;

    private final OfficeConfigService officeConfigService;

    @Operation(summary = "office 回调")
    @PostMapping(value = "/office/track", produces = "application/json")
    public String track(@RequestParam(Constants.FILE_ID) String fileId, @RequestBody(required = false) Map<String, Object> body,
                        @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        String token = body != null && body.get("token") instanceof String text ? text : null;
        int error = documents.track(fileId, token, authorization);
        return "{\"error\":" + error + "}";
    }

    @Operation(summary = "signature")
    @PostMapping("/office/signature")
    public ResponseResult<String> signature(@RequestBody Map<String, Object> config, HttpServletRequest request) {
        return ResultUtil.success(documents.sign(config, null, ShareFileInterceptor.requestShareToken(request)));
    }

    @Operation(summary = "获取office配置")
    @GetMapping("/office/config")
    @Permission(value = "cloud:file:list")
    public ResponseResult<OfficeConfigDTO> getOfficeConfig() {
        return ResultUtil.success(officeConfigService.getOfficeConfig());
    }

    @Operation(summary = "更新office配置")
    @PutMapping("/office/config")
    @Permission(value = "cloud:set:sync")
    public ResponseResult<OfficeConfigDTO> putOfficeConfig(@RequestBody @Validated OfficeConfigDTO officeConfigDTO) {
        officeConfigService.setOfficeConfig(officeConfigDTO);
        return ResultUtil.success();
    }

    @Operation(summary = "public signature")
    @PostMapping("/public/office/signature")
    public ResponseResult<String> signaturePublic(@RequestBody Map<String, Object> config, @RequestParam String shareId, String shareToken) {
        shareService.validShare(shareToken, shareId);
        return ResultUtil.success(documents.sign(config, shareId, shareToken));
    }

    @Operation(summary = "获取public office配置")
    @GetMapping("/public/office/config")
    public ResponseResult<OfficeConfigDTO> getPublicOfficeConfig(@RequestParam String shareId, String shareToken) {
        shareService.validShare(shareToken, shareId);
        return ResultUtil.success(officeConfigService.getOfficeConfig());
    }

}
