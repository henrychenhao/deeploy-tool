package com.deploytool.audit;

import com.deploytool.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.time.LocalDateTime;
import java.util.Set;

/** 对写操作留痕。异常请求同样记录，状态码 >= 400 记为 FAIL。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditInterceptor implements HandlerInterceptor {

    private static final String START = "audit-start";
    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");

    private final AuditLogRepo repo;
    private final AuthService auth;

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        req.setAttribute(START, System.currentTimeMillis());
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest req, HttpServletResponse res, Object handler, Exception ex) {
        if (!WRITE_METHODS.contains(req.getMethod())) {
            return;
        }
        try {
            AuditLog logEntry = new AuditLog();
            logEntry.setTime(LocalDateTime.now());

            HttpSession session = req.getSession(false);
            String user = auth.currentUser(session);
            logEntry.setUsername(user == null ? "anonymous" : user);

            logEntry.setMethod(req.getMethod());
            String path = req.getRequestURI()
                    + (req.getQueryString() == null ? "" : "?" + req.getQueryString());
            logEntry.setPath(path.length() > 300 ? path.substring(0, 300) : path);
            logEntry.setStatus(res.getStatus());

            Object started = req.getAttribute(START);
            logEntry.setDurationMs(started instanceof Long t ? System.currentTimeMillis() - t : 0L);
            logEntry.setIp(clientIp(req));
            logEntry.setOutcome(res.getStatus() < 400 ? "SUCCESS" : "FAIL");

            repo.save(logEntry);
        } catch (Exception e) {
            log.warn("写入审计日志失败: {}", e.getMessage());
        }
    }

    private static String clientIp(HttpServletRequest req) {
        String ip = req.getHeader("X-Forwarded-For");
        if (ip == null || ip.isBlank()) {
            ip = req.getRemoteAddr();
        }
        return ip == null ? "-" : (ip.length() > 60 ? ip.substring(0, 60) : ip);
    }
}
