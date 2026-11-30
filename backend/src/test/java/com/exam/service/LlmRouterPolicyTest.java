package com.exam.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 传输层策略测试：哪些错误值得重试、退避多久、错误怎么翻译成人话。
 *
 * 出卷是重活，一次无谓的重试就是一次真金白银；一次该重试却没重试，
 * 就是用户面前的一次「生成失败」。
 */
class LlmRouterPolicyTest {

    private static HttpClientErrorException clientError(HttpStatus status, String body) {
        return HttpClientErrorException.create(status, status.getReasonPhrase(),
                HttpHeaders.EMPTY, body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    // ==================== 可重试判断 ====================

    @Test
    @DisplayName("5xx 值得重试")
    void serverErrorRetryable() {
        assertTrue(LlmRouter.isRetryable(new HttpServerErrorException(HttpStatus.BAD_GATEWAY)));
        assertTrue(LlmRouter.isRetryable(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE)));
    }

    @Test
    @DisplayName("429 限流值得重试")
    void tooManyRequestsRetryable() {
        assertTrue(LlmRouter.isRetryable(clientError(HttpStatus.TOO_MANY_REQUESTS, "{}")));
    }

    @Test
    @DisplayName("超时与连接中断值得重试")
    void timeoutRetryable() {
        assertTrue(LlmRouter.isRetryable(new ResourceAccessException("Read timed out")));
        assertTrue(LlmRouter.isRetryable(new RuntimeException("Connection reset by peer")));
    }

    @Test
    @DisplayName("401/400 重试没有意义，只会白花一次调用")
    void authAndBadRequestNotRetryable() {
        assertFalse(LlmRouter.isRetryable(clientError(HttpStatus.UNAUTHORIZED, "{}")));
        assertFalse(LlmRouter.isRetryable(clientError(HttpStatus.BAD_REQUEST, "{}")));
        assertFalse(LlmRouter.isRetryable(clientError(HttpStatus.FORBIDDEN, "{}")));
    }

    // ==================== 退避 ====================

    @Test
    @DisplayName("指数退避且不超过 4 秒")
    void backoffGrowsAndCaps() {
        assertEquals(800, LlmRouter.backoffMillis(1));
        assertEquals(1600, LlmRouter.backoffMillis(2));
        assertEquals(3200, LlmRouter.backoffMillis(3));
        assertEquals(4000, LlmRouter.backoffMillis(4));
        assertEquals(4000, LlmRouter.backoffMillis(10));
    }

    // ==================== 错误翻译 ====================

    @Test
    @DisplayName("401 指向 key 问题，而不是让用户去猜")
    void translateAuthError() {
        String msg = LlmRouter.translateError(clientError(HttpStatus.UNAUTHORIZED, "{}"));
        assertTrue(msg.contains("AI_API_KEY"), msg);
    }

    @Test
    @DisplayName("429 提示限流")
    void translateRateLimit() {
        assertTrue(LlmRouter.translateError(clientError(HttpStatus.TOO_MANY_REQUESTS, "{}")).contains("限流"));
    }

    @Test
    @DisplayName("400 提示可能是模型名或参数不支持")
    void translateBadRequest() {
        String msg = LlmRouter.translateError(
                clientError(HttpStatus.BAD_REQUEST, "{\"message\":\"model not found\"}"));
        assertTrue(msg.contains("模型"), msg);
        assertTrue(msg.contains("model not found"), msg);
    }

    // ==================== reasoning 兜底 ====================

    @Test
    @DisplayName("reasoning 含 JSON 时才当作答案兜底")
    void reasoningFallbackOnlyWhenStructured() {
        assertTrue(LlmRouter.looksLikeStructured("答案是 {\"answer\":\"A\"}"));
        assertTrue(LlmRouter.looksLikeStructured("[\"A\",\"B\"]"));
        assertFalse(LlmRouter.looksLikeStructured("我先分析题意，再排除干扰项……"));
        assertFalse(LlmRouter.looksLikeStructured(""));
        assertFalse(LlmRouter.looksLikeStructured(null));
    }

    @Test
    @DisplayName("5xx 与超时给出可操作的提示")
    void translateServerAndTimeout() {
        assertTrue(LlmRouter.translateError(
                new HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR)).contains("稍后重试"));
        assertTrue(LlmRouter.translateError(
                new ResourceAccessException("Read timed out")).contains("超时"));
    }
}
