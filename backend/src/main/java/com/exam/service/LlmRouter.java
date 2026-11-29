package com.exam.service;

import com.exam.common.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.util.*;

/**
 * LLM 路由服务：按任务级别选模型，统一处理重试、JSON 模式与错误翻译。
 *
 * <p>级别：LIGHT（讲解、自检）／STANDARD（对话）／HEAVY（出卷），
 * 每级可配 model、max_tokens、temperature、timeout。
 *
 * <p>这一层解决三个实际问题：
 * <ul>
 *   <li><b>偶发失败</b>——429 与 5xx 是常态，不重试等于把一次抖动变成一次失败</li>
 *   <li><b>JSON 不合规</b>——出卷类任务开 JSON 模式，把"多说一句话"的概率压下去</li>
 *   <li><b>错误看不懂</b>——把 401/429/额度不足翻译成能照着处理的提示</li>
 * </ul>
 */
@Slf4j
@Service
public class LlmRouter {

    @Value("${app.ai.enabled:false}")
    private boolean enabled;

    @Value("${app.ai.default-model:qwen3:4b}")
    private String defaultModel;

    @Value("${app.ai.default-api-url:http://localhost:11434/v1/chat/completions}")
    private String defaultApiUrl;

    @Value("${app.ai.default-api-key:ollama}")
    private String defaultApiKey;

    @Value("${app.ai.default-timeout:60}")
    private int defaultTimeout;

    /** 可重试的次数（不含首次）。0 表示不重试 */
    @Value("${app.ai.retries:2}")
    private int retries;

    /** 是否默认对结构化任务开启 JSON 模式 */
    @Value("${app.ai.json-mode:true}")
    private boolean jsonModeEnabled;

    // === 轻量级 ===
    @Value("${app.ai.light.model:${app.ai.default-model}}")
    private String lightModel;

    @Value("${app.ai.light.max-tokens:1024}")
    private int lightMaxTokens;

    @Value("${app.ai.light.temperature:0.7}")
    private double lightTemperature;

    @Value("${app.ai.light.timeout:${app.ai.default-timeout}}")
    private int lightTimeout;

    // === 标准级 ===
    @Value("${app.ai.standard.model:${app.ai.default-model}}")
    private String standardModel;

    @Value("${app.ai.standard.max-tokens:2048}")
    private int standardMaxTokens;

    @Value("${app.ai.standard.temperature:0.7}")
    private double standardTemperature;

    @Value("${app.ai.standard.timeout:${app.ai.default-timeout}}")
    private int standardTimeout;

    // === 高能力 ===
    @Value("${app.ai.heavy.model:${app.ai.default-model}}")
    private String heavyModel;

    @Value("${app.ai.heavy.max-tokens:4096}")
    private int heavyMaxTokens;

    /** 出卷需要稳定，温度比对话低一些 */
    @Value("${app.ai.heavy.temperature:0.6}")
    private double heavyTemperature;

    @Value("${app.ai.heavy.timeout:300}")
    private int heavyTimeout;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 任务级别 */
    public enum TaskLevel {
        LIGHT, STANDARD, HEAVY
    }

    /** 模型调用结果 */
    @Data
    public static class LlmResult {
        private boolean success;
        private String content;
        private String error;
        private String usedModel;
        private long elapsedMs;
        private int attempts;

        public static LlmResult ok(String content, String model, long elapsedMs, int attempts) {
            LlmResult r = new LlmResult();
            r.success = true;
            r.content = content;
            r.usedModel = model;
            r.elapsedMs = elapsedMs;
            r.attempts = attempts;
            return r;
        }

        public static LlmResult fail(String error) {
            LlmResult r = new LlmResult();
            r.success = false;
            r.error = error;
            return r;
        }
    }

    /**
     * 普通调用。
     */
    public LlmResult call(TaskLevel level, List<Map<String, String>> messages, String systemPrompt) {
        return call(level, messages, systemPrompt, false);
    }

