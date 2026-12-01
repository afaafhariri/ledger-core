package com.banking.accountservice.controller;

import com.banking.accountservice.dto.AuthResponse;
import com.banking.accountservice.dto.CreateAccountRequest;
import com.banking.accountservice.dto.LoginRequest;
import com.banking.accountservice.dto.RegisterRequest;
import com.banking.accountservice.model.AccountType;
import com.banking.accountservice.repository.AccountRepository;
import com.banking.accountservice.repository.LedgerEntryRepository;
import com.banking.accountservice.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AccountSecurityWebTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private LedgerEntryRepository ledgerEntryRepository;

    @Autowired
    private AccountRepository accountRepository;

    @Autowired
    private UserRepository userRepository;

    @MockBean
    private StringRedisTemplate redisTemplate;

    @MockBean
    private ValueOperations<String, String> valueOperations;

    @Value("${internal.service-key}")
    private String internalServiceKey;

    @BeforeEach
    void setUp() {
        ledgerEntryRepository.deleteAll();
        accountRepository.deleteAll();
        userRepository.deleteAll();
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(redisTemplate.hasKey(anyString())).thenReturn(false);
    }

    @Test
    void fullJwtAuthOwnershipAndInternalEndpointSecurityFlow() throws Exception {
        // 1. Register Alice
        String aliceRegJson = objectMapper.writeValueAsString(
                new RegisterRequest("Alice", "alice@bank.com", "9999999999", "Password123!"));
        MvcResult aliceRegResult = mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(aliceRegJson))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.refreshToken").isNotEmpty())
                .andReturn();
        AuthResponse aliceAuth = objectMapper.readValue(
                aliceRegResult.getResponse().getContentAsString(), AuthResponse.class);

        // 2. Login with wrong password -> 401
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new LoginRequest("alice@bank.com", "WrongPass"))))
                .andExpect(status().isUnauthorized());

        // 3. Unauthenticated request to create account -> 401
        String createAccJson = objectMapper.writeValueAsString(
                new CreateAccountRequest("Alice", "alice@bank.com", "9999999999",
                        AccountType.SAVINGS, new BigDecimal("5000.00")));
        mockMvc.perform(post("/api/v1/accounts")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createAccJson))
                .andExpect(status().isUnauthorized());

        // 4. Authenticated Alice creates account -> 201
        MvcResult createResult = mockMvc.perform(post("/api/v1/accounts")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceAuth.getAccessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createAccJson))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.accountNumber").isNotEmpty())
                .andExpect(jsonPath("$.balance").value(5000.00))
                .andReturn();
        String aliceAccount = objectMapper.readTree(createResult.getResponse().getContentAsString())
                .get("accountNumber").asText();

        // 5. Register Bob & verify Bob cannot read Alice's account -> 403
        MvcResult bobRegResult = mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new RegisterRequest("Bob", "bob@bank.com", "8888888888", "Password123!"))))
                .andExpect(status().isCreated())
                .andReturn();
        AuthResponse bobAuth = objectMapper.readValue(
                bobRegResult.getResponse().getContentAsString(), AuthResponse.class);

        mockMvc.perform(get("/api/v1/accounts/" + aliceAccount)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + bobAuth.getAccessToken()))
                .andExpect(status().isForbidden());

        // 6. Regular user JWT cannot call internal /deduct endpoint -> 403
        mockMvc.perform(put("/api/v1/accounts/" + aliceAccount + "/deduct")
                        .param("amount", "100.00")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceAuth.getAccessToken()))
                .andExpect(status().isForbidden());

        // 7. Internal service key CAN call /deduct -> 200 and updates ledger
        mockMvc.perform(put("/api/v1/accounts/" + aliceAccount + "/deduct")
                        .param("amount", "500.00")
                        .param("referenceId", "http-ref-1")
                        .header("X-Internal-Service-Key", internalServiceKey))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanceBefore").value(5000.00))
                .andExpect(jsonPath("$.balanceAfter").value(4500.00));

        // 8. Alice views her paginated ledger statement -> 200 with 2 entries
        mockMvc.perform(get("/api/v1/accounts/" + aliceAccount + "/ledger")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + aliceAuth.getAccessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(2));
    }
}
