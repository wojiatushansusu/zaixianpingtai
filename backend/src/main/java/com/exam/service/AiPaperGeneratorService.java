package com.exam.service;

import com.exam.common.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AI 试卷生成服务。
 *
 * <p>一次生成要走四道关，缺一道就会让错误答案进试卷：
 * <ol>
 *   <li><b>解析</b>——模型输出常带废话，靠 {@link LlmJson} 按括号配对截取</li>
 *   <li><b>归一化</b>——把 true/正确/AC 这类写法转成系统认的格式，
 *       否则会被当成"格式错误"整题剔除（{@link AiAnswerNormalizer}）</li>
 *   <li><b>去重</b>——同批内重复、与已有题库重复，都要挡掉</li>
 *   <li><b>结构校验</b>——选项缺失、答案指向不存在的选项（{@link AiQuestionValidator}）</li>
 * </ol>
 * 过完这四关，还有一道语义自检 {@link AnswerSelfCheckService}：让模型重做一遍比对答案。
 *
 * <p>任何一道关口的剔除都会被记录下来，返回给前端时明确告知「要 10 道、实际合格 7 道」，
 * 而不是悄悄按 7 道出卷——学生拿到的卷子少了两题，比报错更糟。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiPaperGeneratorService {

    /** 最多生成次数：一次不达标时带着约束提示重试一次 */
    private static final int MAX_ATTEMPTS = 2;

    /** 剔除比例低于此值时不再重试，避免为极少数瑕疵多花一次调用 */
    private static final double RETRY_THRESHOLD = 0.25;

    /** 从用户要求里抠「10 道」「5题」这类数量，用于事后核对够不够 */
    private static final Pattern COUNT_PATTERN = Pattern.compile("(\\d+)\\s*(道|题|个)");

    private final LlmRouter llmRouter;
    private final AiQuestionValidator questionValidator;
    private final AnswerSelfCheckService answerSelfCheckService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 兼容旧调用：不与已有题库比对。
     */
    public GenerateResult generatePaper(String prompt, Long studentId) {
        return generatePaper(prompt, studentId, Set.of());
    }

    /**
     * 根据用户要求生成试卷题目（HEAVY 级别）。
     *
     * @param prompt           用户要求，如"生成 10 道 Java 基础单选题"
     * @param studentId        创建者 ID
     * @param existingContents 已有题库的题干指纹集合，用于避免重复出题
     */
    public GenerateResult generatePaper(String prompt, Long studentId, Set<String> existingContents) {
        log.info("开始AI生成试卷: prompt={}, studentId={}, 已有题指纹={}",
                prompt, studentId, existingContents == null ? 0 : existingContents.size());

        if (!llmRouter.isEnabled()) {
            return GenerateResult.fail("AI 功能未启用：请配置 AI_ENABLED=true 与 AI_API_KEY 后重启服务");
        }

        GenerateResult best = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            GenerateResult current = generateOnce(prompt, studentId, existingContents, attempt);

            if (!current.isSuccess()) {
                best = current;
                continue;
            }
            if (best == null || !best.isSuccess() || current.getRejectedCount() < best.getRejectedCount()) {
                best = current;
            }
            if (current.getRejectedCount() == 0 || current.getRejectRatio() <= RETRY_THRESHOLD) {
                break;
            }
            log.warn("第 {} 次生成剔除比例 {}%，进入重试",
                    attempt, Math.round(current.getRejectRatio() * 100));
        }

        if (best == null || !best.isSuccess()) {
            return best != null ? best : GenerateResult.fail("生成失败，请稍后重试");
        }

        // 结构合格只代表格式对；再用重答比对筛一遍语义可疑的题目
        Set<Integer> suspects = answerSelfCheckService.findSuspectIndexes(best.getQuestions());
        best.markSuspects(suspects);
        return best;
    }

    private GenerateResult generateOnce(String prompt, Long studentId,
                                        Set<String> existingContents, int attempt) {
        try {
            String systemPrompt = buildSystemPrompt();
            String userMessage = buildUserMessage(prompt);
            if (attempt > 1) {
                userMessage = userMessage + """

                        上一次生成中有题目未通过校验，本次请务必注意：
                        1. 每个选项都有实际内容，四个选项互不相同
                        2. 单选题的 answer 只有一个字母
                        3. 多选题的 answer 至少包含两个字母
                        4. 判断题的 answer 只能是 A（正确）或 B（错误）
                        5. 不要出现「以上都对」「以上都不对」这类选项
                        """;
            }

            Map<String, String> usrMsg = new HashMap<>();
            usrMsg.put("role", "user");
            usrMsg.put("content", userMessage);

            LlmRouter.LlmResult result = llmRouter.callJson(
                    LlmRouter.TaskLevel.HEAVY,
                    List.of(usrMsg),
                    systemPrompt);

            if (!result.isSuccess()) {
                return GenerateResult.fail(result.getError());
            }

            String response = result.getContent();
            log.info("AI生成试卷完成(第{}次): model={}, elapsed={}ms, contentLen={}",
                    attempt, result.getUsedModel(), result.getElapsedMs(), response.length());

            return parseGeneratedPaper(response, studentId, prompt, existingContents);

        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.error("AI生成试卷失败: prompt={}", prompt, e);
            return GenerateResult.fail("生成失败：" + e.getMessage());
        }
    }

    /**
     * 系统提示词。
     *
     * <p>写提示词的原则：把校验器会拒绝的每一种情况，都在这里提前禁掉。
     * 每拦下一次，就省下一次重试调用的钱。
     */
    private String buildSystemPrompt() {
        return """
                你是资深命题教师，为一场在线考试出题。你的输出会被程序直接解析成试卷，
                格式错一个字符整批作废，所以格式要求高于表达欲。

                【输出格式】
                只输出一个 JSON 对象，不要任何解释、不要 markdown 代码块。
                {
                  "title": "试卷标题（不超过 30 字）",
                  "questions": [
                    {
                      "type": 1,
                      "content": "题干",
                      "optionA": "选项内容", "optionB": "选项内容",
                      "optionC": "选项内容", "optionD": "选项内容",
                      "answer": "A",
                      "analysis": "解析，30-80 字，说明为什么选它、为什么不选其他",
                      "difficulty": 2,
                      "topic": "所属考点"
                    }
                  ]
                }

                【题型规则】
                - type=1 单选：answer 恰好一个字母
                - type=2 多选：answer 为两个及以上字母，逗号分隔，如 "A,C"
                - type=3 判断：optionA 固定为"正确"，optionB 固定为"错误"，answer 只能写 "A" 或 "B"
                - type=4 简答：不要选项字段，answer 写参考答案要点

                【命题质量】
                1. 题干必须自足：脱离上下文也能读懂，不出现"如图所示""见上文"
                2. 四个选项互不相同，长度相近，不出现"以上都对/以上都不对/都不正确"
                3. 干扰项要有迷惑性：来自常见误解，而不是一眼假的凑数项
                4. 正确答案不能靠选项长度、语气或排除法猜出来
                5. 题干不得暗示答案，不得出现"正确答案是"这类字眼
                6. 同一套题内不得出现重复或近似的题目
                7. 不要使用占位符（如"题目内容""选项A"），每个字段都必须是真实内容

                【难度标注】
                difficulty 取 1（简单）/ 2（中等）/ 3（困难），与题目实际难度相符：
                简单＝记忆与直接套用，中等＝理解与简单应用，困难＝综合分析与易错辨析。

                只输出 JSON。
                """;
    }

    private String buildUserMessage(String prompt) {
        return "请根据以下要求生成考试题目：\n" + prompt
                + "\n\n请直接输出 JSON 对象，不要包含任何其他文字。";
    }

    /**
     * 解析模型输出 → 归一化 → 去重 → 结构校验。
     */
    private GenerateResult parseGeneratedPaper(String response, Long studentId,
                                               String prompt, Set<String> existingContents) {
        JsonNode root = LlmJson.extractObject(response);
        if (root == null) {
            log.warn("AI 输出无法解析为 JSON，前 200 字：{}", abbreviate(response));
            return GenerateResult.fail("AI 返回的内容不是有效的 JSON，请重试");
        }

        String title = root.path("title").asText("AI 生成试卷");
        JsonNode questionsNode = root.path("questions");
        if (!questionsNode.isArray() || questionsNode.isEmpty()) {
            return GenerateResult.fail("AI 未返回任何题目，请调整要求后重试");
        }

        List<Map<String, Object>> questions = new ArrayList<>();
        int normalizedCount = 0;
        int duplicateCount = 0;
        Set<String> batchFingerprints = new HashSet<>();
        Set<String> bankFingerprints = existingContents == null ? Set.of() : existingContents;

        for (JsonNode qNode : questionsNode) {
            int type = qNode.path("type").asInt(1);
            String content = qNode.path("content").asText("").trim();
            if (content.isEmpty()) {
                continue;
            }

            // 与已有题库、同批其它题比对，避免重复出题
            String fingerprint = fingerprint(content);
            if (bankFingerprints.contains(fingerprint) || !batchFingerprints.add(fingerprint)) {
                duplicateCount++;
                continue;
            }

            String rawAnswer = qNode.path("answer").asText("");
            String normalized = AiAnswerNormalizer.normalize(type, rawAnswer);
            if (normalized != null && !normalized.equals(rawAnswer)) {
                normalizedCount++;
            }

            Map<String, Object> question = new HashMap<>();
            question.put("type", type);
            question.put("content", content);
            question.put("optionA", text(qNode, "optionA"));
            question.put("optionB", text(qNode, "optionB"));
            question.put("optionC", text(qNode, "optionC"));
            question.put("optionD", text(qNode, "optionD"));
            // 归一化失败时保留原文，交给结构校验剔除并给出可读原因
            question.put("answer", normalized != null ? normalized : rawAnswer);
            question.put("analysis", textOrDefault(qNode, "analysis", "暂无解析"));
            question.put("topic", qNode.path("topic").asText(""));
            question.put("difficulty", clampDifficulty(qNode.path("difficulty").asInt(2)));
            question.put("score", 10);
            question.put("creatorId", studentId);

            questions.add(question);
        }

        if (questions.isEmpty()) {
            return GenerateResult.fail(duplicateCount > 0
                    ? "生成的题目与已有题库重复，请换个考点或要求后重试"
                    : "解析后未获得有效题目");
        }

        AiQuestionValidator.Report report = questionValidator.validate(questions);
        if (report.accepted().isEmpty()) {
            return GenerateResult.fail("AI 生成的题目均未通过校验（选项缺失或答案格式错误），请调整要求后重试");
        }

        GenerateResult result = GenerateResult.success(title, report.accepted(), report);
        result.normalizedCount = normalizedCount;
        result.duplicateCount = duplicateCount;
        result.expectedCount = parseExpectedCount(prompt);
        result.applyShortfallWarning();

        log.info("解析完成: title={}, 合格={}/{}, 归一化={}, 去重={}, 期望={}",
                title, report.accepted().size(), report.total(),
                normalizedCount, duplicateCount, result.expectedCount);

        return result;
    }

    /** 难度只接受 1-3，越界归到中等，避免脏值进库 */
    private int clampDifficulty(int value) {
        return (value >= 1 && value <= 3) ? value : 2;
    }

    /**
     * 题干指纹：去掉空白、标点、大小写差异，用于判重。
     *
     * <p>不追求严格等价，只求「明显是同一道题」能识别出来。
     * 宁可漏判（多一道重复题），也不要误判（把两道不同的题当成重复删掉）。
     */
    static String fingerprint(String content) {
        if (content == null) {
            return "";
        }
        return content.toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\p{Punct}，。！？；：、“”‘’（）【】《》…—]", "");
    }

    /** 从用户要求里读期望题数；读不到返回 0（表示不核对） */
    static int parseExpectedCount(String prompt) {
        if (prompt == null) {
            return 0;
        }
        Matcher m = COUNT_PATTERN.matcher(prompt);
        int max = 0;
        while (m.find()) {
            try {
                max = Math.max(max, Integer.parseInt(m.group(1)));
            } catch (NumberFormatException ignored) {
                // 数字过大直接忽略
            }
        }
        return max;
    }

    private String text(JsonNode node, String field) {
        return textOrDefault(node, field, "");
    }

    private String textOrDefault(JsonNode node, String field, String defaultVal) {
        JsonNode f = node.path(field);
        return f.isMissingNode() || f.isNull() ? defaultVal : f.asText(defaultVal);
    }

    private String abbreviate(String text) {
        if (text == null) return "";
        return text.length() <= 200 ? text : text.substring(0, 200) + "…";
    }

    /**
     * 生成结果封装。
     */
    public static class GenerateResult {
        private boolean success;
        private String title;
        private List<Map<String, Object>> questions;
        private String error;

        /** 本次生成一共返回了多少题（含被剔除的） */
        private int generatedCount;
        /** 被结构校验剔除的题数 */
        private int rejectedCount;
        /** 剔除比例 */
        private double rejectRatio;
        /** 答案写法被归一化的题数 */
        private int normalizedCount;
        /** 因重复被跳过的题数 */
        private int duplicateCount;
        /** 用户要求的题数，0 表示没提数量 */
        private int expectedCount;

        private List<String> warnings = new ArrayList<>();
        private List<Integer> suspectIndexes = List.of();

        public static GenerateResult success(String title,
                                             List<Map<String, Object>> questions,
                                             AiQuestionValidator.Report report) {
            GenerateResult r = new GenerateResult();
            r.success = true;
            r.title = title;
            r.questions = questions;
            r.generatedCount = report.total();
            r.rejectedCount = report.rejected().size();
            r.rejectRatio = report.rejectRatio();
            r.warnings = new ArrayList<>(report.warnings());
            return r;
        }

        public static GenerateResult fail(String error) {
            GenerateResult r = new GenerateResult();
            r.success = false;
            r.error = error;
            return r;
        }

        /**
         * 题目数量不足时明确告知。
         *
         * <p>悄悄按实际数量出卷是最糟的处理方式：学生拿到一张少了两题的卷子，
         * 老师也不知道为什么。
         */
        private void applyShortfallWarning() {
            if (expectedCount > 0 && questions != null && questions.size() < expectedCount) {
                warnings.add("要求生成 " + expectedCount + " 道，实际合格 " + questions.size()
                        + " 道（其余因格式或重复被剔除）");
            }
            if (normalizedCount > 0) {
                warnings.add(normalizedCount + " 道题的答案写法已自动规范化");
            }
            if (duplicateCount > 0) {
                warnings.add(duplicateCount + " 道题因与已有题库重复被跳过");
            }
        }

        /** 记录语义存疑的题目，并把可读提示追加到警告里 */
        public void markSuspects(Set<Integer> indexes) {
            if (indexes == null || indexes.isEmpty()) {
                return;
            }
            this.suspectIndexes = indexes.stream().sorted().toList();
            List<String> merged = new ArrayList<>(warnings);
            String positions = indexes.stream()
                    .sorted()
                    .map(i -> String.valueOf(i + 1))
                    .reduce((a, b) -> a + "、" + b)
                    .orElse("");
            merged.add("第 " + positions + " 题的答案在自检中未能复现，建议人工核验");
            this.warnings = List.copyOf(merged);
            log.warn("答案自检发现 {} 道题存疑：{}", indexes.size(), positions);
        }

        public boolean isSuccess() { return success; }
        public String getTitle() { return title; }
        public List<Map<String, Object>> getQuestions() { return questions; }
        public String getError() { return error; }
        public int getGeneratedCount() { return generatedCount; }
        public int getRejectedCount() { return rejectedCount; }
        public double getRejectRatio() { return rejectRatio; }
        public int getNormalizedCount() { return normalizedCount; }
        public int getDuplicateCount() { return duplicateCount; }
        public int getExpectedCount() { return expectedCount; }
        public List<String> getWarnings() { return warnings; }
        public List<Integer> getSuspectIndexes() { return suspectIndexes; }
    }
}
