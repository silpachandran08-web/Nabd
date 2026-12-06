package com.nabd.hms.organization.privacy;

import com.nabd.hms.organization.api.GoLiveCheck;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** IDC-025: a clinic in a market that requires a named grievance officer (India, Saudi Arabia) cannot go live without one. */
@Component
class GrievanceContactGoLiveCheck implements GoLiveCheck {

    private final PrivacyService privacy;

    GrievanceContactGoLiveCheck(PrivacyService privacy) {
        this.privacy = privacy;
    }

    @Override
    public boolean blocker() {
        return true;
    }

    @Override
    public int order() {
        return 44;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Result evaluate() {
        return new Result("grievance_contact", !privacy.grievanceContactMissing(), "/setup/privacy", null);
    }
}
