package org.openphc.cce.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Monitoring, like the other CCE services (docs/deployment-guide.md, Monitoring): the exposed actuator endpoints are open
 * without a token, and the Prometheus output carries the service's own tag. Tests switch metric export off by default, so
 * this one turns it back on.
 */
@SpringBootTest
@AutoConfigureObservability
@AutoConfigureMockMvc
class ActuatorIntegrationTest {

  @Autowired private MockMvc mockMvc;

  @Test
  void healthAndProbesAreOpenAndUp() throws Exception {
    mockMvc.perform(get("/actuator/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
    mockMvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    mockMvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
  }

  @Test
  void prometheusIsOpenAndTagsEveryMetricWithTheService() throws Exception {
    mockMvc.perform(get("/admin/v1/health")).andExpect(status().isOk()); // so there is at least one request metric

    String body = mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

    assertThat(body)
        .contains("application=\"cce-admin-service\"")
        .contains("http_server_requests_seconds_count")
        .contains("hikaricp_connections_active")
        .contains("jvm_memory_used_bytes");
  }

  @Test
  void infoAndMetricsAreOpen() throws Exception {
    mockMvc.perform(get("/actuator/info")).andExpect(status().isOk());
    mockMvc.perform(get("/actuator/metrics")).andExpect(status().isOk());
  }

  @Test
  void endpointsThatAreNotExposedDoNotExist() throws Exception {
    mockMvc.perform(get("/actuator/env")).andExpect(status().isNotFound());
    mockMvc.perform(get("/actuator/beans")).andExpect(status().isNotFound());
  }
}
