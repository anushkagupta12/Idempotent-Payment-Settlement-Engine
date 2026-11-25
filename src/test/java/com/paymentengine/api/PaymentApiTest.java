package com.paymentengine.api;

import com.paymentengine.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** HTTP contract: authn/authz, status codes, replay semantics, DTO shape, error mapping. */
@AutoConfigureMockMvc
class PaymentApiTest extends PostgresIntegrationTest {

    @Autowired MockMvc mvc;

    private static final String BODY = "{\"sourceAccountId\":\"ACC-123\",\"targetAccountId\":\"ACC-456\",\"amountCents\":1500}";

    private ResultActions pay(String user, String pass, String key, String body) throws Exception {
        var req = post("/api/v1/payments").contentType(MediaType.APPLICATION_JSON).content(body);
        if (user != null) req = req.with(httpBasic(user, pass));
        if (key != null) req = req.header("Idempotency-Key", key);
        return mvc.perform(req);
    }

    @Test
    void unauthenticated_is401() throws Exception {
        pay(null, null, "k", BODY).andExpect(status().isUnauthorized());
    }

    @Test
    void firstCall_is201_thenReplay_is200_withSameId() throws Exception {
        String first = pay("alice", "alice-dev", "k1", BODY)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.replayed").value(false))
                .andReturn().getResponse().getContentAsString();

        pay("alice", "alice-dev", "k1", BODY)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true))
                .andExpect(content().string(containsString(
                        first.replaceAll(".*\"transactionId\":\"([^\"]+)\".*", "$1"))));
    }

    @Test
    void cannotSpendFromSomeoneElsesAccount_is403() throws Exception {
        pay("bob", "bob-dev", "k2", BODY).andExpect(status().isForbidden());
        org.assertj.core.api.Assertions.assertThat(balance("ACC-123")).isEqualTo(100_000);
    }

    @Test
    void sameKeyDifferentPayload_is422() throws Exception {
        pay("alice", "alice-dev", "k3", BODY).andExpect(status().isCreated());
        pay("alice", "alice-dev", "k3", BODY.replace("1500", "7"))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void keysAreScopedPerUser() throws Exception {
        pay("alice", "alice-dev", "shared", BODY).andExpect(status().isCreated());
        String bobBody = "{\"sourceAccountId\":\"ACC-456\",\"targetAccountId\":\"ACC-123\",\"amountCents\":10}";
        pay("bob", "bob-dev", "shared", bobBody).andExpect(status().isCreated());
    }

    @Test
    void missingKey_is400_selfTransfer_is400_unknownAccount_is404() throws Exception {
        pay("alice", "alice-dev", null, BODY).andExpect(status().isBadRequest());
        pay("alice", "alice-dev", "k4",
                "{\"sourceAccountId\":\"ACC-123\",\"targetAccountId\":\"ACC-123\",\"amountCents\":5}")
                .andExpect(status().isBadRequest());
        pay("alice", "alice-dev", "k5",
                "{\"sourceAccountId\":\"ACC-123\",\"targetAccountId\":\"NOPE\",\"amountCents\":5}")
                .andExpect(status().isNotFound());
    }

    @Test
    void oversizedKey_is400() throws Exception {
        pay("alice", "alice-dev", "x".repeat(129), BODY).andExpect(status().isBadRequest());
    }

    @Test
    void insufficientFunds_is422_withReason() throws Exception {
        pay("bob", "bob-dev", "k6",
                "{\"sourceAccountId\":\"ACC-456\",\"targetAccountId\":\"ACC-123\",\"amountCents\":999999}")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.failureReason").value("INSUFFICIENT_FUNDS"));
    }

    @Test
    void getPayment_returnsDto_withoutIdempotencyKey_andHidesFromStrangers() throws Exception {
        String created = pay("alice", "alice-dev", "k7", BODY).andReturn().getResponse().getContentAsString();
        String id = created.replaceAll(".*\"transactionId\":\"([^\"]+)\".*", "$1");

        mvc.perform(get("/api/v1/payments/" + id).with(httpBasic("alice", "alice-dev")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(content().string(not(containsString("idempotency"))));

        mvc.perform(get("/api/v1/payments/" + id).with(httpBasic("bob", "bob-dev")))
                .andExpect(status().isOk()); // bob owns the TARGET account, so he may see it

        jdbc.update("UPDATE accounts SET owner = 'carol' WHERE id = 'ACC-456'");
        mvc.perform(get("/api/v1/payments/" + id).with(httpBasic("bob", "bob-dev")))
                .andExpect(status().isNotFound());
    }

    @Test
    void reconciliation_isAdminOnly() throws Exception {
        mvc.perform(get("/api/v1/admin/reconciliation").with(httpBasic("alice", "alice-dev")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/reconciliation").with(httpBasic("admin", "admin-dev")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.netLedgerBalance").value(0));
    }
}
