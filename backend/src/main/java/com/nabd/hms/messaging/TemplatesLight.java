package com.nabd.hms.messaging;

import com.nabd.hms.common.TenantContext;
import com.nabd.hms.organization.api.ComplianceLightProvider;
import org.springframework.stereotype.Component;

import java.util.List;

/** ADM-033: where the clinic's WhatsApp templates stand (active versions). Red: one rejected by WhatsApp. Amber: none yet, one paused or still in review. Green: all approved. */
@Component
class TemplatesLight implements ComplianceLightProvider {

    private final WhatsAppTemplateRepository templates;
    private final TenantContext tenant;

    TemplatesLight(WhatsAppTemplateRepository templates, TenantContext tenant) {
        this.templates = templates;
        this.tenant = tenant;
    }

    static Light rule(int total, int inReview, int rejected, int paused) {
        String status = total == 0 ? AMBER : rejected > 0 ? RED : paused > 0 || inReview > 0 ? AMBER : GREEN;
        String summary = total == 0 ? "No WhatsApp message templates yet" : rejected > 0 ? rejected + " template(s) rejected by WhatsApp"
                : paused > 0 ? paused + " template(s) paused by WhatsApp" : inReview > 0 ? inReview + " template(s) waiting for WhatsApp review"
                : "All " + total + " templates approved";
        return new Light("message_templates", status, summary, "/setup/whatsapp");
    }

    @Override
    public String code() {
        return "message_templates";
    }

    @Override
    public String fixUrl() {
        return "/setup/whatsapp";
    }

    @Override
    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public Light light() {
        List<WhatsAppTemplateRepository.Template> active = templates.list(tenant.current()).stream().filter(WhatsAppTemplateRepository.Template::active).toList();
        return rule(active.size(), (int) active.stream().filter(WhatsAppTemplateRepository.Template::inReview).count(),
                (int) active.stream().filter(t -> "rejected".equals(t.status())).count(), (int) active.stream().filter(t -> "paused".equals(t.status())).count());
    }
}
