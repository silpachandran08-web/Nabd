package com.nabd.edge;

import com.nabd.edge.FlowHandler.Conversation;
import com.nabd.edge.FlowHandler.Message;
import com.nabd.edge.FlowHandler.Outcome;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** ADM-053: a first message that is just "CMP-IG-Oct" (the prefilled text of a clinic's campaign link) is remembered for the patient's booking. The conversation carries on as before. */
@Component
public class CampaignIntent implements Intent {

    static final Pattern TAG = Pattern.compile("^cmp-([a-z0-9][a-z0-9-]{1,23})$");

    private final CampaignCaptures captures;

    CampaignIntent(CampaignCaptures captures) {
        this.captures = captures;
    }

    @Override
    public Optional<Outcome> handle(Conversation c, Message m) {
        if (m.buttonAction() != null || m.text() == null) {
            return Optional.empty();
        }
        Matcher k = TAG.matcher(m.text().trim().toLowerCase(java.util.Locale.ROOT));
        if (!k.matches()) {
            return Optional.empty();
        }
        captures.save(c.tenantId(), c.contactHash(), k.group(1)); // Core matches the tag to the clinic's link without regard to case
        return Optional.of(new Outcome(c.state(), c.context(), "Welcome! Send 'Hi' to book your appointment."));
    }
}
