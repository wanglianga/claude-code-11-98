package com.example.fabdispatch.common;

public final class ActorContext {

    private static final ThreadLocal<Actor> CURRENT = new ThreadLocal<>();

    private ActorContext() {
    }

    public static void set(Actor actor) {
        CURRENT.set(actor);
    }

    public static Actor get() {
        return CURRENT.get();
    }

    /**
     * 取当前操作人；正常情况下 /api 非公开接口都经过拦截器，不会为空。
     * 若系统线程（如初始化）无上下文，返回一个系统操作人。
     */
    public static Actor require() {
        Actor a = CURRENT.get();
        if (a == null) {
            return new Actor("SYS", "system", "系统", "ADMIN");
        }
        return a;
    }

    public static void clear() {
        CURRENT.remove();
    }
}
