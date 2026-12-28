package com.jmal.clouddisk.util;

import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.UploadApiParamDTO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UploadPathsTest {
    @ParameterizedTest
    @ValueSource(ints = {0, 9, 10, 13, 27, 127, 133, 159})
    void rejectsControlCharactersInFileNamesAndDirectories(int control) {
        String invalid = "report" + (char) control + ".txt";
        assertEquals(ExceptionType.PARAMETERS_VALUE.getCode(),
                assertThrows(CommonException.class, () -> UploadPaths.segment(invalid)).getCode());
        assertThrows(CommonException.class, () -> UploadPaths.directory("/notes/" + invalid));
    }

    @Test
    void acceptsUnicodeAndSpacesInPathComponents() {
        String name = "草稿 café.md";
        assertEquals(name, UploadPaths.segment(name));
        assertEquals(Path.of("文档", name), UploadPaths.directory("/文档/" + name));
    }

    @Test
    void enforcesSegmentUtf8ByteLimit() {
        String ascii255 = "a".repeat(UploadPaths.MAX_SEGMENT_BYTES);
        assertEquals(ascii255, UploadPaths.segment(ascii255));
        assertThrows(CommonException.class, () -> UploadPaths.segment("a".repeat(UploadPaths.MAX_SEGMENT_BYTES + 1)));

        // Each CJK character is 3 bytes in UTF-8: 85 * 3 = 255 bytes (valid), 86 * 3 = 258 bytes (invalid).
        String cjk255 = "文".repeat(85);
        assertEquals(cjk255, UploadPaths.segment(cjk255));
        assertThrows(CommonException.class, () -> UploadPaths.segment("文".repeat(86)));
    }

    @Test
    void enforcesPathLengthAndDepthLimits() {
        String depth32 = String.join("/", java.util.Collections.nCopies(UploadPaths.MAX_PATH_DEPTH, "a"));
        assertEquals(UploadPaths.MAX_PATH_DEPTH, UploadPaths.relative(depth32).getNameCount());
        assertEquals(UploadPaths.MAX_PATH_DEPTH, UploadPaths.directory("/" + depth32 + "/").getNameCount());

        String depth33 = String.join("/", java.util.Collections.nCopies(UploadPaths.MAX_PATH_DEPTH + 1, "a"));
        assertThrows(CommonException.class, () -> UploadPaths.relative(depth33));
        assertThrows(CommonException.class, () -> UploadPaths.directory("/" + depth33));
        assertThrows(CommonException.class, () -> UploadPaths.relative("a//"));

        // Combined file path exceeding depth 32 is rejected even when directory and relativePath are individually valid.
        UploadApiParamDTO deepFile = new UploadApiParamDTO();
        deepFile.setCurrentDirectory("/" + String.join("/", java.util.Collections.nCopies(20, "d")));
        deepFile.setRelativePath(String.join("/", java.util.Collections.nCopies(12, "s")) + "/file.txt");
        deepFile.setFilename("file.txt");
        assertThrows(CommonException.class, () -> UploadPaths.file(deepFile));

        // Combined folder path exceeding 1024 UTF-8 bytes is rejected.
        UploadApiParamDTO longFolder = new UploadApiParamDTO();
        longFolder.setCurrentDirectory("/" + "a".repeat(200) + "/" + "b".repeat(200) + "/" + "c".repeat(200));
        longFolder.setFolderPath("d".repeat(200) + "/" + "e".repeat(200));
        longFolder.setFilename("f".repeat(50));
        assertThrows(CommonException.class, () -> UploadPaths.folder(longFolder));
    }

    @Test
    void uploadFileLockCacheIsBounded() {
        var cache = CaffeineUtil.getUploadFileLockCache();
        cache.invalidateAll();
        try {
            for (int i = 0; i < CaffeineUtil.UPLOAD_FILE_LOCK_CACHE_MAX_SIZE + 500; i++) {
                cache.put("/tmp/file-" + i, new ReentrantLock());
            }
            cache.cleanUp();
            assertTrue(cache.estimatedSize() <= CaffeineUtil.UPLOAD_FILE_LOCK_CACHE_MAX_SIZE);
        } finally {
            cache.invalidateAll();
        }
    }
}
