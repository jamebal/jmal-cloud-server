package com.jmal.clouddisk.util;

import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
}
