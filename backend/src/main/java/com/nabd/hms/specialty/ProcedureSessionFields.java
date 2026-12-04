package com.nabd.hms.specialty;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CLN-048: the setting fields of a procedure session, by kind of procedure. Field names are the ones the story names (peel type,
 * concentration, contact time; laser device, wavelength, fluence, spot size, passes); bounds are only plausibility limits that
 * catch a typo, never a clinical recommendation. Safe fluence ceilings per Fitzpatrick type are the clinic's own (procedure_catalogue).
 */
final class ProcedureSessionFields {

    record Field(String key, String label, String type, String unit, boolean required, Double min, Double max) {
    }

    private static final Map<String, List<Field>> SETS = Map.of(
            "derm_peel_session", List.of(
                    new Field("peelType", "Peel type", "string", null, true, null, null),
                    new Field("concentrationPercent", "Concentration", "number", "%", true, 0.0, 100.0),
                    new Field("contactTimeMinutes", "Contact time", "number", "min", true, 0.0, 120.0)),
            "derm_laser_session", List.of(
                    new Field("laserDevice", "Laser device", "string", null, true, null, null),
                    new Field("wavelengthNm", "Wavelength", "number", "nm", true, 100.0, 20000.0),
                    new Field("fluenceJcm2", "Fluence", "number", "J/cm2", true, 0.0, 1000.0),
                    new Field("spotSizeMm", "Spot size", "number", "mm", true, 0.0, 100.0),
                    new Field("passes", "Passes", "integer", null, true, 1.0, 50.0)),
            "procedure_session", List.of(new Field("notes", "Notes", "string", null, false, null, null)));

    private ProcedureSessionFields() {
    }

    static String setFor(String kind) {
        return switch (kind) {
            case "peel" -> "derm_peel_session";
            case "laser" -> "derm_laser_session";
            default -> "procedure_session";
        };
    }

    static List<Field> fields(String setId) {
        return SETS.getOrDefault(setId, List.of());
    }

    static Map<String, Object> schema(String setId) {
        Map<String, Object> props = new LinkedHashMap<>();
        for (Field f : fields(setId)) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("type", f.type());
            if ("string".equals(f.type())) p.put("maxLength", 200);
            if (f.min() != null) p.put("minimum", f.min());
            if (f.max() != null) p.put("maximum", f.max());
            props.put(f.key(), p);
        }
        return Map.of("type", "object", "additionalProperties", false, "properties", props,
                "required", fields(setId).stream().filter(Field::required).map(Field::key).toList());
    }
}
