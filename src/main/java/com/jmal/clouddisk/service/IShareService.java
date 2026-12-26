package com.jmal.clouddisk.service;

import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.SharerDTO;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import com.jmal.clouddisk.util.ResponseResult;

import java.util.List;
import java.util.Map;

/**
 * @Description IShareService
 * @Author jmal
 * @Date 2020-03-17 16:21
 */
public interface IShareService {

    /**
     * 生成分享链接
     * @param share ShareDO
     * @return ResponseResult
     */
    ResponseResult<Object> generateLink(ShareDO share);

    /**
     * 访问分享链接
     * @param access 已授权的分享
     * @param pageIndex pageIndex
     * @param pageSize pageSize
     * @param showFolderSize 是否显示文件夹大小
     * @return 文件列表
     */
    ResponseResult<Object> accessShare(ShareAccess access, Integer pageIndex, Integer pageSize, Boolean showFolderSize);

    /**
     * 获取分享信息
     * @param share 分享链接
     * @return ShareDO
     */
    ShareDO getShare(String share);

    /**
     * 获取分享信息
     * @param fileId 文件id
     * @return ShareDO
     */
    ShareDO getShareByFileId(String fileId);

    /**
     * 打开目录
     * @param access 已授权的分享
     * @param fileId fileId
     * @param pageIndex pageIndex
     * @param pageSize pageSize
     * @param showFolderSize 是否显示文件夹大小
     * @return ResponseResult
     */
    ResponseResult<Object> accessShareOpenDir(ShareAccess access, String fileId, Integer pageIndex, Integer pageSize, Boolean showFolderSize);

    /**
     * 分享列表
     * @param upload UploadApiParamDTO
     * @return ResponseResult
     */
    ResponseResult<Object> shareList(UploadApiParamDTO upload);

    /**
     * 取消分享
     * @param shareIdList shareIdList
     * @return ResponseResult
     */
    ResponseResult<Object> cancelShare(String[] shareIdList);

    /**
     * 删除关联分享
     * @param userList userList
     */
    void deleteAllByUser(List<ConsumerDO> userList);

    /***
     * 获取分享者信息
     * @param shareId shareId
     * @return ResponseResult
     */
    ResponseResult<SharerDTO> getSharer(String shareId);

    /**
     * 验证提取码
     * @param shareId shareId
     * @param shareCode 提取码
     * @return ResponseResult
     */
    ResponseResult<Object> validShareCode(String shareId, String shareCode);

    /**
     * 是否有子分享
     * @param shareIdList shareIdList
     * @return Object
     */
    boolean hasSubShare(List<String> shareIdList);

    /**
     * 文件夹下是否有子分享
     * @param fileId 文件夹id
     * @return Boolean
     */
    boolean folderSubShare(String fileId);

    void validShareCode(String shareToken, ShareDO shareDO);

    void validShare(String shareToken, ShareDO shareDO);

    void validShare(String shareToken, String shareId);

    ShareAccess authorizeShare(String shareToken, String shareId);

    FileDocument requireSharedFile(ShareAccess access, String fileId);

    /**
     * 挂载文件
     * @param upload UploadApiParamDTO
     */
    void mountFile(UploadApiParamDTO upload, String shareToken);

    /**
     * 生成分享token
     * @param fileId fileId
     * @return ResponseResult
     */
    ResponseResult<Object> generateShareToken(String fileId);

    /**
     * 获取挂载文件信息
     * @param fileId fileId
     * @return ResponseResult
     */
    Map<String, String> getMountFileInfo(String fileId, String shareToken);

    /**
     * 获取挂载文件夹id
     * @param path 需要查询的路径
     * @param otherFileId 其他文件id(用于查询基础分享文件夹)
     * @return 文件夹id
     */
    String getMountFolderId(String path, String otherFileId, String shareToken);

    /**
     * 判断是否是挂载文件
     * @param mountFileId fileId
     * @param userId userId
     */
    boolean existsMountFile(String mountFileId, String userId);

}
