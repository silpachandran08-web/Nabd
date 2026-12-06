package com.nabd.hms.specialty;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** CLN-044: Docker-free checks of the schema subset, using the shapes the seeded profile field sets use. */
class FieldSchemaValidatorTest {

    private static Map<String, Object> obj(Map<String, Object> props) {
        return Map.of("type", "object", "additionalProperties", false, "properties", props);
    }

    private static List<FieldSchemaValidator.Violation> v(Map<String, Object> schema, Object value) {
        return FieldSchemaValidator.validate(schema, value, "/values");
    }

    @Test
    void ortho_enum_rejectsMiddleAtTheFieldPath() {
        Map<String, Object> s = obj(Map.of("injury_side", Map.of("type", "string", "enum", List.of("left", "right"))));
        assertThat(v(s, Map.of("injury_side", "left"))).isEmpty();
        assertThat(v(s, Map.of("injury_side", "middle"))).extracting(FieldSchemaValidator.Violation::path).containsExactly("/values/injury_side");
    }

    @Test
    void derm_freeTextLengthAndUnknownField() {
        Map<String, Object> s = obj(Map.of("distribution", Map.of("type", "string", "maxLength", 5)));
        assertThat(v(s, Map.of("distribution", "face"))).isEmpty();
        assertThat(v(s, Map.of("distribution", "too long"))).hasSize(1);
        assertThat(v(s, Map.of("other", "x"))).extracting(FieldSchemaValidator.Violation::path).containsExactly("/values/other");
    }

    @Test
    void gyn_lmpMustBeARealDate() {
        Map<String, Object> s = obj(Map.of("lmp", Map.of("type", "string", "format", "date")));
        assertThat(v(s, Map.of("lmp", "2026-02-28"))).isEmpty();
        assertThat(v(s, Map.of("lmp", "2026-02-30"))).hasSize(1);
        assertThat(v(s, Map.of("lmp", 5))).hasSize(1);
    }
}
