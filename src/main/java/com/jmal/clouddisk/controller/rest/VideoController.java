package com.jmal.clouddisk.controller.rest;

import com.jmal.clouddisk.annotation.Permission;
import com.jmal.clouddisk.config.FileProperties;
import com.jmal.clouddisk.service.impl.VideoAccessService;
import com.jmal.clouddisk.service.impl.VideoAccessService.AuthorizedVideo;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.UrlResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

@Tag(name = "视频播放")
@RestController
@RequiredArgsConstructor
public class VideoController {

    private static final Pattern SEGMENT_INDEX = Pattern.compile("[0-9]{1,10}");
    private static final MediaType PLAYLIST = MediaType.parseMediaType("application/vnd.apple.mpegurl");
    private static final MediaType WEBVTT = MediaType.parseMediaType("text/vtt");
    private static final MediaType MPEG_TS = MediaType.parseMediaType("video/mp2t");

    private final FileProperties fileProperties;
    private final VideoAccessService videoAccess;

    @GetMapping("/video/hls/{username}/{fileId}.m3u8")
    @Permission("cloud:file:list")
    public ResponseEntity<UrlResource> m3u8(@PathVariable String username, @PathVariable String fileId, HttpServletRequest request) {
        return resource(videoAccess.requirePrivateAccess(username, fileId, request), ".m3u8", PLAYLIST);
    }

    @GetMapping("/video/hls/{username}/{fileId}.vtt")
    @Permission("cloud:file:list")
    public ResponseEntity<UrlResource> vtt(@PathVariable String username, @PathVariable String fileId, HttpServletRequest request) {
        return resource(videoAccess.requirePrivateAccess(username, fileId, request), ".vtt", WEBVTT);
    }

    @GetMapping("/video/hls/{username}/{fileId}-vtt.jpg")
    @Permission("cloud:file:list")
    public ResponseEntity<UrlResource> vttPNG(@PathVariable String username, @PathVariable String fileId, HttpServletRequest request) {
        return resource(videoAccess.requirePrivateAccess(username, fileId, request), "-vtt.jpg", MediaType.IMAGE_JPEG);
    }

    @GetMapping("/video/hls/{username}/{fileId}-{index}.ts")
    @Permission("cloud:file:list")
    public ResponseEntity<UrlResource> ts(@PathVariable String username, @PathVariable String fileId, @PathVariable String index,
                                          HttpServletRequest request) {
        String suffix = segmentSuffix(index);
        return resource(videoAccess.requirePrivateAccess(username, fileId, request), suffix, MPEG_TS);
    }

    @GetMapping("/public/video/hls/{shareId}/{shareToken}/{username}/{fileId}.m3u8")
    public ResponseEntity<UrlResource> publicM3u8(@PathVariable String username, @PathVariable String fileId,
                                                @PathVariable String shareId, @PathVariable String shareToken) {
        return resource(videoAccess.requireShareAccess(shareId, shareToken, username, fileId), ".m3u8", PLAYLIST);
    }

    @GetMapping("/public/video/hls/{shareId}/{shareToken}/{username}/{fileId}.vtt")
    public ResponseEntity<UrlResource> publicVtt(@PathVariable String username, @PathVariable String fileId,
                                               @PathVariable String shareId, @PathVariable String shareToken) {
        return resource(videoAccess.requireShareAccess(shareId, shareToken, username, fileId), ".vtt", WEBVTT);
    }

    @GetMapping("/public/video/hls/{shareId}/{shareToken}/{username}/{fileId}-vtt.jpg")
    public ResponseEntity<UrlResource> publicVttJpg(@PathVariable String username, @PathVariable String fileId,
                                                   @PathVariable String shareId, @PathVariable String shareToken) {
        return resource(videoAccess.requireShareAccess(shareId, shareToken, username, fileId), "-vtt.jpg", MediaType.IMAGE_JPEG);
    }

    @GetMapping("/public/video/hls/{shareId}/{shareToken}/{username}/{fileId}-{index}.ts")
    public ResponseEntity<UrlResource> publicTs(@PathVariable String username, @PathVariable String fileId, @PathVariable String index,
                                              @PathVariable String shareId, @PathVariable String shareToken) {
        String suffix = segmentSuffix(index);
        return resource(videoAccess.requireShareAccess(shareId, shareToken, username, fileId), suffix, MPEG_TS);
    }

    private static String segmentSuffix(String index) {
        if (!SEGMENT_INDEX.matcher(index).matches() || Long.parseLong(index) > Integer.MAX_VALUE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        // FFmpeg names segments with %03d; retain the original zero padding.
        return "-" + index + ".ts";
    }

    private ResponseEntity<UrlResource> resource(AuthorizedVideo video, String suffix, MediaType type) {
        try {
            Path chunkDir = Path.of(fileProperties.getRootDir(), fileProperties.getChunkFileDir()).toRealPath();
            Path requested = chunkDir.resolve(video.username()).resolve(fileProperties.getVideoTranscodeCache())
                    .resolve(video.fileId()).resolve(video.fileId() + suffix).normalize();
            if (!requested.startsWith(chunkDir)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
            Path real = requested.toRealPath();
            // The tenant and file directories as well as the asset itself must not redirect the read.
            if (!real.equals(requested) || !Files.isRegularFile(real) || !Files.isReadable(real)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(type).body(new UrlResource(real.toUri()));
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Void> hlsError(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).cacheControl(CacheControl.noStore()).build();
    }
}
