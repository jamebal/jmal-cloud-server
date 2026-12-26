package com.jmal.clouddisk.service;

import cn.hutool.core.text.CharSequenceUtil;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.OperationPermission;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.util.ShortSignedIdUtil;
import com.jmal.clouddisk.util.TimeUntils;
import com.jmal.clouddisk.util.UploadPaths;
import org.springframework.beans.BeanUtils;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;

public record ShareAccess(ShareDO share, FileDocument root) {

    public static boolean isOwner(String callerId, String ownerId) {
        return CharSequenceUtil.isNotBlank(callerId) && callerId.equals(ownerId);
    }

    public static void requireOwner(String callerId, String ownerId) {
        if (!isOwner(callerId, ownerId)) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
    }

    public static boolean isActive(ShareDO share) {
        return share != null && (share.getExpireDate() == null
                || share.getExpireDate().isAfter(LocalDateTime.now(TimeUntils.ZONE_ID)));
    }

    public static boolean tokenMatches(ShareDO share, String token) {
        if (!Boolean.TRUE.equals(share.getIsPrivacy())) {
            return true;
        }
        if (CharSequenceUtil.isBlank(token) || CharSequenceUtil.isBlank(share.getId())
                || CharSequenceUtil.isBlank(share.getExtractionCode())) {
            return false;
        }
        var verification = ShortSignedIdUtil.verifyToken(token, share.getExtractionCode());
        return verification.isValid() && share.getId().equals(verification.getKey());
    }

    public boolean permits(FileDocument target, String token, OperationPermission... requiredPermissions) {
        return isActive(share) && root != null && CharSequenceUtil.isNotBlank(share.getFileId())
                && share.getFileId().equals(root.getId())
                && isOwner(share.getUserId(), root.getUserId()) && contains(root, target)
                && (requiredPermissions.length == 0 || (share.getOperationPermissionList() != null
                        && share.getOperationPermissionList().containsAll(Arrays.asList(requiredPermissions))))
                && tokenMatches(share, token);
    }

    public boolean allowsAny(OperationPermission... permissions) {
        return share.getOperationPermissionList() != null
                && Arrays.stream(permissions).anyMatch(share.getOperationPermissionList()::contains);
    }

    public static FileDocument withoutExtractionCode(FileDocument file) {
        if (file.getExtractionCode() == null) {
            return file;
        }
        FileDocument result = new FileDocument();
        BeanUtils.copyProperties(file, result, "extractionCode");
        return result;
    }

    public static boolean contains(FileDocument root, FileDocument target) {
        if (root == null || target == null || CharSequenceUtil.isBlank(root.getUserId())
                || !root.getUserId().equals(target.getUserId()) || root.getMountFileId() != null
                || target.getMountFileId() != null || CharSequenceUtil.isBlank(target.getId())) {
            return false;
        }
        try {
            Path rootPath = UploadPaths.documentFolder(root);
            Path targetPath = UploadPaths.documentFolder(target);
            if (rootPath.equals(targetPath)) {
                return target.getId().equals(root.getId());
            }
            return Boolean.TRUE.equals(root.getIsFolder()) && targetPath.startsWith(rootPath);
        } catch (CommonException | IllegalArgumentException e) {
            return false;
        }
    }
}
