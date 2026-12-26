package com.jmal.clouddisk.webdav.resource;

import cn.hutool.core.io.IoUtil;
import com.jmal.clouddisk.oss.FileInfo;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.OssConfigService;
import com.jmal.clouddisk.util.CaffeineUtil;
import org.apache.catalina.WebResource;
import org.apache.catalina.WebResourceRoot;
import org.apache.catalina.util.ResourceSet;
import org.apache.catalina.webresources.AbstractFileResourceSet;
import org.apache.catalina.webresources.EmptyResource;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;

/**
 * @author jmal
 * @Description FileResourceSet
 * @date 2023/3/27 11:47
 */
public class FileResourceSet extends AbstractFileResourceSet {


    public FileResourceSet(WebResourceRoot root, String base) {
        super("/");
        setRoot(root);
        setWebAppMount("/");
        setBase(base);
    }


    /** Lookup an OSS mount for an already-decoded resource path, without URL decoding it again. */
    public static String getOssMount(Path path) {
        if (path.getNameCount() < 2) {
            return null;
        }
        String prefix = "/" + path.getName(0) + "/" + path.getName(1);
        return CaffeineUtil.getOssDiameterPrefixCache(prefix) == null ? null : prefix;
    }

    public static boolean isChildName(String name) {
        return name != null && !name.isEmpty() && name.indexOf('/') < 0 && name.indexOf('\\') < 0 &&
                !name.equals(".") && !name.equals("..");
    }

    public boolean shouldSkipCache(String path) {
        Path resourcePath = Paths.get(path);
        if (getOssMount(resourcePath) != null) {
            // OSS labels and response bytes must be checked against fresh object metadata.
            return resourcePath.getNameCount() > 2 && !OssFileResource.convertsProperties(path);
        }
        if (!LocalFileResource.supportsCompatibilityETag(path)) {
            return false;
        }
        // Keep the current local metadata and the resource used to serve bytes out of Tomcat's cache.
        File local = file(path, true);
        return local != null && local.isFile() && local.length() < LocalFileResource.COMPATIBILITY_ETAG_SIZE_LIMIT;
    }

    @Override
    public WebResource getResource(String path) {
        checkPath(path);
        WebResourceRoot root = getRoot();
        File f;
        Path prePath = Paths.get(path);
        String ossPath = getOssMount(prePath);
        if (ossPath != null && prePath.getNameCount() > 2) {
            IOssService service = OssConfigService.getOssStorageService(ossPath);
            String objectName = path.substring(ossPath.length() + 1);
            FileInfo fileInfo = service.getFileInfo(objectName);
            if (fileInfo == null) {
                return new EmptyResource(root, path);
            }
            // BaseOssService can serve this path while a WebDAV upload is waiting to be sent to OSS.
            Path stagingPath = objectName.equals(fileInfo.getKey())
                    ? Paths.get(getBase(), ossPath, objectName) : null;
            return new OssFileResource(root, path, fileInfo, isReadOnly(), getManifest(), service, stagingPath);
        } else {
            f = file(path, false);
        }
        if (f == null) {
            return new EmptyResource(root, path);
        }
        if (!f.exists()) {
            return new EmptyResource(root, path, f);
        }
        if (f.isDirectory() && path.charAt(path.length() - 1) != '/') {
            path = path + '/';
        }
        return new LocalFileResource(root, path, f, isReadOnly(), getManifest());
    }

    @Override
    public String[] list(String path) {
        checkPath(path);

        File f;
        String ossPath = getOssMount(Paths.get(path));
        if (ossPath != null) {
            String name = OssConfigService.getObjectName(path, ossPath);
            // DefaultServlet also consumes these names (and does not treat them as untrusted paths).
            return Arrays.stream(OssConfigService.getOssStorageService(ossPath).list(name))
                    .filter(FileResourceSet::isChildName).toArray(String[]::new);
        } else {
            f = file(path, true);
        }

        if (f == null) {
            return EMPTY_STRING_ARRAY;
        }
        String[] result = f.list();
        return Objects.requireNonNullElse(result, EMPTY_STRING_ARRAY);
    }

    @Override
    public Set<String> listWebAppPaths(String path) {
        return new ResourceSet<>();
    }

    @Override
    public boolean mkdir(String path) {
        checkPath(path);
        if (isReadOnly()) {
            return false;
        }

        File f;
        String ossPath = getOssMount(Paths.get(path));
        if (ossPath != null) {
            String name = OssConfigService.getObjectName(path, ossPath);
            return OssConfigService.getOssStorageService(ossPath).mkdir(name);
        } else {
            f = file(path, false);
        }

        if (f == null) {
            return false;
        }
        return f.mkdir();
    }

    @Override
    public boolean write(String path, InputStream is, boolean overwrite) {
        checkPath(path);

        try {
            if (is == null) {
                throw new NullPointerException(
                        sm.getString("dirResourceSet.writeNpe"));
            }

            if (isReadOnly()) {
                return false;
            }

            if (path.endsWith("/")) {
                return false;
            }

            File dest;
            Path prePath = Paths.get(path);
            String ossPath = getOssMount(prePath);
            if (ossPath != null) {
                if (prePath.getNameCount() > 2) {
                    path = path.substring(ossPath.length() + 1);
                }
                return OssConfigService.getOssStorageService(ossPath).write(is, ossPath, path);
            } else {
                dest = file(path, false);
            }

            if (dest == null) {
                return false;
            }

            if (dest.exists() && !overwrite) {
                return false;
            }

            try {
                if (overwrite) {
                    Files.copy(is, dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.copy(is, dest.toPath());
                }
            } catch (IOException ioe) {
                return false;
            }
        } finally {
            IoUtil.close(is);
        }

        return true;
    }

    @Override
    protected void checkType(File file) {
        if (!file.isDirectory()) {
            throw new IllegalArgumentException(sm.getString("dirResourceSet.notDirectory",
                    getBase(), File.separator, getInternalPath()));
        }
    }

}
