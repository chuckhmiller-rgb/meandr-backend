package com.meandr.meandrDataServices.security;

import com.meandr.meandrDataServices.service.BeautifyRateLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Daily per-IP caps on guest calls to endpoints that spend Google money. */
@Component
@Order(Ordered.LOWEST_PRECEDENCE) // runs after Spring Security, so the JWT result is visible
@RequiredArgsConstructor
public class GuestRateLimitFilter extends OncePerRequestFilter {

    private record Rule(int limit, String what) {
    }

    private static final Map<String, Rule> LIMITS = Map.of(
            "/api/v1/route/reroute", new Rule(30, "reroutes"),
            "/api/v1/route/segment-estimate", new Rule(60, "route estimates"),
            "/api/v1/places/nearby", new Rule(200, "place searches"),
            "/api/v1/places/open-search", new Rule(200, "place searches"),
            "/api/v1/places/rest-stop/nearby", new Rule(100, "rest stop searches"),
            "/api/v1/places/googlePhoto", new Rule(1000, "photo loads"));

    private final BeautifyRateLimiter limiter;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return "OPTIONS".equals(request.getMethod()) || !LIMITS.containsKey(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain chain) throws ServletException, IOException {

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean guest = auth == null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated();

                if (guest) {
            String path = request.getRequestURI();
            Rule rule = LIMITS.get(path);
            if (!limiter.allowGuest(request.getRemoteAddr(), path, rule.limit())) {
                response.setStatus(429);
                response.setContentType("application/json");
                response.getWriter().write("{\"message\":\"You've used today's " + rule.limit() + " free "
                        + rule.what() + ". Create a free account to get more.\"}");
                return;
            }
        }
        chain.doFilter(request, response);
    }
}