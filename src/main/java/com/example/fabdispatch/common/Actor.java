package com.example.fabdispatch.common;

/**
 * 当前登录操作人（由鉴权拦截器写入 ThreadLocal）。
 */
public record Actor(String actorNo, String username, String displayName, String role) {

    public boolean isAdmin() {
        return "ADMIN".equals(role);
    }
}
