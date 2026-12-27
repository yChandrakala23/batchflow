package dev.batchflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@AutoConfigureMockMvc
@TestPropertySource(properties = {"spring.security.user.name=admin", "spring.security.user.password=test-only"})
class SecurityTest extends IntegrationTest {
    @Autowired
    MockMvc http;

    private static MockHttpServletRequestBuilder submit() {
        return post("/batches").contentType(MediaType.APPLICATION_JSON).content("{\"prompts\": [\"a\"]}");
    }

    @Test
    void nothingIsReadableOrWritableWithoutSigningIn() throws Exception {
        for (String path : new String[] {"/session", "/overview", "/batches", "/batches/x/results.csv", "/anything"}) {
            http.perform(get(path)).andExpect(status().isUnauthorized())
                    .andExpect(header().doesNotExist("WWW-Authenticate"));
        }
        http.perform(submit().with(csrf())).andExpect(status().isUnauthorized());
        assertThat(db.queryForObject("SELECT count(*) FROM batches", Long.class)).isZero();
    }

    @Test
    void signingInGivesASessionThatEndsWithSigningOut() throws Exception {
        http.perform(post("/login").with(csrf()).param("username", "admin").param("password", "wrong"))
                .andExpect(status().isUnauthorized());
        MockHttpSession session = (MockHttpSession) http.perform(post("/login").with(csrf())
                .param("username", "admin").param("password", "test-only"))
                .andExpect(status().isNoContent()).andReturn().getRequest().getSession();

        http.perform(get("/session").session(session)).andExpect(jsonPath("$.user").value("admin"));
        http.perform(post("/logout").session(session).with(csrf())).andExpect(status().isNoContent());
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void aSessionCannotChangeAnythingWithoutTheCsrfToken() throws Exception {
        MockHttpSession session = (MockHttpSession) http.perform(post("/login").with(csrf())
                .param("username", "admin").param("password", "test-only")).andReturn().getRequest().getSession();

        http.perform(submit().session(session)).andExpect(status().isForbidden());
        http.perform(submit().session(session).with(csrf())).andExpect(status().isAccepted());
    }

    @Test
    void scriptsUseBasicAuthentication() throws Exception {
        http.perform(submit().with(httpBasic("admin", "test-only"))).andExpect(status().isAccepted());
        http.perform(submit().with(httpBasic("admin", "wrong"))).andExpect(status().isUnauthorized());
    }
}
