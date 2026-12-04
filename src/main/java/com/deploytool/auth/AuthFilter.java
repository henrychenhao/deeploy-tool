package com.deploytool.auth;

import com.deploytool.dto.Vos;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/** 未登录拦截：API 返回 401 JSON，页面跳转登录页。 */
@Component
@RequiredArgsConstructor
public class AuthFilter extends OncePerRequestFilter {

    private static final Set<String> WHITELIST = Set.of(
            "/login.html", "/api/auth/login", "/api/auth/me", "/favicon.ico", "/error");

    private final AuthService auth;
    private final ObjectMapper objectMapper;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return WHITELIST.contains(request.getServletPath());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        if (!auth.isEnabled()) {
            chain.doFilter(req, resp);
            return;
        }

        HttpSession session = req.getSession(false);
        if (auth.currentUser(session) != null) {
            chain.doFilter(req, resp);
            return;
        }

        if (req.getServletPath().startsWith("/api/")) {
            resp.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            resp.setContentType("application/json;charset=UTF-8");
            objectMapper.writeValue(resp.getWriter(), Vos.Result.fail("未登录或登录已过期"));
            return;
        }

        resp.sendRedirect(req.getContextPath() + "/login.html");
    }
}
