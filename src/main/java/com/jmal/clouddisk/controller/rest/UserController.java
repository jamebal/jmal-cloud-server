package com.jmal.clouddisk.controller.rest;

import com.jmal.clouddisk.annotation.LogOperatingFun;
import com.jmal.clouddisk.annotation.Permission;
import com.jmal.clouddisk.model.LogOperation;
import com.jmal.clouddisk.model.query.QueryUserDTO;
import com.jmal.clouddisk.model.rbac.ConsumerDTO;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ResultUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.Arrays;
import java.util.List;

/**
 * @author jmal
 * @Description ConsumerController
 */
@RestController
@RequestMapping("user")
@Tag(name = "用户管理")
public class UserController {

    @Autowired
    IUserService service;

    @Operation(summary = "添加用户")
    @PostMapping("/add")
    @Permission("sys:user:add")
    @LogOperatingFun
    public ResponseResult<Object> add(@Validated ConsumerDTO consumerDTO) {
        service.add(consumerDTO);
        return ResultUtil.success();
    }

    @Operation(summary = "删除用户")
    @DeleteMapping("/delete")
    @Permission("sys:user:delete")
    @LogOperatingFun
    public ResponseResult<Object> delete(@RequestParam String[] ids) {
        List<String> idList = Arrays.asList(ids);
        return service.delete(idList);
    }

    @InitBinder("profileUpdate")
    void bindProfileUpdate(WebDataBinder binder) {
        binder.setAllowedFields("id", "username", "showName", "slogan", "introduction", "webpDisabled", "avatar",
                "roles", "roles[*]", "groups", "groups[*]", "quota");
    }

    @Operation(summary = "修改用户")
    @PutMapping("/update")
    @Permission("sys:user:update")
    @LogOperatingFun
    public ResponseResult<Object> update(@ModelAttribute("profileUpdate") ConsumerDTO consumerDTO,
                                         @RequestParam(name = "blobAvatar", required = false) MultipartFile blobAvatar) {
        return service.update(consumerDTO, blobAvatar);
    }

    @Operation(summary = "修改用户密码", description = "修改本人密码须同时提交 oldPassword；只有管理员可以修改其他用户的密码。")
    @PutMapping("/update-pass")
    @Permission("sys:user:update")
    @LogOperatingFun
    public ResponseResult<Object> updatePass(@RequestParam(name = "id", required = false) String id,
                                             @RequestParam(name = "password", required = false) String password,
                                             @RequestParam(name = "oldPassword", required = false) String oldPassword) {
        return service.updatePass(id, password, oldPassword);
    }

    @Operation(summary = "重置密码", description = "仅管理员可为其他用户重置密码，必须提交新 password。")
    @PutMapping("/reset-pass")
    @Permission(value = "sys:user:update")
    @LogOperatingFun
    public ResponseResult<Object> resetPass(@RequestParam(name = "id", required = false) String id,
                                            @RequestParam(name = "password", required = false) String password) {
        return service.resetPass(id, password);
    }

    @Operation(summary = "用户信息(自己)")
    @GetMapping("/info")
    public ResponseResult<ConsumerDTO> consumerInfo() {
        return service.info();
    }

    @Operation(summary = "用户信息")
    @GetMapping("/userInfo")
    @Permission("sys:user:list")
    public ResponseResult<ConsumerDTO> consumerInfo(@RequestParam String id) {
        return service.userInfo(id);
    }

    @Operation(summary = "获取用户名")
    @GetMapping("/username")
    @Permission("cloud:file:list")
    public ResponseResult<String> getUsernameByUserId(@RequestParam String userId) {
        return ResultUtil.success(service.getUserNameById(userId));
    }

    @Operation(summary = "用户信息列表")
    @GetMapping("/userList")
    @Permission("sys:user:list")
    @LogOperatingFun(logType = LogOperation.Type.BROWSE)
    public ResponseResult<List<ConsumerDTO>> consumerList(QueryUserDTO queryDTO) {
        return service.userList(queryDTO);
    }

}
