package com.jmal.clouddisk.webdav.resource;

import com.jmal.clouddisk.oss.AbstractOssObject;
import com.jmal.clouddisk.oss.FileInfo;
import com.jmal.clouddisk.oss.IOssService;
import com.jmal.clouddisk.oss.OssInputStream;
import org.apache.catalina.WebResourceRoot;
import org.apache.catalina.webresources.AbstractResource;
import org.apache.juli.logging.Log;
import org.apache.juli.logging.LogFactory;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.cert.Certificate;
import java.util.Locale;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CheckedInputStream;

public class OssFileResource extends AbstractResource {

    private static final Log log = LogFactory.getLog(OssFileResource.class);
    private static final Pattern DIGEST_TAG = Pattern.compile("(\"?)([0-9a-fA-F]{32})\\1");

    private static final boolean PROPERTIES_NEED_CONVERT;
    static {
        boolean isEBCDIC = false;
        try {
            String encoding = System.getProperty("file.encoding");
            if (encoding.contains("EBCDIC")) {
                isEBCDIC = true;
            }
        } catch (SecurityException e) {
            // Ignore
        }
        PROPERTIES_NEED_CONVERT = isEBCDIC;
    }


    private final FileInfo resource;
    private final String name;
    private final boolean readOnly;
    private final Manifest manifest;
    private final boolean needConvert;

    private final IOssService ossStorageService;
    private final Path stagingPath;
    private boolean digestChecked;
    private String digestETag;

    public OssFileResource(WebResourceRoot root, String webAppPath, FileInfo resource, boolean readOnly,
                           Manifest manifest, IOssService ossStorageService, Path stagingPath) {
        super(root,webAppPath);
        this.ossStorageService = ossStorageService;
        this.resource = resource;
        this.stagingPath = stagingPath;
        if (webAppPath.charAt(webAppPath.length() - 1) == '/') {
            String realName = resource.getName() + '/';
            if (webAppPath.endsWith(realName)) {
                name = resource.getName();
            } else {
                // This is the root directory of a mounted ResourceSet
                // Need to return the mounted name, not the real name
                int endOfName = webAppPath.length() - 1;
                name = webAppPath.substring(
                        webAppPath.lastIndexOf('/', endOfName - 1) + 1,
                        endOfName);
            }
        } else {
            // Must be a file
            name = resource.getName();
        }

        this.readOnly = readOnly;
        this.manifest = manifest;
        this.needConvert = convertsProperties(name);
    }

    public static boolean convertsProperties(String name) {
        return PROPERTIES_NEED_CONVERT && name.endsWith(".properties");
    }

    public String getDigestETag() {
        if (!digestChecked) {
            digestETag = findDigestETag();
            digestChecked = true;
        }
        return digestETag;
    }

