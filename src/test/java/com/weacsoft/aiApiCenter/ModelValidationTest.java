package com.weacsoft.aiApiCenter;

import com.weacsoft.aiApiCenter.app.service.ModelValidation;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * W180b：模型清单结构化校验（{@link ModelValidation}）单元测试。
 * <p>
 * 照参考站 cleanModel/cleanField 口径：id 必填、contextWindow/maxTokens 整数&gt;0、
 * input 只留 text/image、id 不重复、最多 500 条。
 */
class ModelValidationTest {

    private static Map<String, Object> model(String id, Object ctx, Object max, Object input) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("contextWindow", ctx);
        m.put("maxTokens", max);
        m.put("input", input);
        return m;
    }

    @Test
    void nullAndEmptyAreValid() {
        assertTrue(ModelValidation.validate(null).isEmpty());
        assertTrue(ModelValidation.validate(List.of()).isEmpty());
    }

    @Test
    void validStructuredModelPasses() {
        List<String> errors = ModelValidation.validate(List.of(
                model("qwen3.8-27b", 1048576, 8192, List.of("text", "image"))));
        assertTrue(errors.isEmpty(), () -> "expected no errors, got " + errors);
    }

    @Test
    void blankIdRejected() {
        List<String> errors = ModelValidation.validate(List.of(model("", 1, 1, List.of("text"))));
        assertFalse(errors.isEmpty());
        assertTrue(errors.get(0).contains("id 必填"));
    }

    @Test
    void duplicateIdRejected() {
        List<String> errors = ModelValidation.validate(List.of(
                model("dup", 1, 1, List.of("text")),
                model("dup", 1, 1, List.of("text"))));
        assertTrue(errors.stream().anyMatch(e -> e.contains("重复")), () -> "expected duplicate error, got " + errors);
    }

    @Test
    void nonPositiveContextWindowRejected() {
        List<String> errors = ModelValidation.validate(List.of(model("m", 0, 1, List.of("text"))));
        assertTrue(errors.stream().anyMatch(e -> e.contains("contextWindow")), () -> "got " + errors);
    }

    @Test
    void nonIntegerMaxTokensRejected() {
        List<String> errors = ModelValidation.validate(List.of(model("m", 1, "abc", List.of("text"))));
        assertTrue(errors.stream().anyMatch(e -> e.contains("maxTokens")), () -> "got " + errors);
    }

    @Test
    void invalidInputRejected() {
        List<String> errors = ModelValidation.validate(List.of(model("m", 1, 1, List.of("audio"))));
        assertTrue(errors.stream().anyMatch(e -> e.contains("input")), () -> "got " + errors);
    }

    @Test
    void overMaxModelsRejected() {
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i <= ModelValidation.MAX_MODELS; i++) {
            many.add(model("m" + i, 1, 1, List.of("text")));
        }
        List<String> errors = ModelValidation.validate(many);
        assertTrue(errors.stream().anyMatch(e -> e.contains("最多")), () -> "got " + errors);
    }

    @Test
    void normalizeDropsBlankAndJoinsInputs() {
        List<Map<String, Object>> norm = ModelValidation.normalize(List.of(
                model("  keep-me  ", 1, 1, List.of("Text", "image", "audio")),
                model("", 1, 1, List.of("text"))));
        assertEquals(1, norm.size());
        assertEquals("keep-me", norm.get(0).get("id"));
        assertEquals("text,image", norm.get(0).get("input"));
    }
}