package io.github.choinchan.approvalflow.example;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest
class OrderFlowRestTest {

    @TestConfiguration
    static class TestClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
        }
    }

    @Autowired
    WebApplicationContext context;
    @Autowired
    MutableClock clock;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        clock.set(Instant.parse("2026-02-02T09:00:00Z"));
    }

    // ---------------------------------------------------------------- helpers

    private static final String ORDER = "{\"item\":\"monitor\",\"quantity\":2,\"unitPrice\":150000}";

    private record Ids(String orderId, String requestId) {
    }

    private Ids createOrder(String user) throws Exception {
        MvcResult result = mvc.perform(post("/orders").header("X-User-Id", user)
                        .contentType(MediaType.APPLICATION_JSON).content(ORDER))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return new Ids(JsonPath.read(body, "$.orderId"), JsonPath.read(body, "$.requestId"));
    }

    private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder builder, String user, String roles) {
        return builder.header("X-User-Id", user).header("X-Roles", roles);
    }

    private void approve(String requestId, int step, String user, String roles, int expectedStatus) throws Exception {
        mvc.perform(as(post("/requests/" + requestId + "/approve").param("step", String.valueOf(step)), user, roles))
                .andExpect(status().is(expectedStatus));
    }

    private Ids approvedOrder() throws Exception {
        Ids ids = createOrder("kim");
        approve(ids.requestId(), 1, "lee", "TEAM_LEAD", 200);
        approve(ids.requestId(), 2, "park", "FINANCE", 200);
        return ids;
    }

    // ---------------------------------------------------------------- tests

    @Test
    void fullFlowFromOrderToExecutionAndHistory() throws Exception {
        Ids ids = createOrder("kim");

        mvc.perform(as(post("/requests/" + ids.requestId() + "/approve").param("step", "1"), "lee", "TEAM_LEAD"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.currentStep").value(2));
        mvc.perform(as(post("/requests/" + ids.requestId() + "/approve").param("step", "2"), "park", "FINANCE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        mvc.perform(get("/orders/" + ids.orderId()))
                .andExpect(jsonPath("$.ordered").value(false));

        mvc.perform(as(post("/requests/" + ids.requestId() + "/execute"), "kim", ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXECUTED"));
        mvc.perform(get("/orders/" + ids.orderId()))
                .andExpect(jsonPath("$.ordered").value(true));

        mvc.perform(get("/requests/" + ids.requestId() + "/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(5))
                .andExpect(jsonPath("$[0].to").value("PENDING"))
                .andExpect(jsonPath("$[4].to").value("EXECUTED"));
    }

    @Test
    void pressingExecuteTwiceGivesConflictTheSecondTime() throws Exception {
        Ids ids = approvedOrder();
        mvc.perform(as(post("/requests/" + ids.requestId() + "/execute"), "kim", "")).andExpect(status().isOk());
        mvc.perform(as(post("/requests/" + ids.requestId() + "/execute"), "kim", ""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("NOT_ALLOWED"));
    }

    @Test
    void ownRequestWrongRoleAndSkippedStepAreRefused() throws Exception {
        Ids ids = createOrder("lee");
        approve(ids.requestId(), 1, "lee", "TEAM_LEAD", 403);       // own request
        approve(ids.requestId(), 1, "park", "FINANCE", 403);        // wrong role for step 1
        approve(ids.requestId(), 2, "park", "FINANCE", 409);        // step 1 not done yet
        mvc.perform(get("/requests/" + ids.requestId()))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.currentStep").value(1));
    }

    @Test
    void rejectThenNothingElseWorks() throws Exception {
        Ids ids = createOrder("kim");
        mvc.perform(as(post("/requests/" + ids.requestId() + "/reject").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"over budget\"}"), "lee", "TEAM_LEAD"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
        approve(ids.requestId(), 1, "lee", "TEAM_LEAD", 409);
        mvc.perform(as(post("/requests/" + ids.requestId() + "/execute"), "kim", ""))
                .andExpect(status().isConflict());
        mvc.perform(get("/requests/" + ids.requestId() + "/history"))
                .andExpect(jsonPath("$[1].reason").value("over budget"));
    }

    @Test
    void editingAfterApprovalVoidsTheApproval() throws Exception {
        Ids ids = approvedOrder();
        mvc.perform(as(put("/orders/" + ids.orderId()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"monitor\",\"quantity\":20,\"unitPrice\":150000}"), "kim", ""))
                .andExpect(status().isOk());
        mvc.perform(as(post("/requests/" + ids.requestId() + "/execute"), "kim", ""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHANGED"));
        mvc.perform(get("/requests/" + ids.requestId())).andExpect(jsonPath("$.status").value("INVALIDATED"));
        mvc.perform(get("/orders/" + ids.orderId())).andExpect(jsonPath("$.ordered").value(false));
    }

    @Test
    void expiredRequestAnswersGone() throws Exception {
        Ids ids = createOrder("kim");
        clock.advance(Duration.ofDays(3));
        mvc.perform(get("/requests/" + ids.requestId())).andExpect(jsonPath("$.status").value("EXPIRED"));
        approve(ids.requestId(), 1, "lee", "TEAM_LEAD", 410);
        mvc.perform(get("/requests/" + ids.requestId() + "/history"))
                .andExpect(jsonPath("$[1].to").value("EXPIRED"))
                .andExpect(jsonPath("$[1].actor").value("system"));
    }

    @Test
    void expireOverdueEndpointReportsCount() throws Exception {
        createOrder("kim");
        clock.advance(Duration.ofDays(4));
        mvc.perform(post("/requests/expire-overdue"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expired").isNumber());
    }

    @Test
    void errorCodes() throws Exception {
        mvc.perform(get("/requests/does-not-exist")).andExpect(status().isNotFound());
        mvc.perform(get("/orders/does-not-exist")).andExpect(status().isNotFound());
        mvc.perform(post("/orders").contentType(MediaType.APPLICATION_JSON).content(ORDER))
                .andExpect(status().isBadRequest());                      // no X-User-Id
        mvc.perform(post("/orders").header("X-User-Id", "kim").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"\",\"quantity\":0,\"unitPrice\":-1}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/orders").header("X-User-Id", "k".repeat(61))
                        .contentType(MediaType.APPLICATION_JSON).content(ORDER))
                .andExpect(status().isBadRequest());                      // longer than the column
        Ids ids = createOrder("k".repeat(60));
        mvc.perform(post("/requests/" + ids.requestId() + "/approve").param("step", "1"))
                .andExpect(status().isBadRequest());                      // no X-User-Id
    }
}
