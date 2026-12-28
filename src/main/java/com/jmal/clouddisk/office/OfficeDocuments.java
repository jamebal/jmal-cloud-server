package com.jmal.clouddisk.office;

import cn.hutool.crypto.SecureUtil;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.OperationPermission;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.office.callbacks.CallbackHandler;
import com.jmal.clouddisk.office.callbacks.Status;
import com.jmal.clouddisk.office.callbacks.implementations.SaveCallback;
import com.jmal.clouddisk.office.model.OfficeConfigDTO;
import com.jmal.clouddisk.office.model.Track;
import com.jmal.clouddisk.service.Constants;
import com.jmal.clouddisk.service.IUserService;
import com.jmal.clouddisk.service.ShareAccess;
import com.jmal.clouddisk.service.impl.CommonFileService;
import com.jmal.clouddisk.service.impl.ShareServiceImpl;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import com.jmal.clouddisk.util.FileNameUtils;
import com.jmal.clouddisk.util.TimeUntils;
import com.jmal.clouddisk.util.UploadPaths;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class OfficeDocuments {

    private static final Duration EDIT_LIFETIME = Duration.ofHours(12);
    private static final List<String> EDITOR_FIELDS = List.of("documentType", "type", "width", "height");
    private static final List<String> CLIENT_FIELDS = List.of("document", "editorConfig", "token", "events");
    private static final List<String> HISTORY_FIELDS = List.of("fileType", "key", "url", "version");

    private final OfficeConfigService configs;
    private final CommonFileService files;
    private final IUserService users;
    private final UserLoginHolder login;
    private final ShareServiceImpl shares;
    private final SaveCallback saves;
    private final CallbackHandler callbacks;
    private final Clock clock;
    private final Cache<String, EditGrant> edits = Caffeine.newBuilder()
            .maximumSize(10_000).expireAfterWrite(EDIT_LIFETIME).build();

    @Autowired
    public OfficeDocuments(OfficeConfigService configs, CommonFileService files, IUserService users,
                           UserLoginHolder login, ShareServiceImpl shares, SaveCallback saves, CallbackHandler callbacks) {
        this(configs, files, users, login, shares, saves, callbacks, Clock.systemUTC());
    }

    OfficeDocuments(OfficeConfigService configs, CommonFileService files, IUserService users,
                    UserLoginHolder login, ShareServiceImpl shares, SaveCallback saves, CallbackHandler callbacks, Clock clock) {
        this.configs = configs;
        this.files = files;
        this.users = users;
        this.login = login;
        this.shares = shares;
        this.saves = saves;
        this.callbacks = callbacks;
        this.clock = clock;
    }

    public record Target(String id, String ownerId, String username, Path relative, LocalDateTime revision, String ossPath) {}

    private static final class EditGrant {
        final String fileId;
        final Target target;
        final String operator;
        final SaveCallback.LocalVersion localVersion;
        final OfficeConfigDTO config;
        final Instant issuedAt;
        final Instant expiresAt;
        volatile boolean saved;

        EditGrant(String fileId, Target target, String operator, SaveCallback.LocalVersion localVersion,
                  OfficeConfigDTO config, Instant issuedAt, Instant expiresAt) {
            this.fileId = fileId;
            this.target = target;
            this.operator = operator;
            this.localVersion = localVersion;
            this.config = config;
            this.issuedAt = issuedAt;
            this.expiresAt = expiresAt;
        }
    }

    String sign(Map<String, Object> input, String shareId, String shareToken) {
        try {
            OfficeConfigDTO settings = configs.getOfficeConfigCache();
            String callbackBase = OfficeUrls.callbackBase(settings.getCallbackServer());
            URI base = OfficeUrls.httpUri(callbackBase);
            Map<String, Object> claims;
            if (input.containsKey("document") || input.containsKey("editorConfig")) {
                claims = editorClaims(input, shareId, shareToken, settings, callbackBase, base);
            } else if (shareId == null && HISTORY_FIELDS.containsAll(input.keySet())
                    && input.containsKey("version") && input.get("fileType") instanceof String) {
                checkKey(input.get("key"));
                URI history = applicationUrl(input.get("url"), base);
                if (!history.getPath().equals(base.getPath() + "/history/preview/file")) {
                    throw invalidConfig();
                }
                claims = input;
            } else {
                throw invalidConfig();
            }
            return OfficeConfigService.createOfficeToken(claims, settings.getSecret());
        } catch (IllegalArgumentException e) {
            throw new CommonException(ExceptionType.PARAMETERS_VALUE.getCode(), "无效的 OnlyOffice 配置");
        }
    }

    private Map<String, Object> editorClaims(Map<String, Object> input, String shareId, String shareToken,
                                             OfficeConfigDTO settings, String callbackBase, URI base) {
        if (input.keySet().stream().anyMatch(field -> !EDITOR_FIELDS.contains(field) && !CLIENT_FIELDS.contains(field))) {
            throw invalidConfig();
        }
        Map<String, Object> document = configObject(input.get("document"));
        Map<String, Object> editor = configObject(input.get("editorConfig"));
        String key = checkKey(document.get("key"));
        URI source = applicationUrl(document.get("url"), base);
        boolean editable = false;
        String prefix = base.getPath();
        if (shareId != null) {
            if (!source.getPath().startsWith(prefix + "/public/s/preview/")
                    || !shareId.equals(OfficeUrls.query(source).get("shareId"))) {
                throw invalidConfig();
            }
        } else if (!source.getPath().startsWith(prefix + "/file/") && !source.getPath().startsWith(prefix + "/pre-file/")) {
            throw invalidConfig();
        } else if ("edit".equals(editor.get("mode")) && editor.get("callbackUrl") != null
                && !Boolean.FALSE.equals(configObject(document.getOrDefault("permissions", Map.of())).get("edit"))) {
            URI callback = applicationUrl(editor.get("callbackUrl"), base);
            if (!callback.getPath().equals(prefix + "/office/track")) {
                throw invalidConfig();
            }
            editable = grantEdit(settings, callbackBase, key, source, callback, shareToken);
        }
        if (!editable) {
            editor.put("mode", "view");
            editor.remove("callbackUrl");
            Map<String, Object> permissions = configObject(document.getOrDefault("permissions", Map.of()));
            permissions.put("edit", false);
            document.put("permissions", permissions);
        }

        Map<String, Object> claims = new LinkedHashMap<>();
        for (String field : EDITOR_FIELDS) {
            if (input.containsKey(field)) {
                claims.put(field, input.get(field));
            }
        }
        claims.put("document", document);
        claims.put("editorConfig", editor);
        return claims;
    }

    private boolean grantEdit(OfficeConfigDTO settings, String callbackBase, String key, URI source,
                              URI callback, String shareToken) {
        Map<String, String> query = OfficeUrls.query(callback);
        String fileId = query.get(Constants.FILE_ID);
        String operator = login.getUsername();
        String actorId = login.getUserId();
        List<String> authorities = login.getAuthorities();
        if (blank(settings.getSecret()) || blank(settings.getDocumentServer()) || blank(fileId) || blank(actorId) || blank(operator)
                || authorities == null || !authorities.contains("cloud:file:update") || !operator.equals(query.get("name"))
                || !(key.matches("[0-9]{1,16}-[a-f0-9]{32}") && (key.endsWith("-" + SecureUtil.md5(fileId + callbackBase))
                        || key.endsWith("-" + SecureUtil.md5(fileId))))) {
            return false;
        }

        FileDocument file = resolveDocument(fileId, actorId);
        if (file == null) {
            return false;
        }
        Target target = target(file);
        String prefix = OfficeUrls.httpUri(callbackBase).getPath();
        String expectedFile = prefix + "/file/" + target.username() + "/" + target.relative().toString().replace('\\', '/');
        String expectedPreview = prefix + "/pre-file/" + fileId + "/" + target.relative().getFileName();
        if (!source.getPath().equals(expectedFile) && !source.getPath().equals(expectedPreview)) {
            return false;
        }

        Instant now = clock.instant();
        Instant expires = now.plus(EDIT_LIFETIME);
        if (!actorId.equals(file.getUserId())) {
            try {
                ShareAccess access = shares.authorizeShare(shareToken, file.getShareId());
                List<OperationPermission> permissions = access.share().getOperationPermissionList();
                if (permissions == null || !permissions.contains(OperationPermission.PUT) || !ShareAccess.contains(access.root(), file)) {
                    return false;
                }
                if (access.share().getExpireDate() != null) {
                    Instant shareExpires = access.share().getExpireDate().atZone(TimeUntils.ZONE_ID).toInstant();
                    if (shareExpires.isBefore(expires)) {
                        expires = shareExpires;
                    }
                }
            } catch (CommonException e) {
                return false;
            }
        }
        SaveCallback.LocalVersion localVersion;
        try {
            localVersion = target.ossPath() == null ? saves.localVersion(target) : null;
        } catch (IOException e) {
            return false;
        }
        EditGrant grant = new EditGrant(fileId, target, operator, localVersion, settings, now, expires);
        EditGrant bound = edits.asMap().compute(key, (ignored, existing) -> {
            if (existing == null || existing.config != settings) {
                return grant;
            }
            return existing;
        });
        return bound.fileId.equals(fileId) && bound.target.equals(target) && Objects.equals(bound.localVersion, localVersion)
                && now.isBefore(bound.expiresAt) && !bound.saved;
    }

    int track(String fileId, String bodyToken, String authorization) {
        try {
            OfficeConfigDTO settings = configs.getOfficeConfigCache();
            String token = authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)
                    ? authorization.substring(7).trim() : bodyToken;
            Instant now = clock.instant();
            OfficeCallbackToken.Claims claims = OfficeCallbackToken.verify(token, settings.getSecret(), now);
            Track track = new Track();
            track.setKey(claims.key());
            track.setStatus(claims.status());
            track.setUrl(claims.url());
            if (claims.status() != Status.SAVE.getCode() && claims.status() != Status.MUST_FORCE_SAVE.getCode()) {
                return callbacks.handle(track);
            }
            URI download = OfficeUrls.httpUri(claims.url());
            if (!OfficeUrls.sameOrigin(OfficeUrls.httpUri(settings.getDocumentServer()), download)) {
                return 1;
            }
            EditGrant grant = edits.getIfPresent(claims.key());
            if (grant == null || grant.config != settings || !grant.fileId.equals(fileId) || !now.isBefore(grant.expiresAt)
                    || (claims.issuedAt() != null && claims.issuedAt().compareTo(BigDecimal.valueOf(grant.issuedAt.getEpochSecond())) < 0)) {
                return 1;
            }
            synchronized (grant) {
                if (grant.saved) {
                    return 0;
                }
                FileDocument current = files.getById(grant.target.id());
                if (current == null || !grant.target.equals(target(current))
                        || !clock.instant().isBefore(grant.expiresAt) || configs.getOfficeConfigCache() != settings) {
                    return 1;
                }
                if (claims.status() == Status.MUST_FORCE_SAVE.getCode()) {
                    return callbacks.handle(track);
                }
                int result = saves.save(grant.target, grant.operator, grant.localVersion, download);
                grant.saved = result == 0;
                return result;
            }
        } catch (CommonException | IllegalArgumentException | IOException | GeneralSecurityException e) {
            return 1;
        }
    }

    private FileDocument resolveDocument(String fileId, String actorId) {
        FileDocument file = files.getById(fileId);
        if (file != null && file.getMountFileId() != null && actorId.equals(file.getUserId())) {
            file = files.getById(file.getMountFileId());
        }
        if (file == null || file.getMountFileId() != null || Boolean.TRUE.equals(file.getIsFolder())) {
            return null;
        }
        return file;
    }

    private Target target(FileDocument file) {
        if (file.getMountFileId() != null || Boolean.TRUE.equals(file.getIsFolder()) || blank(file.getUserId())) {
            throw invalidConfig();
        }
        String username = UploadPaths.segment(users.getUserNameById(file.getUserId()));
        Path relative = UploadPaths.documentFolder(file);
        return new Target(file.getId(), file.getUserId(), username, relative, file.getUpdateDate(),
                UploadPaths.ossPath(UploadPaths.userPath(username, relative)));
    }

    private static URI applicationUrl(Object url, URI base) {
        if (!(url instanceof String text)) {
            throw invalidConfig();
        }
        URI uri = OfficeUrls.httpUri(text);
        if (!OfficeUrls.sameOrigin(uri, base) || !Objects.equals(uri.normalize().getRawPath(), uri.getRawPath())) {
            throw invalidConfig();
        }
        FileNameUtils.checkPath(uri.getPath());
        return uri;
    }

    private static Map<String, Object> configObject(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            throw invalidConfig();
        }
        Map<String, Object> result = new HashMap<>();
        map.forEach((key, child) -> {
            if (!(key instanceof String name)) {
                throw invalidConfig();
            }
            result.put(name, child);
        });
        return result;
    }

    private static String checkKey(Object key) {
        if (!(key instanceof String text) || !text.matches("[A-Za-z0-9_.=-]{1,128}")) {
            throw invalidConfig();
        }
        return text;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static IllegalArgumentException invalidConfig() {
        return new IllegalArgumentException("Invalid OnlyOffice configuration");
    }
}
