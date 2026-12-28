package com.jmal.clouddisk.controller.rest.sse;

import com.jmal.clouddisk.dao.ITrashDAO;
import com.jmal.clouddisk.model.rbac.UserLoginContext;
import com.jmal.clouddisk.service.impl.CommonUserService;
import com.jmal.clouddisk.service.impl.MessageService;
import com.jmal.clouddisk.service.impl.UserLoginHolder;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SseControllerTest {

    private final UserLoginHolder login = new UserLoginHolder();
    private final SseController controller = new SseController(login);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
            .setCustomHandlerMapping(() -> {
                var mapping = new RequestMappingHandlerMapping();
                mapping.setPathPrefixes(Map.of("/api", type -> true));
                return mapping;
            }).build();

    @Test
    void eventsRequiresTrustedIdentityMatchingTheUsernameParameter() throws Exception {
        mvc.perform(events("alice", "client").header("name", "alice"))
                .andExpect(status().isUnauthorized())
                .andExpect(request().asyncNotStarted());
        mvc.perform(events("alice", "client").requestAttr("user", loginContext(" ")))
                .andExpect(status().isUnauthorized())
                .andExpect(request().asyncNotStarted());
        mvc.perform(events("alice", "client").requestAttr("user", loginContext("bob")))
                .andExpect(status().isForbidden())
                .andExpect(request().asyncNotStarted());

        assertThat(body(connect("alice", "client"))).contains("event:connected\ndata:Connection established\n\n");
    }

    @Test
    void sendHasNoHttpMapping() throws Exception {
        MvcResult alice = connect("alice", "client");
        mvc.perform(post("/api/send").requestAttr("user", loginContext("alice"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"alice","body":"from-http"}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(request().asyncNotStarted());
        assertThat(body(alice)).doesNotContain("from-http");
    }

    @Test
    void internalPushIsIsolatedEvenWhenDifferentUsersReuseTheSameUuid() throws Exception {
        MvcResult alice = connect("alice", "shared-uuid");
        MvcResult bob = connect("bob", "shared-uuid");
        MvcResult otherAlice = connect("alice", "second-client");
        MessageService messages = messageService();

        messages.pushMessageSync("alice", "alice-only", "test");
        messages.pushMessageSync("bob", "bob-only", "test");
        controller.heartbeat();

        assertThat(body(alice)).contains("alice-only", ":heartbeat\n\n").doesNotContain("bob-only");
        assertThat(body(otherAlice)).contains("alice-only", ":heartbeat\n\n").doesNotContain("bob-only");
        assertThat(body(bob)).contains("bob-only", ":heartbeat\n\n").doesNotContain("alice-only");
    }

    @Test
    void oldCompletionCannotRemoveAReplacementOrAnotherUsersConnection() throws Exception {
        MvcResult oldAlice = connect("alice", "shared-uuid");
        MvcResult bob = connect("bob", "shared-uuid");
        MvcResult newAlice = connect("alice", "shared-uuid");

        assertThat(oldAlice.getAsyncResult(1000)).isNull(); // The controller completed the old emitter.
        oldAlice.getRequest().getAsyncContext().complete(); // Deliver the delayed servlet completion callback.
        MessageService messages = messageService();
        messages.pushMessageSync("alice", "after-reconnect-alice", "test");
        messages.pushMessageSync("bob", "after-reconnect-bob", "test");

        assertThat(body(oldAlice)).doesNotContain("after-reconnect");
        assertThat(body(newAlice)).contains("after-reconnect-alice").doesNotContain("after-reconnect-bob");
        assertThat(body(bob)).contains("after-reconnect-bob").doesNotContain("after-reconnect-alice");
    }

    @Test
    void connectionLimitIsAtomicAndStillAllowsReplacingAnExistingUuid() throws Exception {
        MvcResult original = connect("alice", "original");
        for (int i = 1; i < 127; i++) {
            assertThat(body(connect("alice", "initial-" + i))).contains("event:connected");
        }

        try (var executor = Executors.newFixedThreadPool(4)) {
            var barrier = new CyclicBarrier(4);
            var contenders = new ArrayList<Future<MvcResult>>();
            for (int i = 0; i < 4; i++) {
                String uuid = "contender-" + i;
                contenders.add(executor.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return connect("alice", uuid);
                }));
            }
            int accepted = 0;
            for (Future<MvcResult> contender : contenders) {
                String response = body(contender.get(5, TimeUnit.SECONDS));
                if (response.contains("event:connected")) {
                    accepted++;
                } else {
                    assertThat(response).contains("event:error\ndata:Connection limit exceeded\n\n");
                }
            }
            assertThat(accepted).isEqualTo(1);
        }

        MvcResult replacement = connect("alice", "original");
        assertThat(body(replacement)).contains("event:connected");
        assertThat(original.getAsyncResult(1000)).isNull();
        original.getRequest().getAsyncContext().complete();
        assertThat(body(connect("alice", "no-free-slot"))).contains("Connection limit exceeded");
        replacement.getRequest().getAsyncContext().complete();
        assertThat(body(connect("alice", "new-slot"))).contains("event:connected");
    }

    private MessageService messageService() {
        return new MessageService(controller, login, mock(CommonUserService.class), mock(ITrashDAO.class));
    }

    private MvcResult connect(String username, String uuid) throws Exception {
        return mvc.perform(events(username, uuid).requestAttr("user", loginContext(username)))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn();
    }

    private static MockHttpServletRequestBuilder events(String username, String uuid) {
        return get("/api/events").param("username", username).param("uuid", uuid).accept(MediaType.TEXT_EVENT_STREAM);
    }

    private static UserLoginContext loginContext(String username) {
        var context = new UserLoginContext();
        context.setUsername(username);
        context.setUserId(username + "-id");
        return context;
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }
}
