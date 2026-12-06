package com.nabd.edge;

import com.nabd.edge.FlowHandler.Conversation;
import com.nabd.edge.FlowHandler.Message;
import com.nabd.edge.FlowHandler.Outcome;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * COM-059 (DEC-12: only on the patient's request, never pushed). "My referral code" gives the patient's own code and a click-to-chat link to share; a first message
 * that is just "REF-ABC1234" (the prefilled text of that link) is remembered until the friend registers (ReferralCaptures). English words only
 * (shortcut: translated keywords come with the template catalogue).
 */
@Component
public class ReferralIntent implements Intent {

    static final Pattern CODE = Pattern.compile("^ref-([a-z2-9]{6,12})$");
    static final Set<String> WORDS = Set.of("my referral code", "referral code", "my code", "refer a friend", "referral", "my referral");

    private final CoreClient core;
    private final ReferralCaptures captures;

    ReferralIntent(CoreClient core, ReferralCaptures captures) {
        this.core = core;
        this.captures = captures;
    }

    @Override
    public Optional<Outcome> handle(Conversation c, Message m) {
        if (m.buttonAction() != null || m.text() == null) {
            return Optional.empty();
        }
        String text = StatusIntent.normalise(m.text());
        Matcher k = CODE.matcher(text);
        if (k.matches()) {
            captures.save(c.tenantId(), c.contactHash(), k.group(1).toUpperCase(java.util.Locale.ROOT));
            return Optional.of(new Outcome(c.state(), c.context(), "Thank you for coming through a friend's invitation. Send 'Hi' to get started."));
        }
        if (!WORDS.contains(text)) {
            return Optional.empty();
        }
        String self = core.household(c.tenantId(), c.contactHash()).stream().filter(x -> "self".equals(x.relation())).map(CoreClient.Member::patientRef).findFirst().orElse(null);
        CoreClient.ReferralCode r = self == null ? null : core.referralCode(c.tenantId(), self);
        String reply;
        if (self == null) {
            reply = "Please register with the clinic first, then ask again for your referral code.";
        } else if (r == null) {
            reply = "This clinic does not have a referral programme right now.";
        } else if (r.link() == null) {
            reply = "Your referral code is " + r.code() + ". Ask your friend to send it to us as REF-" + r.code() + " when they message the clinic.";
        } else {
            reply = "Your referral code is " + r.code() + ". Share this link with a friend: " + r.link();
        }
        return Optional.of(new Outcome(c.state(), c.context(), reply));
    }
}
