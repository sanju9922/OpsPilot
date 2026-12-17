package com.opspilot.demo;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest @AutoConfigureMockMvc
class CommerceControllerTest {
    @Autowired MockMvc mvc;
    @Test void healthAndOrder() throws Exception { mvc.perform(get("/api/health")).andExpect(status().isOk());mvc.perform(get("/actuator/health")).andExpect(status().isOk());mvc.perform(post("/api/orders")).andExpect(status().isOk()); }
    @Test void databaseTimeoutAndReset() throws Exception { mvc.perform(post("/demo/scenarios/database-timeout")).andExpect(status().isServiceUnavailable());mvc.perform(post("/demo/scenarios/reset")).andExpect(status().isOk());mvc.perform(post("/api/orders")).andExpect(status().isOk()); }
    @Test void paymentFailureAndReset() throws Exception { mvc.perform(post("/demo/scenarios/payment-failure")).andExpect(status().isInternalServerError());mvc.perform(post("/demo/scenarios/reset"));mvc.perform(post("/api/payments")).andExpect(status().isOk()); }
    @Test void downstreamTimeout() throws Exception { mvc.perform(post("/demo/scenarios/downstream-slow")).andExpect(status().isGatewayTimeout()); }
}
