package com.exam.controller;

import com.exam.common.result.Result;
import com.exam.service.AiAssistantService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * AI 助手接口。
 *
 * <p>这三个路径前端一直在调（{@code src/api/aiAssistant.js}），
 * {@code SecurityConfig} 也早就放行了 {@code /ai-assistant/**}——
 * 但后端此前没有对应控制器，请求全部 404。
 */
@RestController
@RequestMapping("/ai-assistant")
@RequiredArgsConstructor
public class AiAssistantController {

    private final AiAssistantService aiAssistantService;

    /**
     * 状态：前端据此显示「已就绪 / 未启用」。
     */
    @GetMapping("/status")
    public Result<Map<String, Object>> status() {
        return Result.success(aiAssistantService.status());
    }

    /**
     * 对话 / 讲解。
     *
     * @param body messages、systemPrompt、questionContext 三者至少一个
     */
    @PostMapping("/chat")
    public Result<Map<String, Object>> chat(@RequestBody Map<String, Object> body) {
        List<Map<String, String>> messages = castMessages(body.get("messages"));
        String systemPrompt = body.get("systemPrompt") == null
                ? null : String.valueOf(body.get("systemPrompt"));
        Map<String, Object> questionContext = castMap(body.get("questionContext"));

        String content = aiAssistantService.chat(messages, systemPrompt, questionContext);
        return Result.success(Map.of("content", content));
    }

    /**
     * 指令解析（暂未开放，如实告知）。
     */
    @PostMapping("/command")
    public Result<Map<String, Object>> command(@RequestBody Map<String, Object> body) {
        String message = body.get("message") == null ? "" : String.valueOf(body.get("message"));
        return Result.success(aiAssistantService.command(message));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, String>> castMessages(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        return list.stream()
                .filter(Map.class::isInstance)
                .map(item -> (Map<String, String>) item)
                .toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> castMap(Object raw) {
        return raw instanceof Map ? (Map<String, Object>) raw : null;
    }
}
