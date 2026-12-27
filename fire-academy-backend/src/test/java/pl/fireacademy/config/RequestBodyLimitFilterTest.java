package pl.fireacademy.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.MessageSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RequestBodyLimitFilterTest {

    private final MockFilterChain chain = new MockFilterChain();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    private void send(MockHttpServletRequest request) throws Exception {
        MessageSource messages = mock(MessageSource.class);
        when(messages.getMessage(eq("request.body.too.large"), any(), any())).thenReturn("Za duże");
        new RequestBodyLimitFilter(messages).doFilter(request, response, chain);
    }

    private static MockHttpServletRequest post(String path, long bytes) {
        var request = new MockHttpServletRequest("POST", path);
        request.setContent(new byte[(int) bytes]);
        return request;
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/auth/login", "/api/public/marketing/unsubscribe", "/api/user/me", "/login/oauth2/x"})
    void shouldRefuseALargeBodyOutsideTheUploads(String path) throws Exception {
        send(post(path, RequestBodyLimitFilter.MAX_BODY_BYTES + 1));

        assertEquals(413, response.getStatus());
        assertTrue(response.getContentAsString().contains("CONTENT_TOO_LARGE"));
        assertNull(chain.getRequest());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/user/me/avatar", "/api/user/my-training/photos", "/api/admin/training-photos",
        "/api/admin/instructors/7/photo", "/api/admin/event-types/7/thumbnail", "/api/admin/event-types/7/photos"})
    void shouldLetUploadsThrough(String path) throws Exception {
        send(post(path, RequestBodyLimitFilter.MAX_BODY_BYTES + 1));

        assertNotNull(chain.getRequest());
    }

    @Test
    void shouldLetAnOrdinaryBodyThrough() throws Exception {
        send(post("/api/auth/login", RequestBodyLimitFilter.MAX_BODY_BYTES));

        assertNotNull(chain.getRequest());
    }

    @Test
    void shouldRefuseABodyThatHidesItsLength() throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/auth/login");
        request.addHeader("Transfer-Encoding", "chunked");
        send(request);

        assertEquals(413, response.getStatus());
    }
}
