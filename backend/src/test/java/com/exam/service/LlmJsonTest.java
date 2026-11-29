package com.exam.service;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 模型输出解析的容错测试。
 *
 * 这类失败很贵：一次解析不成功 = 一次完整调用白花 + 重试再花一次。
 */
class LlmJsonTest {

    @Test
    @DisplayName("干净的 JSON 直接可解析")
    void plainObject() {
        JsonNode node = LlmJson.extractObject("{\"title\":\"测试\",\"questions\":[]}");
        assertNotNull(node);
        assertEquals("测试", node.path("title").asText());
    }

    @Test
    @DisplayName("```json 代码块包裹")
    void fencedJson() {
        String text = "```json\n{\"title\":\"试卷\",\"questions\":[]}\n```";
        assertEquals("试卷", LlmJson.extractObject(text).path("title").asText());
    }

    @Test
    @DisplayName("前后带说明文字")
    void proseAroundJson() {
        String text = "好的，以下是生成的题目：\n{\"title\":\"A\",\"questions\":[]}\n希望对你有帮助。";
        assertEquals("A", LlmJson.extractObject(text).path("title").asText());
    }

    @Test
    @DisplayName("题干里含大括号也不会截错")
    void bracesInsideString() {
        String text = "{\"content\":\"请分析 {x} 的含义\",\"n\":1}";
        JsonNode node = LlmJson.extractObject(text);
        assertNotNull(node);
        assertEquals("请分析 {x} 的含义", node.path("content").asText());
        assertEquals(1, node.path("n").asInt());
    }

    @Test
    @DisplayName("JSON 后面还有一段说明，仍取第一个完整对象")
    void trailingProseWithBraces() {
        String text = "{\"a\":1}\n注意：字段 {b} 可以省略";
        JsonNode node = LlmJson.extractObject(text);
        assertNotNull(node);
        assertEquals(1, node.path("a").asInt());
    }

    @Test
    @DisplayName("数组同样能抠出来")
    void array() {
        JsonNode node = LlmJson.extractArray("作答如下：[\"A\",\"B,C\",\"A\"] 完毕");
        assertNotNull(node);
        assertEquals(3, node.size());
        assertEquals("B,C", node.get(1).asText());
    }

    @Test
    @DisplayName("根本没有 JSON 时返回 null，不抛异常")
    void noJson() {
        assertNull(LlmJson.extractObject("抱歉，我无法完成这个请求。"));
        assertNull(LlmJson.extractObject(null));
    }

    @Test
    @DisplayName("括号不配对时返回 null")
    void unbalanced() {
        assertNull(LlmJson.extractObject("{\"a\":1"));
    }
}
