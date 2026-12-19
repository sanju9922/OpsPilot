package com.opspilot.demo;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class CommerceControllerTest {
    @Autowired private MockMvc mvc;

    @Test
    void healthAndOrder() throws Exception {
        mvc.perform(get("/api/health")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mvc.perform(post("/api/orders")).andExpect(status().isOk());
    }

    @Test
    void databaseTimeoutAndReset() throws Exception {
        mvc.perform(post("/demo/scenarios/database-timeout"))
                .andExpect(status().isServiceUnavailable());
        mvc.perform(post("/demo/scenarios/reset")).andExpect(status().isOk());
        mvc.perform(post("/api/orders")).andExpect(status().isOk());
    }

    @Test
    void paymentFailureAndReset() throws Exception {
        mvc.perform(post("/demo/scenarios/payment-failure"))
                .andExpect(status().isInternalServerError());
        mvc.perform(post("/demo/scenarios/reset"));
        mvc.perform(post("/api/payments")).andExpect(status().isOk());
    }

    @Test
    void downstreamTimeout() throws Exception {
        mvc.perform(post("/demo/scenarios/downstream-slow"))
                .andExpect(status().isGatewayTimeout());
    }

    @Test
    void globalRolloutAndCanaryHealthGate() throws Exception {
        mvc.perform(post("/demo/scenarios/reset")).andExpect(status().isOk());
        mvc.perform(post("/demo/scenarios/unsafe-global-rollout"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.affected_cells").value(6))
                .andExpect(jsonPath("$.healthy_cells").value(0));
        mvc.perform(post("/api/orders")).andExpect(status().isServiceUnavailable());
        mvc.perform(post("/demo/scenarios/reset")).andExpect(status().isOk());
        mvc.perform(post("/demo/scenarios/safe-progressive-rollout"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.affected_cells").value(1))
                .andExpect(jsonPath("$.healthy_cells").value(5));
        mvc.perform(post("/api/orders")).andExpect(status().isOk());
        mvc.perform(post("/demo/scenarios/storage-recovered")).andExpect(status().isOk());
        mvc.perform(post("/api/orders")).andExpect(status().isOk());
    }
}
