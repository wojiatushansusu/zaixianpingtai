package com.exam.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * 出卷辅助逻辑：题干指纹（判重）与期望题数解析。
 */
class AiPaperGeneratorHelpersTest {

    // ==================== 指纹 ====================

    @Test
    @DisplayName("标点与空格不同但内容相同 → 认为重复")
    void fingerprintIgnoresPunctuation() {
        String a = AiPaperGeneratorHelpersTest.fingerprint("Java 中 String 是不可变的吗？");
        String b = AiPaperGeneratorHelpersTest.fingerprint("Java中String是不可变的吗");
        assertEquals(a, b);
    }

    @Test
    @DisplayName("全角标点同样被忽略")
    void fingerprintIgnoresFullWidthPunctuation() {
        String a = AiPaperGeneratorHelpersTest.fingerprint("以下哪个是质数：2、3、4？");
        String b = AiPaperGeneratorHelpersTest.fingerprint("以下哪个是质数234");
        assertEquals(a, b);
    }

    @Test
    @DisplayName("不同题目不会被误判为重复")
    void differentQuestionsNotEqual() {
        assertNotEquals(
                AiPaperGeneratorHelpersTest.fingerprint("HTTP 与 HTTPS 的区别是什么"),
                AiPaperGeneratorHelpersTest.fingerprint("TCP 与 UDP 的区别是什么"));
    }

    @Test
    @DisplayName("空内容返回空串，调用方可直接过滤")
    void emptyContent() {
        assertEquals("", AiPaperGeneratorHelpersTest.fingerprint(null));
        assertEquals("", AiPaperGeneratorHelpersTest.fingerprint(""));
    }

    // ==================== 期望题数 ====================

    @Test
    @DisplayName("从自然语言里读出题数")
    void parseCount() {
        assertEquals(10, AiPaperGeneratorSpecTest.parse("生成10道Java题"));
        assertEquals(5, AiPaperGeneratorSpecTest.parse("出5题判断题"));
        assertEquals(20, AiPaperGeneratorSpecTest.parse("我要20个题目，难度中等"));
    }

    @Test
    @DisplayName("没说数量时返回 0（不核对）")
    void parseCountAbsent() {
        assertEquals(0, AiPaperGeneratorSpecTest.parse("帮我出点题，难度中等"));
        assertEquals(0, AiPaperGeneratorSpecTest.parse(null));
    }

    @Test
    @DisplayName("出现多个数字时取最大的那个")
    void parseCountMultiple() {
        assertEquals(10, AiPaperGeneratorSpecTest.parse("先出10道，如果不够再补5道"));
    }

    // ==================== 测试辅助 ====================

    private static String fingerprint(String content) {
        return AiPaperGeneratorSpecTest.fingerprint(content);
    }

    /** 包一层，避免和被测类的静态方法同名混淆 */
    private static final class AiPaperGeneratorSpecTest {
        static int parse(String prompt) {
            return AiPaperGeneratorService.parseExpectedCount(prompt);
        }

        static String fingerprint(String content) {
            return AiPaperGeneratorService.fingerprint(content);
        }
    }
}
