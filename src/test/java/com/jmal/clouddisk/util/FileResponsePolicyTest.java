package com.jmal.clouddisk.util;

import com.jmal.clouddisk.service.impl.CommonFileService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class FileResponsePolicyTest {
    private static final String TEXT = MediaType.TEXT_PLAIN_VALUE;
    private static final String OCTET_STREAM = MediaType.APPLICATION_OCTET_STREAM_VALUE;
    private static final String DIFF = "--- a/file.txt\n+++ b/file.txt\n@@ -1 +1 @@\n-old\n+new\n";
    private static final String MARKDOWN = "# Example\n\nA note.\n";
    private static final String RULES = "DOMAIN-SUFFIX,example.org,DIRECT\n";
    private static final String YAML = "name: sample\nenabled: true\n";

    @TempDir Path tempDir;

    @Test
    void explicitTextRequiresAnAllowlistedTextMapping() {
        assertTrue(FileResponsePolicy.isExplicitText("proxy.SgMoDuLe"));
        assertTrue(FileResponsePolicy.isExplicitText("captions.vtt"));
        assertFalse(FileResponsePolicy.isExplicitText("index.html"));
        assertFalse(FileResponsePolicy.isExplicitText("image.png"));
        assertFalse(FileResponsePolicy.isExplicitText("README"));
        assertFalse(FileResponsePolicy.isExplicitText(null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("textFixtures")
    void textFilesStayInlineWithLocalUploadMetadata(TextFixture fixture) throws IOException {
        String name = fixture.name();
        assertInlineText(FileResponsePolicy.stored(name, false));
        assertInlineText(FileResponsePolicy.stored(name, false, null, " ", OCTET_STREAM));
        assertInlineText(FileResponsePolicy.stored(name, false, "text/plan;charset=utf-8"));

        var file = Files.writeString(tempDir.resolve(name), fixture.content()).toFile();
        String suffix = FileResponsePolicy.extension(name);
        String extensionType = FileContentTypeUtils.getContentType(suffix);
        String fileType = FileContentTypeUtils.getContentType(file, suffix);
        assertEquals(fixture.extensionType(), extensionType, "静态后缀映射");
        assertEquals(fixture.fileType(), fileType, "文件类型检测（静态映射优先，无匹配时使用 Tika）");
        String persistedType = CommonFileService.getContentType(file, fileType);
        assertInlineText(FileResponsePolicy.stored(name, false, extensionType));
        assertInlineText(FileResponsePolicy.stored(name, false, fileType));
        assertInlineText(FileResponsePolicy.stored(name, false, extensionType, fileType + ";charset=utf-8", persistedType));

        var download = FileResponsePolicy.stored(name, true, persistedType);
        assertEquals(MediaType.TEXT_PLAIN, download.type());
        assertFalse(download.forcedDownload());
        assertAttachmentName(name, download.headers());
        assertProtected(download.headers());
    }

    static Stream<TextFixture> textFixtures() {
        return Stream.of(
                mapped("notes.txt", "plain text\n", TEXT),
                mapped("system.log", "INFO startup complete\n", "text/x-log"),
                mapped("table.csv", "name,value\nitem,42\n", "text/csv"),
                mapped("readme.md", MARKDOWN, "text/markdown"),
                detected("readme.markdown", MARKDOWN, "text/x-web-markdown"),
                detected("proxy.list", "DOMAIN-SUFFIX,example.org\n", TEXT),
                detected("proxy.conf", "[General]\nloglevel = notify\n", "text/x-config"),
                detected("example.sgmodule", "#!name=Example\n[Rule]\n" + RULES, TEXT),
                detected("example.sgplugin", "#!name=Example\n[Rule]\n" + RULES, TEXT),
                detected("example.plugin", "#!name=Example\n[Rule]\n" + RULES, TEXT),
                detected("example.rules", RULES, TEXT),
                detected("example.rule", RULES, TEXT),
                detected("settings.ini", "[core]\nenabled=true\n", "text/x-ini"),
                detected("settings.YAML", YAML, "text/x-yaml"),
                detected("settings.yml", YAML, "text/x-yaml"),
                mapped("data.json", "{\"enabled\":true}\n", "application/json"),
                detected("settings.toml", "[core]\nenabled = true\n", TEXT),
                detected("proxy.pac", "function FindProxyForURL(url, host) { return 'DIRECT'; }\n", TEXT),
                detected("sample.mobileconfig", """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                        <plist version="1.0"><dict><key>PayloadType</key><string>Configuration</string></dict></plist>
                        """, "application/x-plist"),
                detected("client.ovpn", "client\ndev tun\nproto udp\nremote example.org 1194\n", TEXT),
                detected("app.properties", "app.enabled=true\n", "text/x-java-properties"),
                detected("app.config", "enabled=true\n", "text/x-config"),
                detected("app.cfg", "enabled=true\n", "text/x-config"),
                detected(".env", "APP_MODE=development\n", TEXT),
                mapped("script.sh", "#!/bin/sh\necho ok\n", "application/x-shellscript"),
                detected("script.bash", "#!/bin/bash\necho ok\n", "application/x-sh"),
                detected("script.zsh", "#!/bin/zsh\necho ok\n", "application/x-sh"),
                mapped("script.py", "def greet():\n    return 'ok'\n", "text/x-python"),
                mapped("Example.java", "public class Example {}\n", "text/x-java"),
                detected("main.go", "package main\n\nfunc main() {}\n", "text/x-go"),
                detected("main.rs", "fn main() { println!(\"ok\"); }\n", "application/rls-services+xml"),
                mapped("script.js", "const ready = true;\n", "application/javascript"),
                mapped("script.ts", "const ready: boolean = true;\n", "application/x-linguist"),
                mapped("query.sql", "SELECT 1;\n", "text/x-sql"),
                mapped("data.XML", "<?xml version=\"1.0\"?><example>ok</example>\n", "application/xml"),
                mapped("change.diff", DIFF, "text/x-patch"),
                mapped("change.patch", DIFF, "text/x-patch"),
                detected(".dockerfile", "FROM scratch\nCOPY app /app\nENTRYPOINT [\"/app\"]\n", TEXT),
                detected("example.service", "[Service]\nExecStart=/usr/bin/true\n", TEXT),
                detected("example.timer", "[Timer]\nOnCalendar=daily\n", TEXT),
                mapped("table.tsv", "name\tvalue\nitem\t42\n", "text/tab-separated-values"),
                detected("readme.rst", "Example\n=======\n\nA note.\n", "text/x-rst"),
                detected("readme.adoc", "= Example\n\nA note.\n", "text/x-asciidoc"),
                mapped("captions.srt", "1\n00:00:00,000 --> 00:00:01,000\nExample\n", "application/x-subrip"),
                mapped("captions.ass", "[Script Info]\nScriptType: v4.00+\n[Events]\n", "text/x-ssa"),
                mapped("captions.ssa", "[Script Info]\nScriptType: v4.00\n[Events]\n", "text/x-ssa"),
                mapped("playlist.m3u", "#EXTM3U\n#EXTINF:60,Example\ntrack.mp3\n", "audio/x-mpegurl"),
                mapped("playlist.m3u8", "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:6,\nsegment.ts\n#EXT-X-ENDLIST\n", "audio/x-mpegurl"),
                detected("dotnet.config", "<?xml version=\"1.0\"?><configuration><appSettings/></configuration>\n", "application/xml"));
    }

    @ParameterizedTest
    @CsvSource({"readme.md,text/x-web-markdown", "readme.markdown,text/markdown", "settings.YAML,application/yaml",
            "settings.yml,text/yaml", "settings.yml,application/x-yaml", "settings.toml,application/toml",
            "proxy.pac,application/x-ns-proxy-autoconfig", "client.ovpn,application/x-openvpn-profile",
            "sample.mobileconfig,application/xml", "sample.mobileconfig,text/xml", "sample.mobileconfig,application/x-plist",
            "run.sh,application/x-sh", "run.bash,text/x-shellscript", "Example.java,text/x-java-source",
            "run.JS,TeXT/JavaScript", "project.ts,text/typescript", "query.sql,application/sql", "report.XML,text/xml",
            "change.patch,text/x-diff", "playlist.m3u,audio/mpegurl", "playlist.M3U8,application/vnd.apple.mpegurl",
            "run.sh,text/x-sh", "run.bash,text/x-sh", "run.zsh,text/x-sh",
            "readme.md,text/x-markdown", "readme.markdown,text/x-markdown", "settings.toml,text/toml",
            "proxy.pac,application/javascript", "proxy.pac,text/javascript", "run.py,text/x-script.python",
            "main.rs,text/rust", "project.ts,application/typescript", "query.sql,text/sql", "query.sql,application/x-sql",
            "readme.adoc,text/asciidoc", "captions.srt,text/x-subrip", "captions.ass,text/x-ass"})
    void matchingOssMimeIsOnlyUsedForValidation(String name, String mime) {
        assertInlineText(FileResponsePolicy.stored(name, false, "text/plan;charset=utf-8", mime + ";charset=UTF-8"));
    }

    @ParameterizedTest
    @CsvSource({"notes.txt,application/xml", "notes.txt,application/javascript", "notes.txt,TeXT/HTML; charset=utf-8",
            "notes.txt,text/csv", "notes.txt,text/markdown", "notes.txt,application/rls-services+xml",
            "readme.md,text/csv", "table.csv,text/markdown", "example.json,text/xml", "script.js,application/json",
            "report.xml,text/html", "report.xml,application/xhtml+xml", "report.xml,image/svg+xml",
            "report.xml,application/x-plist", "clip.ts,video/mp2t", "clip.ts,application/javascript",
            "profile.mobileconfig,application/pkcs7-mime", "profile.mobileconfig,application/x-pkcs7-mime",
            "profile.mobileconfig,application/pkcs7-signature", "profile.mobileconfig,application/x-bplist",
            "profile.mobileconfig,application/x-apple-aspen-config", "profile.mobileconfig,text/html",
            "settings.yaml,text/*", "settings.yaml,invalid", "notes.txt,text/javascript",
            "script.js,application/typescript", "captions.ssa,text/x-ass"})
    void anyIncompatibleDeclarationForcesDownload(String name, String mime) {
        assertForcedDownload(name, FileResponsePolicy.stored(name, false, "text/plain", mime));
        assertForcedDownload(name, FileResponsePolicy.stored(name, true, mime, "text/plan;charset=utf-8"));
    }

    @ParameterizedTest
    @CsvSource({"page.HTML,text/html", "page.htm,text/html", "page.xhtml,application/xhtml+xml", "image.svg,image/svg+xml",
            "style.xsl,application/xml", "style.xslt,application/xslt+xml"})
    void activeExtensionsAreNeverInline(String name, String mime) {
        assertForcedDownload(name, FileResponsePolicy.stored(name, false));
        assertForcedDownload(name, FileResponsePolicy.stored(name, false, "text/plain"));
        assertForcedDownload(name, FileResponsePolicy.stored(name, false, mime));
    }

    @Test
    void binaryPlistIsNotTheXmlMobileconfigAlias() throws IOException {
        byte[] plist = Base64.getDecoder().decode("YnBsaXN0MDDQCAAAAAAAAAEBAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAJ");
        var file = Files.write(tempDir.resolve("binary.mobileconfig"), plist).toFile();
        String declaration = FileContentTypeUtils.getContentType(file, "mobileconfig");
        assertEquals("application/x-bplist", declaration);
        assertForcedDownload(file.getName(), FileResponsePolicy.stored(file.getName(), false, declaration));
    }

    @Test
    void webVttKeepsItsOwnMediaType() {
        var vtt = FileResponsePolicy.stored("captions.VTT", false, "text/vtt; charset=utf-8");
        assertEquals("text/vtt", vtt.type().toString());
        assertFalse(vtt.forcedDownload());
        assertNull(vtt.headers().getFirst(HttpHeaders.CONTENT_DISPOSITION));
        assertProtected(vtt.headers());
    }

    private static void assertInlineText(FileResponsePolicy.Representation representation) {
        assertEquals(MediaType.TEXT_PLAIN, representation.type());
        assertFalse(representation.forcedDownload());
        HttpHeaders headers = representation.headers();
        assertEquals(MediaType.TEXT_PLAIN, headers.getContentType());
        assertNull(headers.getFirst(HttpHeaders.CONTENT_DISPOSITION));
        assertProtected(headers);
    }

    private static void assertForcedDownload(String name, FileResponsePolicy.Representation representation) {
        assertEquals(MediaType.APPLICATION_OCTET_STREAM, representation.type());
        assertTrue(representation.forcedDownload());
        HttpHeaders headers = representation.headers();
        assertEquals(MediaType.APPLICATION_OCTET_STREAM, headers.getContentType());
        assertAttachmentName(name, headers);
        assertProtected(headers);
    }

    private static void assertAttachmentName(String name, HttpHeaders headers) {
        var disposition = headers.getContentDisposition();
        assertTrue(disposition.isAttachment());
        assertEquals(name, disposition.getFilename());
    }

    private static void assertProtected(HttpHeaders headers) {
        assertEquals("sandbox allow-downloads", headers.getFirst("Content-Security-Policy"));
        assertEquals("nosniff", headers.getFirst("X-Content-Type-Options"));
        assertEquals("no-store", headers.getCacheControl());
    }

    private static TextFixture mapped(String name, String content, String mime) {
        return new TextFixture(name, content, mime, mime);
    }

    private static TextFixture detected(String name, String content, String mime) {
        return new TextFixture(name, content, OCTET_STREAM, mime);
    }

    private record TextFixture(String name, String content, String extensionType, String fileType) {
        @Override
        public String toString() {
            return name;
        }
    }
}
