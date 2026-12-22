package com.banking.accountsservice.statements.api;

import com.banking.accountsservice.contract.ContractJson;
import com.banking.accountsservice.repository.AccountRepository;
import com.banking.accountsservice.security.UserAuthenticationDetails;
import com.banking.accountsservice.service.AccountProductCatalog;
import com.banking.accountsservice.service.StatementExportService;
import com.banking.accountsservice.statements.application.StatementJobs;
import com.banking.accountsservice.statements.document.AccountHolders;
import com.banking.accountsservice.statements.persistence.StatementJobStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ExactAccountsControllerTest {
    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    // A foreign or unknown job must be answered by the controller itself. Left to
    // sendError, the /error dispatch runs without the JWT filter and the caller sees 401.
    @Test
    void foreignPeriodJobIsANotFoundProblemNotAnErrorDispatch() throws Exception {
        var accounts = mock(AccountRepository.class);
        var store = mock(StatementJobStore.class);
        var id = UUID.randomUUID();
        when(store.isPeriodJob(42, 8, id)).thenReturn(false);
        var controller = new ExactAccountsController(mock(JdbcTemplate.class), accounts, store,
                new StatementJobs(accounts, store), mock(StatementExportService.class), new ContractJson(),
                new ObjectMapper(), mock(AccountHolders.class), mock(AccountProductCatalog.class), "999001");
        var api = MockMvcBuilders.standaloneSetup(controller).build();
        String resource = "/api/v2/accounts/42/statement-jobs/" + id;

        for (String path : List.of(resource, resource + "/download", resource + "/document")) {
            api.perform(get(path).with(signedIn(8)))
                    .andExpect(status().isNotFound())
                    .andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.status").value(404));
        }
        verify(store, never()).download(anyLong(), anyLong(), any());
    }

    private static RequestPostProcessor signedIn(long userId) {
        var auth = UsernamePasswordAuthenticationToken.authenticated("customer", null, List.of());
        auth.setDetails(new UserAuthenticationDetails(new MockHttpServletRequest(), userId));
        return request -> {
            SecurityContextHolder.getContext().setAuthentication(auth);
            request.setUserPrincipal(auth);
            return request;
        };
    }
}
