package com.banking.accountsservice.ledger;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.Date;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "ledger.test.context=ledger-admin-it")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LedgerAdminControllerTest {
    @Autowired private MockMvc mvc;
    @Value("${jwt.secret}") private String secret;

    private String bearer(String roles) {
        return "Bearer " + Jwts.builder().subject("ops").claim("userId", 1L).claim("roles", roles)
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8))).compact();
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder as(
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request, String token) {
        return request.header("Authorization", token);
    }

    @Test
    void customersCannotCloseTheDayOrRunReconciliation() throws Exception {
        mvc.perform(as(post("/api/v1/admin/ledger/eod/close"), bearer("USER")).param("businessDate", "2019-03-29"))
                .andExpect(status().isForbidden());
        mvc.perform(as(get("/api/v1/admin/ledger/reconciliation"), bearer("USER"))).andExpect(status().isForbidden());
        mvc.perform(as(get("/api/v1/admin/ledger/eod/runs/2019-03-29"), bearer("USER"))).andExpect(status().isForbidden());
    }

    @Test
    void anonymousCallersAreRejected() throws Exception {
        mvc.perform(post("/api/v1/admin/ledger/eod/close").param("businessDate", "2019-03-29"))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void adminClosesADateIdempotently() throws Exception {
        mvc.perform(as(post("/api/v1/admin/ledger/eod/close"), bearer("ADMIN")).param("businessDate", "2019-03-29"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("COMPLETED"))
                .andExpect(jsonPath("$[0].alreadyCompleted").value(false));
        mvc.perform(as(post("/api/v1/admin/ledger/eod/close"), bearer("ADMIN")).param("businessDate", "2019-03-29"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].alreadyCompleted").value(true));
        mvc.perform(as(get("/api/v1/admin/ledger/eod/runs/2019-03-29"), bearer("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));
        mvc.perform(as(get("/api/v1/admin/ledger/eod/runs/2019-03-28"), bearer("ADMIN"))).andExpect(status().isNotFound());
    }

    @Test
    void adminGetsClearErrorsForBadDates() throws Exception {
        mvc.perform(as(post("/api/v1/admin/ledger/eod/close"), bearer("ADMIN")).param("businessDate", "2019-03-30")) // Saturday
                .andExpect(status().isUnprocessableContent());
        mvc.perform(as(post("/api/v1/admin/ledger/eod/close"), bearer("ADMIN")).param("businessDate", "2999-01-01"))
                .andExpect(status().isConflict());
        mvc.perform(as(post("/api/v1/admin/ledger/eod/close"), bearer("ADMIN")).param("businessDate", "not-a-date"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void repairIsAdminOnlyAndIdempotent() throws Exception {
        mvc.perform(as(post("/api/v1/admin/ledger/repair"), bearer("USER"))).andExpect(status().isForbidden());
        mvc.perform(as(post("/api/v1/admin/ledger/repair"), bearer("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());
        mvc.perform(as(get("/api/v1/admin/ledger/reconciliation"), bearer("ADMIN")).param("full", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.driftCount").value(0));
    }

    @Test
    void adminRunsReconciliation() throws Exception {
        mvc.perform(as(get("/api/v1/admin/ledger/reconciliation"), bearer("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.driftCount").value(0))
                .andExpect(jsonPath("$.consistent").value(true))
                .andExpect(jsonPath("$.trialBalanceBreaks").isEmpty());
    }
}
