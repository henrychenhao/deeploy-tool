package com.deploytool.auth;

import com.deploytool.dto.Vos;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService auth;

    @PostMapping("/login")
    public ResponseEntity<Vos.Result> login(@RequestBody Map<String, String> body, HttpServletRequest req) {
        if (!auth.isEnabled()) {
            return ResponseEntity.ok(Vos.Result.ok("认证未启用"));
        }
        if (!auth.check(body.get("username"), body.get("password"))) {
            return ResponseEntity.status(401).body(Vos.Result.fail("用户名或密码错误"));
        }
        HttpSession session = req.getSession(true);
        req.changeSessionId();
        session.setAttribute(AuthService.SESSION_USER, auth.username());
        return ResponseEntity.ok(Vos.Result.ok("登录成功"));
    }

    @PostMapping("/logout")
    public Vos.Result logout(HttpServletRequest req) {
        HttpSession session = req.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        return Vos.Result.ok("已退出");
    }

    /** 登录页用：无需认证即可查询当前会话状态。 */
    @GetMapping("/me")
    public Map<String, Object> me(HttpServletRequest req) {
        HttpSession session = req.getSession(false);
        String user = auth.currentUser(session);
        return Map.of(
                "loggedIn", user != null,
                "username", user == null ? "" : user,
                "authEnabled", auth.isEnabled());
    }
}
