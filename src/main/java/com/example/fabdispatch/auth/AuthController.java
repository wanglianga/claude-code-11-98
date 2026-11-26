package com.example.fabdispatch.auth;

import com.example.fabdispatch.common.PublicApi;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@Tag(name = "01-认证与测试账号")
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;
    private final int sessionHours;

    public AuthController(AuthService authService,
                          @Value("${app.auth.session-hours:12}") int sessionHours) {
        this.authService = authService;
        this.sessionHours = sessionHours;
    }

    public record LoginRequest(@NotBlank String username, @NotBlank String password) {
    }

    @PublicApi
    @Operation(summary = "登录，获取 Bearer token（测试账号见 README）")
    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody LoginRequest req) {
        return authService.login(req.username(), req.password(), sessionHours);
    }

    @Operation(summary = "退出登录")
    @PostMapping("/logout")
    public Map<String, Object> logout(@RequestHeader(value = "Authorization", required = false) String auth) {
        authService.logout(auth);
        return Map.of("success", true);
    }
}
