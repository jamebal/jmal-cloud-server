package com.jmal.clouddisk.service;

import cn.hutool.core.text.CharSequenceUtil;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.util.UploadPaths;

import java.nio.file.Path;

public record ShareAccess(ShareDO share, FileDocument root) {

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
