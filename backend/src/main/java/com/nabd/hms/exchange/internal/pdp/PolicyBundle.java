package com.nabd.hms.exchange.internal.pdp;

import com.cedarpolicy.AuthorizationEngine;
import com.cedarpolicy.BasicAuthorizationEngine;
import com.cedarpolicy.model.ValidationRequest;
import com.cedarpolicy.model.policy.Policy;
import com.cedarpolicy.model.policy.PolicySet;
import com.cedarpolicy.model.schema.Schema;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * IDC-027: the platform policy bundle (policies/bundle, packed into the jar under policies/) loaded and validated against its
 * schema once. A bundle that does not parse or validate throws, so the application does not start (fail closed).
 * Policy text comes from the jar only; nothing here is built from a request.
 */
final class PolicyBundle {

    static final List<String> FILES = List.of("floor.cedar", "clinical-read.cedar");

    final Schema schema;
    final PolicySet policies;
    /** Cedar's internal policy id -> the policy's @id annotation, the stable name logged to phi_read_log. */
    final Map<String, String> names = new HashMap<>();
    final String version;

    private PolicyBundle(Schema schema, PolicySet policies, String version) {
        this.schema = schema;
        this.policies = policies;
        this.version = version;
    }

    static PolicyBundle load(AuthorizationEngine engine, String root) {
        try {
            String schemaText = read(root + "/nabd.cedarschema");
            StringBuilder policyText = new StringBuilder();
            for (String f : FILES) {
                policyText.append(read(root + "/" + f)).append('\n');
            }
            // one parse for all files: Cedar numbers anonymous policy ids per parse, two parses would collide
            PolicySet set = PolicySet.parsePolicies(policyText.toString());
            Schema schema = Schema.parse(Schema.JsonOrCedar.Cedar, schemaText);
            var validation = engine.validate(new ValidationRequest(schema, set));
            if (!validation.validationPassed()) {
                throw new IllegalStateException("policy bundle fails schema validation: " + validation);
            }
            String version = read(root + "/VERSION").trim() + "+" + sha256(schemaText + policyText).substring(0, 12);
            PolicyBundle bundle = new PolicyBundle(schema, set, version);
            for (Policy p : set.policies) {
                String id = p.getAnnotation("id");
                if (id == null) {
                    throw new IllegalStateException("policy without @id in the bundle: " + p.getID());
                }
                bundle.names.put(p.getID(), id);
            }
            return bundle;
        } catch (IOException | com.cedarpolicy.model.exception.AuthException e) {
            throw new IllegalStateException("policy bundle cannot be loaded from " + root, e);
        }
    }

    static AuthorizationEngine engine() {
        return new BasicAuthorizationEngine();
    }

    private static String read(String resource) throws IOException {
        try (InputStream in = PolicyBundle.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("missing " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