    private String findDigestETag() {
        if (needConvert || !isFile() || stagingPath == null || resource.getSize() < 0 || resource.getLastModified() == null) {
            return null;
        }
        String candidate = digestETag(resource.getETag());
        if (candidate == null) {
            return null;
        }
        try {
            if (!Files.notExists(stagingPath, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            // getFileInfo may return cached metadata for an older object or a synthetic upload entry.
            IOssService.ObjectHead current = ossStorageService.headObject(resource.getKey());
            if (current != null && resource.getKey().equals(current.key())
                    && resource.getSize() == current.length()
                    && resource.getLastModified().toInstant().equals(current.lastModified())
                    && candidate.equals(digestETag(current.etag()))
                    && Files.notExists(stagingPath, LinkOption.NOFOLLOW_LINKS)) {
                return candidate;
            }
        } catch (RuntimeException e) {
            log.debug("Could not verify the OSS object ETag", e);
        }
        return null;
    }

    private static String digestETag(String value) {
        if (value == null) {
            return null;
        }
        Matcher matcher = DIGEST_TAG.matcher(value);
        return matcher.matches() ? '"' + matcher.group(2).toLowerCase(Locale.ROOT) + '"' : null;
    }

    public InputStream openStream(AbstractOssObject object) throws FileNotFoundException {
        InputStream stream;
        try {
            stream = object == null ? null : object.getInputStream();
        } catch (FileNotFoundException e) {
            if (digestETag == null) {
                throw e;
            }
            throw new ObjectChangedException(e);
        }
        if (digestETag == null) {
            return stream;
        }
        String value = null;
        if (stream instanceof ResponseInputStream<?> sdkStream && sdkStream.response() instanceof GetObjectResponse get) {
            // The S3 wrapper's FileInfo describes a separate HEAD, so use the actual GET response.
            value = get.eTag();
        } else if (stream != null) {
            FileInfo info = object.getFileInfo();
            if (info != null && resource.getKey().equals(info.getKey())) {
                value = info.getETag();
            }
        }
        if (!digestETag.equals(digestETag(value))) {
            if (stream instanceof ResponseInputStream<?> sdkStream) {
                sdkStream.abort();
            }
            throw new ObjectChangedException();
        }
        return stream;
    }

    public static final class ObjectChangedException extends IllegalStateException {
        private ObjectChangedException() {
            this(null);
        }

        private ObjectChangedException(Throwable cause) {
            super("OSS object changed while serving the WebDAV request", cause);
        }
    }

    @Override
    public long getLastModified() {
        if (resource.getLastModified() != null) {
            return resource.getLastModified().getTime();
        }
        return 0;
    }

    @Override
    public boolean exists() {
        return true;
    }

    @Override
    public boolean isVirtual() {
        return true;
    }

    @Override
    public boolean isDirectory() {
        return resource.getKey().endsWith("/");
    }

    @Override
    public boolean isFile() {
        return !isDirectory();
    }

    @Override
    public boolean delete() {
        if (readOnly) {
            return false;
        }
        return ossStorageService.delete(resource.getKey());
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public long getContentLength() {
        return getContentLengthInternal(needConvert);
    }

    private long getContentLengthInternal(boolean convert) {
        if (convert) {
            byte[] content = getContent();
            if (content == null) {
                return -1;
            } else {
                return content.length;
            }
        }

        if (isDirectory()) {
            return -1;
        }
        return resource.getSize();
    }

    @Override
    public String getCanonicalPath() {
        return null;
    }

    @Override
    public boolean canRead() {
        return true;
    }

    @Override
    protected InputStream doGetInputStream() {
        if (needConvert) {
            byte[] content = getContent();
            if (content == null) {
                return null;
            } else {
                return new ByteArrayInputStream(content);
            }
        }
        AbstractOssObject object = this.ossStorageService.getObjectCache(resource.getKey());
        InputStream inputStream;
        try {
            inputStream = openStream(object);
        } catch (ObjectChangedException e) {
            if (object != null) {
                try {
                    object.closeObject();
                } catch (IOException closeError) {
                    e.addSuppressed(closeError);
                }
            }
            throw e;
        } catch (FileNotFoundException e) {
            return null;
        }
        OssInputStream ossInputStream;
        if (inputStream instanceof CheckedInputStream checkedInputStream) {
            ossInputStream = new OssInputStream(inputStream, checkedInputStream.getChecksum());
            ossInputStream.setAbstractOssObject(object);
        } else {
            return inputStream;
        }
        return ossInputStream;
    }

    @Override
    public final byte[] getContent() {
        // Use internal version to avoid loop when needConvert is true
        long len = getContentLengthInternal(false);

        if (len > Integer.MAX_VALUE) {
            // Can't create an array that big
            throw new ArrayIndexOutOfBoundsException(sm.getString(
                    "abstractResource.getContentTooLarge", getWebappPath(),
                    Long.valueOf(len)));
        }

        if (len < 0) {
            // Content is not applicable here (e.g. is a directory)
            return null;
        }

        int size = (int) len;
        byte[] result = new byte[size];

        int pos = 0;
        try (AbstractOssObject object = this.ossStorageService.getObjectCache(resource.getKey())) {
            if (object == null) {
                return null;
            }
            InputStream is = object.getInputStream();
            while (pos < size) {
                int n = is.read(result, pos, size - pos);
                if (n < 0) {
                    break;
                }
                pos += n;
            }
        } catch (IOException ioe) {
            if (getLog().isDebugEnabled()) {
                getLog().debug(sm.getString("abstractResource.getContentFail",
                        getWebappPath()), ioe);
            }

        }

        if (needConvert) {
            // Workaround for certain files on platforms that use
            // EBCDIC encoding, when they are read through FileInputStream.
            // See commit message of rev.303915 for original details
            // https://svn.apache.org/viewvc?view=revision&revision=303915
            String str = new String(result);
            try {
                result = str.getBytes(StandardCharsets.UTF_8);
            } catch (Exception e) {
                result = null;
            }
        }
        return result;
    }


    @Override
    public long getCreation() {
        return getLastModified();
    }

    @Override
    public URL getURL() {
        try {
            return URI.create(resource.getKey()).toURL();
        } catch (MalformedURLException e) {
            if (log.isDebugEnabled()) {
                log.debug(sm.getString("fileResource.getUrlFail", resource.getKey()), e);
            }
            return null;
        }
    }

    @Override
    public URL getCodeBase() {
        if (getWebappPath().startsWith("/WEB-INF/classes/") && name.endsWith(".class")) {
            return getWebResourceRoot().getResource("/WEB-INF/classes/").getURL();
        } else {
            return getURL();
        }
    }

    @Override
    public Certificate[] getCertificates() {
        return null;
    }

    @Override
    public Manifest getManifest() {
        return manifest;
    }

    @Override
    protected Log getLog() {
        return log;
    }

    public FileInfo getFileInfo() {
        return resource;
    }
}
