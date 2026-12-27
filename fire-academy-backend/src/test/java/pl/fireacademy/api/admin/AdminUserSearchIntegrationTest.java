package pl.fireacademy.api.admin;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;
import pl.fireacademy.BaseIntegrationTest;
import pl.fireacademy.config.AdminEmailConfig;
import pl.fireacademy.domain.user.UserRole;

import java.util.Set;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The search box for adding somebody to a training keeps technical accounts out, like the user list does. */
class AdminUserSearchIntegrationTest extends BaseIntegrationTest {

    @Autowired private AdminEmailConfig adminEmailConfig;
    private Object configured;

    @BeforeEach
    void hideOneAccount() {
        configured = ReflectionTestUtils.getField(adminEmailConfig, "hiddenEmails");
        ReflectionTestUtils.setField(adminEmailConfig, "hiddenEmails", Set.of("aaa.tech@fireacademy.test"));
        createUserAndGetToken("aaa.tech@fireacademy.test", "Aaa", "Kowalski", UserRole.ADMIN);
    }

    @AfterEach
    void restore() {
        ReflectionTestUtils.setField(adminEmailConfig, "hiddenEmails", configured);
    }

    @Test
    void shouldNotFindAHiddenAccountNorLetItTakeAPlaceOnTheList() throws Exception {
        for (int i = 0; i < 11; i++) {
            createUserAndGetToken("client" + i + "@fireacademy.test", "Klient", "Kowalski", UserRole.USER);
        }

        mockMvc.perform(get("/api/admin/users/search").param("query", "kowalski")
                .header("Authorization", "Bearer " + adminToken()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.email == 'aaa.tech@fireacademy.test')]").isEmpty())
            .andExpect(jsonPath("$.length()").value(10));
    }
}
