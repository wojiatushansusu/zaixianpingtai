package com.exam.service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 把模型给的答案归一化成系统认的写法。
 *
 * <p>提示词里要求「单选一个字母、多选 A,B、判断 A/B」，但模型经常写成：
 * <pre>
 *   单选：a / 选项A / （A） / A.
 *   多选：AC / a,c / A、C / A和C
 *   判断：true / false / 正确 / 错误 / T / F / 1 / 0 / √ / ×
 * </pre>
 *
 * <p>归一化之前，这些全都过不了结构校验，被当成「格式错误」剔除——
 * 题目本身可能是对的，token 白花，还要重新生成一次。
 *
 * <p>归一化只解决"写法"，不解决"对错"。答案对不对仍由
 * {@link AnswerSelfCheckService} 用重答比对来筛。
 */
public final class AiAnswerNormalizer {

    /** 判断题的两种答案写法 */
    private static final String JUDGE_TRUE = "A";
    private static final String JUDGE_FALSE = "B";

    private static final List<String> OPTION_LETTERS = List.of("A", "B", "C", "D");

    private static final Set<String> TRUE_WORDS = Set.of(
            "TRUE", "T", "1", "A", "正确", "对", "是", "√", "YES", "Y");
    private static final Set<String> FALSE_WORDS = Set.of(
            "FALSE", "F", "0", "B", "错误", "错", "否", "×", "NO", "N");

    private AiAnswerNormalizer() {
    }

    /**
     * 归一化答案。
     *
     * @param type 题型（1 单选 / 2 多选 / 3 判断）
     * @param raw  模型给的答案原文
     * @return 归一化后的答案；无法识别时返回 null
     */
    public static String normalize(int type, String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return null;
        }

        return switch (type) {
            case 3 -> normalizeJudge(text);
            case 2 -> normalizeMulti(text);
            default -> normalizeSingle(text);
        };
    }

    /** 单选：只接受恰好一个选项字母 */
    private static String normalizeSingle(String text) {
        Set<String> letters = collectLetters(text);
        return letters.size() == 1 ? letters.iterator().next() : null;
    }

    /** 多选：收集全部选项字母，去重排序 */
    private static String normalizeMulti(String text) {
        Set<String> letters = collectLetters(text);
        if (letters.size() < 2) {
            // 多选题只有一个答案，基本可以确定模型答错了或题型标错，交给校验器剔除
            return null;
        }
        return String.join(",", letters);
    }

    private static String normalizeJudge(String text) {
        String key = text.toUpperCase(Locale.ROOT)
                .replaceAll("[\\s\"'。.，,：:；;（）()\\[\\]]", "");
        if (TRUE_WORDS.contains(key)) {
            return JUDGE_TRUE;
        }
        if (FALSE_WORDS.contains(key)) {
            return JUDGE_FALSE;
        }
        // "答案：正确" 这类带前缀的写法，退而求其次在整串里找关键词
        if (key.contains("正确") || key.contains("对")) {
            return JUDGE_TRUE;
        }
        if (key.contains("错误") || key.contains("错")) {
            return JUDGE_FALSE;
        }
        return null;
    }

    /**
     * 从任意文本里提取 A-D 字母，按字母序去重。
     * 兼容全角字母（Ａ）与中文顿号、逗号、和、/。
     */
    static Set<String> collectLetters(String text) {
        String normalized = text.toUpperCase(Locale.ROOT)
                // 全角转半角
                .replace('Ａ', 'A').replace('Ｃ', 'C').replace('Ｄ', 'D')
                .replace('Ｂ', 'B');

        Set<String> found = new LinkedHashSet<>();
        for (char c : normalized.toCharArray()) {
            if (c >= 'A' && c <= 'D') {
                found.add(String.valueOf(c));
            }
        }
        // 按固定顺序输出，避免 "C,A" 与 "A,C" 两种写法
        Set<String> ordered = new LinkedHashSet<>();
        for (String letter : OPTION_LETTERS) {
            if (found.contains(letter)) {
                ordered.add(letter);
            }
        }
        return ordered;
    }
}
