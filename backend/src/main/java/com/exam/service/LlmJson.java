package com.exam.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 从模型输出里抠 JSON。
 *
 * <p>大模型的输出是"基本守规矩，但经常多说一句"。实测会遇到：
 * <ul>
 *   <li>前面加一句「好的，以下是生成的题目：」</li>
 *   <li>用 ```json 包起来，或者用 ``` 包起来</li>
 *   <li>结尾再补一句「希望对你有帮助」</li>
 *   <li>一次给了两段 JSON（很少有，但见过）</li>
 * </ul>
 *
 * <p>原来的做法是「去掉首尾代码块标记再 parse」，只要多一句废话就整段失败——
 * 而失败意味着这次调用的 token 全白花，还要重试一次再花一次。
 * 这里改成按括号配对截取，容错度高得多。
 *
 * <p>只做截取，不做"修复"：不补逗号、不猜引号。
 * 与其猜错一个值让错误答案进试卷，不如老老实实报解析失败。
 */
public final class LlmJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private LlmJson() {
    }

    /**
     * 从文本中截取最外层的 JSON 对象。
     *
     * @return 解析成功返回节点；找不到或解析失败返回 null
     */
    public static JsonNode extractObject(String text) {
        String raw = sliceBalanced(text, '{', '}');
        return parse(raw);
    }

    /**
     * 从文本中截取最外层的 JSON 数组。
     *
     * @return 解析成功返回节点；找不到或解析失败返回 null
     */
    public static JsonNode extractArray(String text) {
        String raw = sliceBalanced(text, '[', ']');
        return parse(raw);
    }

    /**
     * 按括号配对截取。
     *
     * <p>用配对而不是「第一个 { 到最后一个 }」，是因为模型有时会在 JSON 之后
     * 再写一段带大括号的说明，那样截出来的字符串无法解析。
     * 这里从第一个开括号开始数，遇到配对闭合就停——保证截到的是一段完整的 JSON。
     */
    static String sliceBalanced(String text, char open, char close) {
        if (text == null) {
            return null;
        }
        int start = text.indexOf(open);
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;

        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\') {
                escaped = true;
                continue;
            }
            if (c == '"') {
                inString = !inString;
                continue;
            }
            // 字符串里的括号不算数，否则题干里出现 "{" 就会把配对搞乱
            if (inString) {
                continue;
            }
            if (c == open) {
                depth++;
            } else if (c == close) {
                depth--;
                if (depth == 0) {
                    return text.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private static JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(raw);
        } catch (Exception e) {
            return null;
        }
    }
}
