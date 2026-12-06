package com.nabd.edge;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * COM-047: the data-exchange steps of the optional pre-visit WhatsApp Flow (resources/flows/visit_intake.json): reason for visit,
 * allergies, current medicines and a card photo. The Edge only relays: it checks the token with Core, cleans the answers, sends the
 * photo to the Comms Gateway's scanner and hands the answers to Core, which stores them as PATIENT-REPORTED. It keeps nothing, gives
 * no advice and never interprets an answer. The flow_token is "{tenantId}.{random}" issued by Core; Core decides whether it still opens.
 * shortcut: English wording only (translated Flow copy comes with the template catalogue, as for the other bot flows).
 */
class VisitIntakeFlow {

    /** The chip ids of the Flow's reason selector: visit types, not symptoms. The wording lives in the Flow JSON. */
    static final Set<String> REASONS = Set.of("check_up", "follow_up", "new_concern", "report_review", "other");
    static final int MAX_ALLERGIES = 10;

    static final String RETRY = "Sorry, we could not save this just now. Please try again.";
    static final String PHOTO = "We could not open that photo. Please choose another one or leave it out.";
    static final String ANSWER = "Please say whether you have any allergies.";

    private final CoreClient core;
    private final CommsClient comms;
    private final FlowMedia media;

    VisitIntakeFlow(CoreClient core, CommsClient comms, FlowMedia media) {
        this.core = core;
        this.comms = comms;
        this.media = media;
    }

    Map<String, Object> handle(JsonNode req) {
        String action = req.path("action").asString("");
        if ("ping".equals(action)) {
            return Map.of("data", Map.of("status", "active"));
        }
        String token = req.path("flow_token").asString("");
        UUID tenant = tenantOf(token);
        if (tenant == null) {
            return screen("UNAVAILABLE", Map.of());
        }
        try {
            return switch (action) {
                case "INIT", "BACK" -> core.intakeOpen(tenant, token) ? screen("INTAKE", Map.of()) : screen("UNAVAILABLE", Map.of());
                case "data_exchange" -> submit(tenant, token, req.path("data"));
                default -> screen("UNAVAILABLE", Map.of());
            };
        } catch (RuntimeException e) { // an upstream outage: the patient stays on the form and can press again (no detail is logged: it may hold answers)
            return screen("INTAKE", Map.of("error_message", RETRY));
        }
    }

    private Map<String, Object> submit(UUID tenant, String token, JsonNode d) {
        String has = d.path("has_allergies").asString("");
        if (!has.equals("yes") && !has.equals("no")) {
            return screen("INTAKE", Map.of("error_message", ANSWER));
        }
        Map<String, Object> answers = new LinkedHashMap<>();
        List<String> chips = new ArrayList<>();
        d.path("reason_chips").forEach(c -> {
            if (REASONS.contains(c.asString("")) && !chips.contains(c.asString("")) && chips.size() < 5) {
                chips.add(c.asString(""));
            }
        });
        answers.put("reasonChips", chips);
        answers.put("reasonText", clip(d.path("reason_text").asString(""), 200));
        answers.put("hasAllergies", "yes".equals(has));
        answers.put("allergies", "yes".equals(has) ? allergies(d.path("allergies_text").asString("")) : List.of());
        answers.put("medicines", clip(d.path("medicines").asString(""), 500));
        List<String> refs = new ArrayList<>();
        JsonNode card = d.path("card");
        if (card.isArray() && !card.isEmpty()) {
            try {
                byte[] bytes = media.open(card.get(0));
                String mime = mimeOf(bytes);
                CommsClient.FlowUpload up = mime == null ? null : comms.uploadFlowMedia(tenant, bytes, mime);
                if (up == null || !"STORED".equals(up.outcome()) || up.mediaRef() == null) {
                    return screen("INTAKE", Map.of("error_message", PHOTO));
                }
                refs.add(up.mediaRef());
            } catch (FlowMedia.Unusable e) {
                return screen("INTAKE", Map.of("error_message", PHOTO));
            }
        }
        if (!core.submitIntake(tenant, token, answers, refs)) {
            return screen("UNAVAILABLE", Map.of());
        }
        return screen("SUCCESS", Map.of("extension_message_response", Map.of("params", Map.of("flow_token", token))));
    }

    /** One allergy per line or comma, each trimmed and cut to 100 characters, duplicates dropped, at most 10. Never interpreted. */
    static List<String> allergies(String text) {
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        for (String part : text.split("[\\n,;]")) {
            String a = clip(part.strip(), 100);
            if (!a.isEmpty() && seen.add(a.toLowerCase()) && out.size() < MAX_ALLERGIES) {
                out.add(a);
            }
        }
        return out;
    }

    static UUID tenantOf(String token) {
        int dot = token.indexOf('.');
        if (dot != 36) {
            return null;
        }
        try {
            return UUID.fromString(token.substring(0, dot));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String mimeOf(byte[] b) {
        if (b.length < 12) {
            return null;
        }
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
            return "image/png";
        }
        if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F' && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    private static String clip(String s, int max) {
        String t = s == null ? "" : s.strip();
        return t.length() <= max ? t : t.substring(0, max);
    }

    private static Map<String, Object> screen(String name, Map<String, Object> data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("screen", name);
        m.put("data", data);
        return m;
    }
}
