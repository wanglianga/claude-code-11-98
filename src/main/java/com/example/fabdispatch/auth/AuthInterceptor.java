package com.example.fabdispatch.auth;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ActorContext;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.PublicApi;
import com.example.fabdispatch.common.RequireRoles;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Arrays;

/**
 * 统一鉴权拦截器：
 * - @PublicApi 直接放行
 * - 其余 /api/** 必须携带有效 Bearer token（或 X-Actor-No 联调头）
 * - @RequireRoles 校验角色，ADMIN 全放行
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    private final AuthService authService;

    public AuthInterceptor(AuthService authService) {
        this.authService = authService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        if (!(handler instanceof HandlerMethod hm)) {
            return true;
        }
        if (hm.hasMethodAnnotation(PublicApi.class) || hm.getBeanType().isAnnotationPresent(PublicApi.class)) {
            return true;
        }

        Actor actor = authService.resolve(request.getHeader("Authorization"),
                request.getHeader("X-Actor-No"));
        if (actor == null) {
            throw ApiException.unauthorized("NOT_AUTHENTICATED",
                    "缺少登录态：请先调用 /api/auth/login 获取 token，并带 Authorization: Bearer <token>");
        }
        ActorContext.set(actor);

        RequireRoles rr = hm.getMethodAnnotation(RequireRoles.class);
        if (rr == null) {
            rr = hm.getBeanType().getAnnotation(RequireRoles.class);
        }
        if (rr != null && !actor.isAdmin()) {
            boolean ok = Arrays.asList(rr.value()).contains(actor.role());
            if (!ok) {
                throw ApiException.forbidden("ROLE_FORBIDDEN",
                        "当前账号角色 " + actor.role() + " 无权执行该操作，需要角色之一："
                                + String.join("/", rr.value()));
            }
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        ActorContext.clear();
    }
}
