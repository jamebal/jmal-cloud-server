package com.jmal.clouddisk.service.impl;

import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.model.ShareDO;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IShareService;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.util.ShortSignedIdUtil;
import com.jmal.clouddisk.util.TimeUntils;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class VideoAccessService {

    private static final Pattern CACHE_COMPONENT = Pattern.compile("[A-Za-z0-9_.-]+");

    private final CommonFileService files;
    private final IFileDAO fileDAO;
    private final IUserService users;
    private final IShareService shares;
    private final UserLoginHolder login;

    public AuthorizedVideo requirePrivateAccess(String username, String fileId, HttpServletRequest request) {
        String callerId = login.getUserId();
        if (blank(callerId)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        FileDocument file = requireVideo(fileId);
        if (!callerId.equals(file.getUserId()) && !Boolean.TRUE.equals(file.getIsPublic())
                && !canReadThroughMount(callerId, file, request)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return toAuthorizedVideo(username, file);
    }

    public AuthorizedVideo requireShareAccess(String shareId, String token, String username, String fileId) {
        LocalDateTime now = LocalDateTime.now(TimeUntils.ZONE_ID);
        ShareDO share = shares.getShare(shareId);
        if (!isActive(share, now) || !hasValidToken(share, token)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        FileDocument file = requireVideo(fileId);
        if (!covers(share, file, now)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return toAuthorizedVideo(username, file);
    }

    private FileDocument requireVideo(String id) {
        if (!cacheComponent(id)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        FileDocument file = files.getFileDocumentById(id, true);
        if (file == null || !id.equals(file.getId()) || blank(file.getUserId())
                || file.getMountFileId() != null || Boolean.TRUE.equals(file.getIsFolder())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return file;
    }

    private AuthorizedVideo toAuthorizedVideo(String username, FileDocument file) {
        String owner = users.getUserNameById(file.getUserId());
        if (!cacheComponent(owner) || !owner.equals(username)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return new AuthorizedVideo(owner, file.getId());
    }

    private boolean canReadThroughMount(String callerId, FileDocument file, HttpServletRequest request) {
        String token = request.getHeader(Constants.SHARE_TOKEN);
        if (blank(token)) {
            token = request.getParameter(Constants.SHARE_TOKEN);
        }
        LocalDateTime now = LocalDateTime.now(TimeUntils.ZONE_ID);
        for (var mount : fileDAO.findMountFileBaseDTOByUserId(callerId)) {
            if (!blank(mount.getId()) && file.getUserId().equals(mount.getUserId()) && Boolean.TRUE.equals(mount.getIsFolder())
                    && isWithin(mount.getPath(), mount.getName(), file.getPath())) {
                ShareDO share = shares.getShareByFileId(mount.getId());
                // A private mount record alone is not proof the caller supplied the extraction code.
                if (isActive(share, now) && mount.getId().equals(share.getFileId())
                        && hasValidToken(share, token) && covers(share, file, now)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean covers(ShareDO share, FileDocument file, LocalDateTime now) {
        String ownerId = file.getUserId();
        if (!ownerId.equals(share.getUserId())) {
            return false;
        }
        FileDocument root = file.getId().equals(share.getFileId()) ? file : shareRoot(share);
        if (root == null || (root != file && !contains(share, root, file))) {
            return false;
        }
        // A child share cannot outlive, escape or weaken the share it inherits from.
        Set<String> visited = new HashSet<>();
        visited.add(share.getId());
        while (!blank(share.getFatherShareId())) {
            String parentId = share.getFatherShareId();
            if (!visited.add(parentId)) {
                return false;
            }
            ShareDO parent = shares.getShare(parentId);
            if (!isActive(parent, now) || !parentId.equals(parent.getId()) || !ownerId.equals(parent.getUserId())
                    || (Boolean.TRUE.equals(parent.getIsPrivacy()) && (!Boolean.TRUE.equals(share.getIsPrivacy())
                    || blank(parent.getExtractionCode()) || !parent.getExtractionCode().equals(share.getExtractionCode())))) {
                return false;
            }
            FileDocument parentRoot = shareRoot(parent);
            if (parentRoot == null || !contains(parent, parentRoot, root)) {
                return false;
            }
            share = parent;
            root = parentRoot;
        }
        return true;
    }

    private FileDocument shareRoot(ShareDO share) {
        FileDocument root = files.getFileDocumentById(share.getFileId(), true);
        return root != null && share.getFileId().equals(root.getId()) && share.getUserId().equals(root.getUserId())
                && root.getMountFileId() == null ? root : null;
    }

    private static boolean isActive(ShareDO share, LocalDateTime now) {
        return share != null && !blank(share.getId()) && !blank(share.getUserId()) && !blank(share.getFileId())
                && (share.getExpireDate() == null || share.getExpireDate().isAfter(now));
    }

    private static boolean hasValidToken(ShareDO share, String token) {
        if (!Boolean.TRUE.equals(share.getIsPrivacy())) {
            return true;
        }
        if (blank(share.getExtractionCode()) || !ShortSignedIdUtil.isValidTokenFormat(token)) {
            return false;
        }
        // Use the share token verifier without the implicit mount fallback in validShareCode.
        var verified = ShortSignedIdUtil.verifyToken(token, share.getExtractionCode());
        return verified.isValid() && share.getId().equals(verified.getKey());
    }

    private static boolean contains(ShareDO share, FileDocument folder, FileDocument child) {
        return Boolean.TRUE.equals(share.getIsFolder()) && Boolean.TRUE.equals(folder.getIsFolder())
                && !folder.getId().equals(child.getId()) && isWithin(folder.getPath(), folder.getName(), child.getPath());
    }

    private static boolean isWithin(String folderPath, String folderName, String childPath) {
        return storedDirectory(folderPath) && storedDirectory(childPath) && !blank(folderName)
                && !".".equals(folderName) && !"..".equals(folderName) && folderName.indexOf('/') < 0
                && folderName.indexOf('\\') < 0 && folderName.indexOf('\0') < 0
                && childPath.startsWith(folderPath + folderName + "/");
    }

    private static boolean storedDirectory(String path) {
        return path != null && path.startsWith("/") && path.endsWith("/") && !path.contains("//")
                && !path.contains("/./") && !path.contains("/../") && path.indexOf('\\') < 0 && path.indexOf('\0') < 0;
    }

    private static boolean cacheComponent(String value) {
        return value != null && CACHE_COMPONENT.matcher(value).matches() && !".".equals(value) && !"..".equals(value);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    public record AuthorizedVideo(String username, String fileId) {
    }
}
