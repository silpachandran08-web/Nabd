package com.nabd.edge;

import com.nabd.edge.FlowHandler.Conversation;
import com.nabd.edge.FlowHandler.Message;
import com.nabd.edge.FlowHandler.Outcome;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * FIN-030: "APPROVE EST-0012" approves every item of the estimate, "APPROVE EST-0012 1 2 4" only those item numbers. The reply to the
 * estimate message carries no treatment or price; the PDF behind the secure link has them. English words only (shortcut: translated
 * keywords come with the template catalogue).
 */
@Component
public class EstimateIntent implements Intent {

    static final Pattern APPROVE = Pattern.compile("^approve\\s+(est-\\d{4,9})((?:[\\s,]+\\d{1,2})*)$");

    private final CoreClient core;

    EstimateIntent(CoreClient core) {
        this.core = core;
    }

    @Override
    public Optional<Outcome> handle(Conversation c, Message m) {
        if (m.buttonAction() != null || m.text() == null) {
            return Optional.empty();
        }
        Matcher k = APPROVE.matcher(StatusIntent.normalise(m.text()));
        if (!k.matches()) {
            return Optional.empty();
        }
        String number = k.group(1).toUpperCase(java.util.Locale.ROOT);
        List<Integer> positions = new ArrayList<>();
        for (String p : k.group(2).trim().split("[\\s,]+")) {
            if (!p.isEmpty()) positions.add(Integer.parseInt(p));
        }
        String key = UUID.nameUUIDFromBytes(("estimate:" + (m.messageId() != null ? m.messageId() : number + positions)).getBytes(StandardCharsets.UTF_8)).toString();
        CoreClient.EstimateResult r = core.approveEstimate(c.tenantId(), c.contactHash(), number, positions, key);
        String text = switch (r.status()) {
            case APPROVED -> "Thank you. You approved " + r.approved() + (r.approved() == 1 ? " item" : " items") + " of " + number
                    + ". The clinic will contact you to book.";
            case EXPIRED -> number + " has expired. Please ask the clinic to send you a new estimate.";
            case ALREADY_APPROVED -> number + " was already approved.";
            case UNKNOWN_ITEM -> "One of those item numbers is not on " + number + ". Please check the estimate and try again.";
            case NOT_OPEN -> number + " is not open for approval. Please ask the clinic.";
            case NOT_FOUND -> "We could not find " + number + " for this number. Please check it and try again.";
        };
        return Optional.of(new Outcome(c.state(), c.context(), text));
    }
}
