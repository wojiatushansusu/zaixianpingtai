package com.exam.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 答案归一化测试。
 *
 * 这些写法都是真实模型会给出的——不归一化就会被结构校验当成"格式错误"整题剔除。
 */
class AiAnswerNormalizerTest {

    private static final int SINGLE = 1;
    private static final int MULTI = 2;
    private static final int JUDGE = 3;

    // ==================== 单选 ====================

    @Test
    @DisplayName("单选：各种写法都归成单个大写字母")
    void singleVariants() {
        assertEquals("A", AiAnswerNormalizer.normalize(SINGLE, "A"));
        assertEquals("A", AiAnswerNormalizer.normalize(SINGLE, "a"));
        assertEquals("A", AiAnswerNormalizer.normalize(SINGLE, "  A  "));
        assertEquals("A", AiAnswerNormalizer.normalize(SINGLE, "答案：A"));
        assertEquals("A", AiAnswerNormalizer.normalize(SINGLE, "（A）"));
        assertEquals("A", AiAnswerNormalizer.normalize(SINGLE, "A."));
        assertEquals("C", AiAnswerNormalizer.normalize(SINGLE, "选项C"));
    }

    @Test
    @DisplayName("单选给了多个字母 → 无法判定，返回 null")
    void singleWithMultipleLetters() {
        assertNull(AiAnswerNormalizer.normalize(SINGLE, "AB"));
        assertNull(AiAnswerNormalizer.normalize(SINGLE, "A,C"));
    }

    @Test
    @DisplayName("单选为空或作答说明 → null")
    void singleEmpty() {
        assertNull(AiAnswerNormalizer.normalize(SINGLE, ""));
        assertNull(AiAnswerNormalizer.normalize(SINGLE, null));
        assertNull(AiAnswerNormalizer.normalize(SINGLE, "以上都不对"));
    }

    // ==================== 多选 ====================

    @Test
    @DisplayName("多选：不同分隔符都归成 A,C 形式")
    void multiVariants() {
        assertEquals("A,C", AiAnswerNormalizer.normalize(MULTI, "AC"));
        assertEquals("A,C", AiAnswerNormalizer.normalize(MULTI, "A,C"));
        assertEquals("A,C", AiAnswerNormalizer.normalize(MULTI, "c,a"));
        assertEquals("A,C", AiAnswerNormalizer.normalize(MULTI, "A、C"));
        assertEquals("A,C", AiAnswerNormalizer.normalize(MULTI, "A和C"));
        assertEquals("A,C", AiAnswerNormalizer.normalize(MULTI, "Ａ，Ｃ"));
    }

    @Test
    @DisplayName("多选顺序无关：C,A 与 A,C 结果一致")
    void multiOrderIrrelevant() {
        assertEquals(AiAnswerNormalizer.normalize(MULTI, "C,A"),
                AiAnswerNormalizer.normalize(MULTI, "A,C"));
    }

    @Test
    @DisplayName("多选只给一个答案 → null（题型或答案有问题）")
    void multiWithSingleLetter() {
        assertNull(AiAnswerNormalizer.normalize(MULTI, "A"));
    }

    // ==================== 判断 ====================

    @Test
    @DisplayName("判断题：各种「正确」写法归成 A")
    void judgeTrueVariants() {
        for (String raw : new String[]{"true", "TRUE", "T", "1", "A", "正确", "对", "是", "√", "答案：正确"}) {
            assertEquals("A", AiAnswerNormalizer.normalize(JUDGE, raw), "原文：" + raw);
        }
    }

    @Test
    @DisplayName("判断题：各种「错误」写法归成 B")
    void judgeFalseVariants() {
        for (String raw : new String[]{"false", "F", "0", "B", "错误", "错", "否", "×", "答案：错误"}) {
            assertEquals("B", AiAnswerNormalizer.normalize(JUDGE, raw), "原文：" + raw);
        }
    }

    @Test
    @DisplayName("判断题无法识别时返回 null")
    void judgeUnknown() {
        assertNull(AiAnswerNormalizer.normalize(JUDGE, "不确定"));
        assertNull(AiAnswerNormalizer.normalize(JUDGE, ""));
    }

    // ==================== 其他 ====================

    @Test
    @DisplayName("英文单词不会被误当成选项答案")
    void englishWordIsNotAnOption() {
        // "BECAUSE" 含 B、C、A 三个选项字母 → 单选要求恰好一个，判为无法识别，
        // 交给结构校验剔除。宁可少一道题，也不能把单词猜成某个选项。
        assertNull(AiAnswerNormalizer.normalize(SINGLE, "BECAUSE"));
    }
}
