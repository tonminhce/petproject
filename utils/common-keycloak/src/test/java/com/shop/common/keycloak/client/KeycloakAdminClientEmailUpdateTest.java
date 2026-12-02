package com.shop.common.keycloak.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class KeycloakAdminClientEmailUpdateTest {

    private static final String TOKEN_ENDPOINT = "http://keycloak/realms/master/protocol/openid-connect/token";
    private static final String USERS_ENDPOINT = "http://keycloak/admin/realms/ecommerce/users";
    private static final String ROLES_ENDPOINT = "http://keycloak/admin/realms/ecommerce/roles";

    private MockRestServiceServer server;
    private KeycloakAdminClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new KeycloakAdminClient(builder, TOKEN_ENDPOINT, USERS_ENDPOINT, ROLES_ENDPOINT,
                "admin-cli", "admin", "admin-password", "s3cret", TOKEN_ENDPOINT);
    }

    @Test
    void updateUserEmailPutsTheNewAddressOnTheUser() {
        server.expect(requestTo(TOKEN_ENDPOINT))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"access_token\":\"admin-token\",\"expires_in\":300}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(USERS_ENDPOINT + "/kc-123"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(content().string(containsString("\"email\":\"new@example.com\"")))
                .andRespond(withSuccess());

        client.updateUserEmail("kc-123", "new@example.com");

        server.verify();
    }
}
