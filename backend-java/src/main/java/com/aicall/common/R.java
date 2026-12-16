package com.aicall.common;

public record R<T>(int code, String message, T data) {
    public static <T> R<T> ok(T data) {
        return new R<>(0, "ok", data);
    }

    public static R<Void> ok() {
        return new R<>(0, "ok", null);
    }

    public static R<Void> fail(int code, String message) {
        return new R<>(code, message, null);
    }
}
