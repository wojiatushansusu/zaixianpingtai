package com.exam.service;

import com.exam.service.LlmRouter.LlmResult;
import com.exam.service.LlmRouter.TaskLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 助手：错题讲解与学习问答。
 *
 * <p>前端一直是好的（抽屉、消息流、题目讲解入口都在），后端却从来没有这个控制器——
 * `SecurityConfig` 里连 `/ai-assistant/**` 的放行规则都写好了，只缺实现。
 * 结果就是学生点「AI 讲解」时请求 404，界面上只会显示"服务异常"。
 *
 * <p>这里只做两件确定能做好、也最常用的事：
 * <ol>
 *   <li><b>讲题</b>——给题目、选项、正确答案、学生作答，让模型讲清"为什么"</li>
 *   <li><b>问答</b>——把对话历史转给模型</li>
 * </ol>
 * 「自然语言指令」（查题库、看成绩）需要意图识别 + 权限边界，暂不在此实现，
 * 明确回一句「该功能暂未开放」，而不是假装听不懂。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiAssistantService {

    /** 单轮最多带多少条历史，防止把上下文撑爆 */
    private static final int MAX_HISTORY = 10;

    /** 回答长度上限（提示词约束，不是硬截断） */
    private static final int ANSWER_WORD_LIMIT = 250;

    private final LlmRouter llmRouter;

    /**
     * 状态：前端据此显示「已就绪 / 未启用」。
     */
    public Map<String, Object> status() {
        Map<String, Object> map = new HashMap<>();
        map.put("enabled", llmRouter.isEnabled());
        map.put("provider", llmRouter.modelName(TaskLevel.STANDARD));
        return map;
    }

    /**
     * 对话。
     *
     * @param messages        历史消息（role/content），可为空
     * @param systemPrompt    调用方指定的系统提示词，可为空
     * @param questionContext 题目上下文，非空时按"讲题"处理
     */
    public String chat(List<Map<String, String>> messages,
                       String systemPrompt,
                       Map<String, Object> questionContext) {

        if (!llmRouter.isEnabled()) {
            return "AI 功能尚未启用。请管理员在服务器环境变量中配置 AI_ENABLED=true 与 AI_API_KEY。";
        }

        String system = (systemPrompt != null && !systemPrompt.isBlank())
                ? systemPrompt
                : defaultSystemPrompt();

        List<Map<String, String>> payload = new ArrayList<>();

        if (questionContext != null && !questionContext.isEmpty()) {
            payload.add(userMessage(buildExplainPrompt(questionContext)));
        } else if (messages != null && !messages.isEmpty()) {
            int from = Math.max(0, messages.size() - MAX_HISTORY);
            for (Map<String, String> m : messages.subList(from, messages.size())) {
                String role = m.get("role");
                String content = m.get("content");
                if (content == null || content.isBlank()) {
                    continue;
                }
                if (!"assistant".equals(role)) {
                    role = "user";
                }
                payload.add(userMessage(content, role));
            }
        }

        if (payload.isEmpty()) {
            return "请先输入问题，或从错题本里点一道题让我讲。";
        }

        LlmResult result = llmRouter.call(TaskLevel.STANDARD, payload, system);
        if (!result.isSuccess()) {
            log.warn("AI 助手调用失败: {}", result.getError());
            return "抱歉，暂时无法回答：" + result.getError();
        }
        return result.getContent();
    }

    /**
     * 指令类请求：如实告知未开放。
     *
     * <p>不返回 404，也不假装解析成功——前端会把它当普通回答展示给用户，
     * 这样至少话是通的，不会出现"点了没反应"。
     */
    public Map<String, Object> command(String message) {
        Map<String, Object> map = new HashMap<>();
        map.put("isCommand", false);
        map.put("intent", "unknown");
        map.put("params", Map.of());
        map.put("reply", "指令功能暂未开放。可以直接问我学科问题，或在错题本里选一道题让我讲解。");
        log.debug("收到未支持的指令请求: {}", message);
        return map;
    }

    private String defaultSystemPrompt() {
        return """
                你是一位耐心、准确的学科老师，正在帮助学生理解题目。
                要求：
                1. 先给结论，再讲原因
                2. 指出这道题考的是哪个知识点
                3. 如果学生答错了，说明他可能误入的思路
                4. 不要编造题干里没有的信息
                5. 回答控制在 %d 字以内，用中文
                """.formatted(ANSWER_WORD_LIMIT);
    }

    /**
     * 把题目上下文拼成一段自然语言。
     *
     * <p>不用 JSON 是有意为之：讲题需要模型"读懂"题目，JSON 反而增加它跑偏的机会。
     */
    private String buildExplainPrompt(Map<String, Object> ctx) {
        StringBuilder sb = new StringBuilder("请帮我讲解这道题。\n\n");
        sb.append("题目：").append(str(ctx.get("content"))).append("\n");

        Object options = ctx.get("options");
        if (options instanceof List<?> list && !list.isEmpty()) {
            sb.append("选项：\n");
            for (Object o : list) {
                sb.append("  ").append(str(o)).append("\n");
            }
        }

        String correct = str(ctx.get("correctAnswer"));
        if (!correct.isBlank()) {
            sb.append("正确答案：").append(correct).append("\n");
        }

        String student = str(ctx.get("studentAnswer"));
        if (!student.isBlank()) {
            sb.append("我的作答：").append(student).append("\n");
        }

        String analysis = str(ctx.get("analysis"));
        if (!analysis.isBlank()) {
            sb.append("原有解析（可参考，但不要照抄）：").append(analysis).append("\n");
        }

        sb.append("\n请说明：这道题考什么、为什么选这个答案、其他选项错在哪");
        if (!student.isBlank() && !student.equals(correct)) {
            sb.append("、我为什么会选错");
        }
        sb.append("。");
        return sb.toString();
    }

    private Map<String, String> userMessage(String content) {
        return userMessage(content, "user");
    }

    private Map<String, String> userMessage(String content, String role) {
        Map<String, String> msg = new HashMap<>();
        msg.put("role", role);
        msg.put("content", content);
        return msg;
    }

    private String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
