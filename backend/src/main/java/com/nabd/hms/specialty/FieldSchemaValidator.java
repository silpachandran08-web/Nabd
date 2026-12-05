package com.nabd.hms.specialty;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * CLN-044: validates a value against the JSON-Schema subset the specialty field sets use (no schema library is a dependency).
 * Keywords: type, enum, required, properties, additionalProperties:false, minimum, maximum, minLength, maxLength, pattern,
 * format:date, items, maxItems. An unknown keyword is ignored, so a schema may carry annotations. Violations carry the
 * JSON-pointer path of the offending value (relative to the validated root).
 */
final class FieldSchemaValidator {

    record Violation(String path, String message) {
    }

    private FieldSchemaValidator() {
    }

    static List<Violation> validate(Map<String, Object> schema, Object value, String path) {
        List<Violation> out = new ArrayList<>();
        check(schema, value, path, out);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void check(Map<String, Object> s, Object v, String path, List<Violation> out) {
        Object type = s.get("type");
        if (type != null && !typeOk((String) type, v)) {
            out.add(new Violation(path, "must be of type " + type));
            return;
        }
        if (s.get("enum") instanceof List<?> allowed && !allowed.contains(v)) {
            out.add(new Violation(path, "must be one of " + allowed));
            return;
        }
        if (v instanceof String str) {
            if (s.get("minLength") instanceof Number n && str.length() < n.intValue()) out.add(new Violation(path, "must be at least " + n + " characters"));
            if (s.get("maxLength") instanceof Number n && str.length() > n.intValue()) out.add(new Violation(path, "must be at most " + n + " characters"));
            if (s.get("pattern") instanceof String p && !Pattern.compile(p).matcher(str).find()) out.add(new Violation(path, "does not match the required pattern"));
            if ("date".equals(s.get("format"))) {
                try {
                    LocalDate.parse(str);
                } catch (DateTimeParseException e) {
                    out.add(new Violation(path, "must be a date (YYYY-MM-DD)"));
                }
            }
        } else if (v instanceof Number num) {
            if (s.get("minimum") instanceof Number n && num.doubleValue() < n.doubleValue()) out.add(new Violation(path, "must be at least " + n));
            if (s.get("maximum") instanceof Number n && num.doubleValue() > n.doubleValue()) out.add(new Violation(path, "must be at most " + n));
        } else if (v instanceof Map<?, ?> obj) {
            Map<String, Object> props = s.get("properties") instanceof Map<?, ?> p ? (Map<String, Object>) p : Map.of();
            if (s.get("required") instanceof List<?> req) {
                for (Object r : req) if (!obj.containsKey(r)) out.add(new Violation(path + "/" + r, "is required"));
            }
            for (Map.Entry<?, ?> e : obj.entrySet()) {
                String key = String.valueOf(e.getKey());
                Object sub = props.get(key);
                if (sub instanceof Map<?, ?> subSchema) check((Map<String, Object>) subSchema, e.getValue(), path + "/" + key, out);
                else if (Boolean.FALSE.equals(s.get("additionalProperties"))) out.add(new Violation(path + "/" + key, "is not a field of this set"));
            }
        } else if (v instanceof List<?> arr) {
            if (s.get("maxItems") instanceof Number n && arr.size() > n.intValue()) out.add(new Violation(path, "must have at most " + n + " items"));
            if (s.get("items") instanceof Map<?, ?> items) {
                for (int i = 0; i < arr.size(); i++) check((Map<String, Object>) items, arr.get(i), path + "/" + i, out);
            }
        }
    }

    private static boolean typeOk(String type, Object v) {
        return switch (type) {
            case "string" -> v instanceof String;
            case "number" -> v instanceof Number;
            case "integer" -> v instanceof Integer || v instanceof Long || v instanceof java.math.BigInteger;
            case "boolean" -> v instanceof Boolean;
            case "object" -> v instanceof Map;
            case "array" -> v instanceof List;
            default -> false;
        };
    }
}
