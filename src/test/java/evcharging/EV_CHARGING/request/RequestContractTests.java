package evcharging.EV_CHARGING.request;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RequestContractTests {
    // Only standalone MockMvc instantiates this fixture. It is excluded from Spring application scans.
    @RestController
    class Fixture {
        @PostMapping("/command")
        RequestIds submit(HttpServletRequest request) {
            var ids = RequestIds.from(request);
            String failure = request.getParameter("failure");
            if ("database".equals(failure)) throw new DataIntegrityViolationException("private SQL details");
            if (failure != null) throw new ApiError.Failure(ApiError.valueOf(failure));
            return ids;
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Fixture())
            .setControllerAdvice(new ApiAdvice()).addFilters(new CorrelationFilter(new JsonMapper())).build();

    @Test
    void requiresExactlyOneCanonicalUuid() throws Exception {
        String key = UUID.randomUUID().toString();
        mvc.perform(post("/command")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_KEY"));
        for (String invalid : List.of("1-2-3-4-5", "", key + "," + key, key.replace('-', '_'))) {
            mvc.perform(post("/command").header("Idempotency-Key", invalid)).andExpect(status().isBadRequest());
        }
        mvc.perform(post("/command").header("Idempotency-Key", key, key)).andExpect(status().isBadRequest());
        var response = mvc.perform(post("/command").header("Idempotency-Key", key.toUpperCase()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.key").value(key)).andReturn().getResponse();
        assertThat(response.getContentAsString()).contains(response.getHeader("X-Correlation-ID"));
    }

    @Test
    void mapsFailuresWithoutPrivateDetails() throws Exception {
        for (var entry : Map.of("KEY_REUSED", 409, "CONFLICT", 409, "RETRY_EXHAUSTED", 503, "database", 500).entrySet()) {
            String expected = entry.getKey().equals("database") ? "INTERNAL_ERROR" : entry.getKey();
            var response = mvc.perform(post("/command").header("Idempotency-Key", UUID.randomUUID().toString())
                            .param("failure", entry.getKey()))
                    .andExpect(status().is(entry.getValue())).andExpect(jsonPath("$.code").value(expected))
                    .andReturn().getResponse();
            assertThat(response.getContentAsString()).doesNotContain("private SQL details")
                    .contains(response.getHeader("X-Correlation-ID"));
        }
    }

    @Test
    void nestedObjectOrderIsIrrelevantButListOrderIsSignificant() {
        var terms = new LinkedHashMap<String, Object>();
        terms.put("version", 1);
        terms.put("fee", 5000L);
        var first = new CommandInput("target", Map.of("terms", terms, "list", List.of("a", "b")));
        var second = new CommandInput("target", Map.of("list", List.of("a", "b"), "terms", terms.reversed()));
        var reordered = new CommandInput("target", Map.of("terms", terms, "list", List.of("b", "a")));
        assertThat(first.hash()).isEqualTo(second.hash()).isNotEqualTo(reordered.hash());
    }
}
