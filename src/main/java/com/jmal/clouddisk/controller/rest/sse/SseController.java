package com.jmal.clouddisk.controller.rest.sse;

import cn.hutool.core.text.CharSequenceUtil;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
@Slf4j
@Tag(name = "SSE")
public class SseController {

    private static final long SSE_TIMEOUT = 30 * 60 * 1000L; // 30分钟
    private static final int MAX_CONNECTIONS_PER_USER = 128;

    private final UserLoginHolder userLoginHolder;

    // 已认证的用户名 -> 客户端 UUID -> emitter；只在锁内操作映射，锁外执行 SSE I/O。
    private final Map<String, Map<String, SseEmitter>> userConnections = new HashMap<>();

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@RequestParam String username, @RequestParam String uuid) {
        String authenticatedUsername = userLoginHolder.getUsername();
        if (CharSequenceUtil.isBlank(authenticatedUsername)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        if (!authenticatedUsername.equals(username)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT);
        Runnable cleanup = () -> removeClient(authenticatedUsername, uuid, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(error -> cleanup.run());

        // 先缓存 connected 事件，再对推送和心跳发布该连接。
        try {
            emitter.send(SseEmitter.event().name("connected").data("Connection established"));
        } catch (IOException e) {
            emitter.completeWithError(e);
            return emitter;
        }

        if (!registerClient(authenticatedUsername, uuid, emitter)) {
            log.warn("User '{}' has reached the maximum connection limit ({})", authenticatedUsername, MAX_CONNECTIONS_PER_USER);
            SseEmitter errorEmitter = new SseEmitter();
            try {
                errorEmitter.send(SseEmitter.event().name("error").data("Connection limit exceeded"));
                errorEmitter.complete();
            } catch (IOException e) {
                errorEmitter.completeWithError(e);
            }
            return errorEmitter;
        }
        return emitter;
    }

    private boolean registerClient(String username, String uuid, SseEmitter emitter) {
        SseEmitter previous;
        synchronized (userConnections) {
            Map<String, SseEmitter> connections = userConnections.computeIfAbsent(username, _ -> new HashMap<>());
            if (connections.size() >= MAX_CONNECTIONS_PER_USER && !connections.containsKey(uuid)) {
                return false;
            }
            previous = connections.put(uuid, emitter);
        }
        if (previous != null) {
            previous.complete();
        }
        return true;
    }

    private void removeClient(String username, String uuid, SseEmitter emitter) {
        synchronized (userConnections) {
            Map<String, SseEmitter> connections = userConnections.get(username);
            // 重连后，旧 emitter 的回调不能移除占用同一 UUID 的新连接。
            if (connections != null && connections.remove(uuid, emitter) && connections.isEmpty()) {
                userConnections.remove(username);
            }
        }
    }

    /** 仅供服务端内部推送，不暴露 HTTP 路由。 */
    public void sendEvent(Message message) {
        List<SseEmitter> recipients;
        synchronized (userConnections) {
            Map<String, SseEmitter> connections = userConnections.get(message.getUsername());
            if (connections == null) {
                return;
            }
            recipients = List.copyOf(connections.values());
        }
        for (SseEmitter emitter : recipients) {
            send(emitter, SseEmitter.event().data(message));
        }
    }

    /** 每 30 秒发送 SSE 注释行，不触发客户端的 message 事件。 */
    @Scheduled(fixedRate = 30000)
    public void heartbeat() {
        List<SseEmitter> recipients;
        synchronized (userConnections) {
            recipients = userConnections.values().stream()
                    .flatMap(connections -> connections.values().stream()).toList();
        }
        for (SseEmitter emitter : recipients) {
            send(emitter, SseEmitter.event().comment("heartbeat"));
        }
    }

    private void send(SseEmitter emitter, SseEmitter.SseEventBuilder event) {
        try {
            emitter.send(event);
        } catch (Exception e) {
            // 发送失败由 emitter 生命周期回调清理。
            log.debug("Failed to send SSE event: {}", e.getMessage());
        }
    }
}