    public LlmResult call(TaskLevel level, String systemPrompt, String userMessage) {
        Map<String, String> userMsg = new HashMap<>();
        userMsg.put("role", "user");
        userMsg.put("content", userMessage);
        return call(level, List.of(userMsg), systemPrompt);
    }

    /**
     * 结构化输出调用：强制模型返回 JSON 对象。
     *
     * <p>出卷、出答案这类任务只要模型多说一句「好的，以下是…」，整批就要重新生成。
     * 开 JSON 模式能显著降低这种概率。
     *
     * <p>并非所有模型/网关都支持该参数，收到 400 时自动降级一次不带该参数的重试。
     */
    public LlmResult callJson(TaskLevel level, List<Map<String, String>> messages, String systemPrompt) {
        return call(level, messages, systemPrompt, jsonModeEnabled);
    }

    private LlmResult call(TaskLevel level, List<Map<String, String>> messages,
                           String systemPrompt, boolean jsonMode) {
        if (!enabled) {
            return LlmResult.fail("AI 功能未启用：请在环境变量中设置 AI_ENABLED=true");
        }
        // 不强制要求 key：本地 Ollama、内网网关本来就不需要鉴权，
        // 硬拦会把原本能跑的环境直接判死。真的缺 key 时，401 会由 translateError 说清楚。
        if (defaultApiKey == null || defaultApiKey.isBlank() || defaultApiKey.startsWith("${")) {
            log.warn("未配置 AI_API_KEY，将以无鉴权方式调用；若服务端要求鉴权，会返回 401");
        }

        ModelConfig config = resolveConfig(level);
        log.info("LLM路由: level={}, model={}, maxTokens={}, temperature={}, jsonMode={}",
                level, config.model, config.maxTokens, config.temperature, jsonMode);

        long start = System.currentTimeMillis();
        int attempts = Math.max(1, retries + 1);
        String lastError = null;
        boolean useJson = jsonMode;

        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                String content = callOnce(config, messages, systemPrompt, useJson);
                long elapsed = System.currentTimeMillis() - start;
                log.info("LLM调用成功: level={}, model={}, attempt={}, elapsed={}ms, contentLen={}",
                        level, config.model, attempt, elapsed, content.length());
                return LlmResult.ok(content, config.model, elapsed, attempt);

            } catch (BusinessException e) {
                // 业务异常（如返回为空）不重试，重试也是同样结果
                lastError = e.getMessage();
                log.warn("LLM调用业务异常: level={}, attempt={}, error={}", level, attempt, lastError);
                return LlmResult.fail(lastError);

            } catch (Exception e) {
                lastError = translateError(e);
                boolean retryable = isRetryable(e);

                if (!retryable || attempt == attempts) {
                    log.error("LLM调用失败: level={}, model={}, attempt={}, retryable={}",
                            level, config.model, attempt, retryable, e);
                    break;
                }

                long backoff = backoffMillis(attempt);
                log.warn("LLM调用失败将重试: level={}, attempt={}/{}, {}ms后重试, 原因={}",
                        level, attempt, attempts, backoff, lastError);
                sleepQuietly(backoff);
            }
        }

        return LlmResult.fail(lastError != null ? lastError : "AI 服务调用失败");
    }

    /**
     * 单次调用。JSON 模式被拒（400）时，在本次调用内降级为普通模式再试一次。
     *
     * <p>把降级放在这里而不是重试循环里，是为了不污染重试预算——
     * 否则「降级一次」会被算作一次失败重试，等于模型不支持 JSON 时少了一次真正的重试机会。
     */
    private String callOnce(ModelConfig config, List<Map<String, String>> messages,
                            String systemPrompt, boolean jsonMode) throws Exception {
        try {
            return doCall(config, messages, systemPrompt, jsonMode);
        } catch (Exception e) {
            if (jsonMode && isBadRequest(e)) {
                log.warn("模型不支持 JSON 模式（{}），降级为普通模式重试", e.getMessage());
                return doCall(config, messages, systemPrompt, false);
            }
            throw e;
        }
    }

    /**
     * 429、5xx、超时/连接中断都值得重试；4xx（除 429）重试没有意义。
     */
    static boolean isRetryable(Exception e) {
        if (e instanceof ResourceAccessException) {
            return true;
        }
        if (e instanceof HttpServerErrorException) {
            return true;
        }
        if (e instanceof HttpClientErrorException clientError) {
            return clientError.getStatusCode().value() == 429;
        }
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return msg.contains("timed out") || msg.contains("timeout")
                || msg.contains("connection reset") || msg.contains("broken pipe");
    }

    static boolean isBadRequest(Exception e) {
        return e instanceof HttpClientErrorException clientError
                && clientError.getStatusCode().value() == 400;
    }

    /** 指数退避：0.8s、1.6s、3.2s……上限 4s */
    static long backoffMillis(int attempt) {
        return Math.min(4000L, 800L * (1L << Math.min(attempt - 1, 3)));
    }

    /**
     * 把底层异常翻译成用户能照着处理的提示。
     *
     * <p>直接抛 "AI服务调用失败: 401 Unauthorized" 对使用者毫无帮助，
     * 他不知道是自己 key 错了、模型没开通，还是余额不足。
     */
    static String translateError(Exception e) {
        if (e instanceof HttpClientErrorException clientError) {
            int code = clientError.getStatusCode().value();
            String body = clientError.getResponseBodyAsString();
            return switch (code) {
                case 400 -> "AI 服务拒绝请求（400）" + extractMessage(body)
                        + "，可能是模型名称不正确或该模型不支持当前参数";
                case 401 -> "AI 服务认证失败（401）：请检查 AI_API_KEY 是否正确、是否已过期";
                case 403 -> "AI 服务无权访问（403）：请确认该模型已在控制台开通";
                case 404 -> "AI 接口地址不存在（404）：请检查 AI_API_URL 是否填写正确";
                case 429 -> "AI 服务触发限流（429）：请稍后重试或降低调用频率";
                default -> {
                    if (code == 402 || body != null && (body.contains("quota") || body.contains("余额"))) {
                        yield "AI 服务额度不足：请检查账户余额或免费额度是否用尽";
                    }
                    yield "AI 服务返回错误（" + code + "）" + extractMessage(body);
                }
            };
        }
        if (e instanceof HttpServerErrorException) {
            return "AI 服务暂时不可用（5xx），请稍后重试";
        }
        if (e instanceof ResourceAccessException) {
            return "AI 服务连接超时，可能是网络不稳定或模型响应过慢，请稍后重试";
        }
        return "AI 服务调用失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
    }

    /** 从错误响应体里抠出上游给的可读信息，截断避免刷屏 */
    private static String extractMessage(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        String trimmed = body.trim();
        int idx = trimmed.indexOf("\"message\"");
        if (idx > 0) {
            String rest = trimmed.substring(idx + 9);
            int start = rest.indexOf('"');
            int end = rest.indexOf('"', start + 1);
            if (start >= 0 && end > start) {
                String msg = rest.substring(start + 1, end);
                return "：" + (msg.length() > 120 ? msg.substring(0, 120) + "…" : msg);
            }
        }
        return "";
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** 当前级别使用的模型名，用于状态展示（不泄露 key） */
    public String modelName(TaskLevel level) {
        if (!enabled) {
            return "未配置";
        }
        ModelConfig config = resolveConfig(level);
        return config.model == null || config.model.isBlank() ? "未配置" : config.model;
    }

    // ==================== 内部方法 ====================

    private ModelConfig resolveConfig(TaskLevel level) {
        ModelConfig config = new ModelConfig();
        config.apiUrl = defaultApiUrl;
        config.apiKey = defaultApiKey;

        switch (level) {
            case LIGHT -> {
                config.model = isEmpty(lightModel) ? defaultModel : lightModel;
                config.maxTokens = lightMaxTokens;
                config.temperature = lightTemperature;
                config.timeout = lightTimeout > 0 ? lightTimeout : defaultTimeout;
            }
            case STANDARD -> {
                config.model = isEmpty(standardModel) ? defaultModel : standardModel;
                config.maxTokens = standardMaxTokens;
                config.temperature = standardTemperature;
                config.timeout = standardTimeout > 0 ? standardTimeout : defaultTimeout;
            }
            case HEAVY -> {
                config.model = isEmpty(heavyModel) ? defaultModel : heavyModel;
                config.maxTokens = heavyMaxTokens;
                config.temperature = heavyTemperature;
                config.timeout = heavyTimeout > 0 ? heavyTimeout : defaultTimeout;
            }
        }
        return config;
    }

    private String doCall(ModelConfig config, List<Map<String, String>> messages,
                          String systemPrompt, boolean jsonMode) throws Exception {
        List<Map<String, String>> allMessages = new ArrayList<>();

        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            Map<String, String> sysMsg = new HashMap<>();
            sysMsg.put("role", "system");
            sysMsg.put("content", systemPrompt);
            allMessages.add(sysMsg);
        }

        int start = Math.max(0, messages.size() - 20);
        allMessages.addAll(messages.subList(start, messages.size()));

        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("model", config.model);
        requestBody.put("max_tokens", config.maxTokens);
        requestBody.put("temperature", config.temperature);
        requestBody.put("messages", allMessages);

        if (jsonMode) {
            requestBody.put("response_format", Map.of("type", "json_object"));
        }

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(15000);
        factory.setReadTimeout(config.timeout * 1000);
        RestTemplate restTemplate = new RestTemplate(factory);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(config.apiKey);

        HttpEntity<String> entity = new HttpEntity<>(objectMapper.writeValueAsString(requestBody), headers);

        ResponseEntity<String> response = restTemplate.exchange(
                config.apiUrl, HttpMethod.POST, entity, String.class);

        JsonNode root = objectMapper.readTree(response.getBody());

        // 记录 token 用量：出卷是重活，成本要看得见
        JsonNode usage = root.path("usage");
        if (!usage.isMissingNode()) {
            log.info("LLM用量: prompt={}, completion={}, total={}",
                    usage.path("prompt_tokens").asInt(0),
                    usage.path("completion_tokens").asInt(0),
                    usage.path("total_tokens").asInt(0));
        }

        JsonNode msgNode = root.path("choices").path(0).path("message");
        String content = msgNode.path("content").asText("");

        if (content == null || content.isBlank()) {
            // 思维链模型（如 qwen3 本地版）有时只把结果写进 reasoning，content 为空。
            // 直接取 reasoning 当正文会让解析层拿到一堆散文；但完全不用又会把能跑的环境判死。
            // 折中：只有当 reasoning 里确实含 JSON 结构时才采用，否则如实报错。
            String reasoning = msgNode.path("reasoning").asText("");
            if (looksLikeStructured(reasoning)) {
                log.warn("content 为空，改用 reasoning 中的结构化内容（长度 {}）", reasoning.length());
                return reasoning;
            }
            String finishReason = root.path("choices").path(0).path("finish_reason").asText("");
            throw new BusinessException("AI 返回内容为空"
                    + (finishReason.isEmpty() ? "" : "（finish_reason=" + finishReason + "）")
                    + "，可能是 max_tokens 过小或模型不支持该参数");
        }

        return content;
    }

    /** reasoning 里是否含有可用的结构化答案（JSON 对象或数组） */
    static boolean looksLikeStructured(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return (text.contains("{") && text.contains("}"))
                || (text.contains("[") && text.contains("]"));
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean isEmpty(String s) {
        return s == null || s.isEmpty() || s.startsWith("${");
    }

    @Data
    private static class ModelConfig {
        private String model;
        private String apiUrl;
        private String apiKey;
        private int maxTokens;
        private double temperature;
        private int timeout;
    }
}
