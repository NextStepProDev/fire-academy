package pl.fireacademy.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.MessageSource;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;

/**
 * Refuses large request bodies everywhere except the upload endpoints.
 *
 * <p>nginx lets 15 MB through on every path, because photos need it. A JSON body is read into the heap
 * whole before any validation runs, so a handful of 15 MB "logins" at once could exhaust the ~211 MB heap,
 * and the JVM is told to exit when that happens. Which paths are uploads is decided in one place,
 * {@link RateLimitFilter#bucketFor}.
 *
 * <p>Runs right after the rate limiter, so refused requests still count against the sender.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class RequestBodyLimitFilter extends OncePerRequestFilter {

    /** The longest text field is 10 000 characters, so real requests stay far below this. */
    static final long MAX_BODY_BYTES = 256 * 1024;

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final MessageSource messageSource;

    public RequestBodyLimitFilter(MessageSource messageSource) {
        this.messageSource = messageSource;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        // A chunked body does not say how long it is. nginx buffers requests and always forwards a length,
        // so nothing legitimate arrives this way.
        boolean unknownLength = request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null;
        boolean tooLarge = unknownLength || request.getContentLengthLong() > MAX_BODY_BYTES;

        if (tooLarge && !"upload".equals(
                RateLimitFilter.bucketFor(UrlPathHelper.defaultInstance.getPathWithinApplication(request)))) {
            response.setStatus(HttpStatus.CONTENT_TOO_LARGE.value());
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            OBJECT_MAPPER.writeValue(response.getWriter(), Map.of(
                "code", "CONTENT_TOO_LARGE",
                "message", messageSource.getMessage("request.body.too.large", null, Locale.of("pl")),
                "timestamp", Instant.now().toString()));
            return;
        }
        filterChain.doFilter(request, response);
    }
}
