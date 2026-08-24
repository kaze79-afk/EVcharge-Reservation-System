package evcharging.EV_CHARGING.request;

import java.io.IOException;
import java.util.UUID;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class CorrelationFilter extends OncePerRequestFilter {
    private static final String ATTRIBUTE = CorrelationFilter.class.getName();
    private final JsonMapper json;

    CorrelationFilter(JsonMapper json) {
        this.json = json;
    }

    static UUID id(HttpServletRequest request) {
        return (UUID) request.getAttribute(ATTRIBUTE);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        UUID id = UUID.randomUUID();
        request.setAttribute(ATTRIBUTE, id);
        response.setHeader("X-Correlation-ID", id.toString());
        try {
            chain.doFilter(request, response);
        } catch (DataAccessException | TransactionException failure) {
            // Authentication can query the database before MVC advice is in scope.
            if (response.isCommitted()) throw failure;
            response.resetBuffer();
            ApiError.INTERNAL_ERROR.write(request, response, json);
        }
    }
}
