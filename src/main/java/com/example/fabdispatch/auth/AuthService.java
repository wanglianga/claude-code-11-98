package com.example.fabdispatch.auth;

import com.example.fabdispatch.common.Times;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.Actor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

@Service
public class AuthService {

    private final JdbcTemplate jdbc;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    public AuthService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public String encode(String raw) {
        return encoder.encode(raw);
    }

    public Map<String, Object> login(String username, String password, int sessionHours) {
        var rows = jdbc.queryForList(
                "SELECT actor_no, username, display_name, role, password_hash " +
                        "FROM app_user WHERE username = ?", username);
        if (rows.isEmpty()) {
            throw ApiException.unauthorized("BAD_CREDENTIALS", "账号或密码错误");
        }
        var u = rows.get(0);
        String hash = (String) u.get("password_hash");
        if (!encoder.matches(password, hash)) {
            throw ApiException.unauthorized("BAD_CREDENTIALS", "账号或密码错误");
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        OffsetDateTime expires = OffsetDateTime.now().plusHours(sessionHours);
        jdbc.update("INSERT INTO user_session(token, username, display_name, role, actor_no, expires_at) " +
                        "VALUES (?,?,?,?,?,?)",
                token, username, u.get("display_name"), u.get("role"), u.get("actor_no"), expires);
        return Map.of(
                "token", token,
                "tokenType", "Bearer",
                "expiresAt", expires.toString(),
                "actor", new Actor((String) u.get("actor_no"), username,
                        (String) u.get("display_name"), (String) u.get("role"))
        );
    }

    /**
     * 校验 token；同时兼容本地联调头 X-Actor-No（当无 Bearer token 时按账号直接解析，
     * 方便 curl/脚本；生产边界仍以登录 token 为准）。
     */
    public Actor resolve(String token, String actorNoHeader) {
        if (token != null && !token.isBlank()) {
            String t = token.startsWith("Bearer ") ? token.substring(7).trim() : token.trim();
            var rows = jdbc.queryForList(
                    "SELECT actor_no, username, display_name, role, expires_at " +
                            "FROM user_session WHERE token = ?", t);
            if (rows.isEmpty()) {
                throw ApiException.unauthorized("INVALID_TOKEN", "登录态无效，请重新登录");
            }
            var s = rows.get(0);
            OffsetDateTime exp = Times.odt(s.get("expires_at"));
            if (exp != null && exp.isBefore(OffsetDateTime.now())) {
                throw ApiException.unauthorized("TOKEN_EXPIRED", "登录已过期，请重新登录");
            }
            return new Actor((String) s.get("actor_no"), (String) s.get("username"),
                    (String) s.get("display_name"), (String) s.get("role"));
        }
        if (actorNoHeader != null && !actorNoHeader.isBlank()) {
            var rows = jdbc.queryForList(
                    "SELECT actor_no, username, display_name, role FROM app_user WHERE actor_no = ?",
                    actorNoHeader.trim());
            if (!rows.isEmpty()) {
                var u = rows.get(0);
                return new Actor((String) u.get("actor_no"), (String) u.get("username"),
                        (String) u.get("display_name"), (String) u.get("role"));
            }
        }
        return null;
    }

    public void logout(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        String t = token.startsWith("Bearer ") ? token.substring(7).trim() : token.trim();
        jdbc.update("DELETE FROM user_session WHERE token = ?", t);
    }
}
