package com.nabd.hms.queue;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.iam.api.ActorDirectory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** ADM-053. The link is https://wa.me/&lt;clinic number&gt;?text=CMP-&lt;tag&gt;: the Edge reads "CMP-tag" from the first message. Nothing about a patient is in it. */
@Service
class CampaignLinkService {

    private final CampaignLinkRepository repo;
    private final ActorDirectory actors;
    private final AuditService audit;
    private final ClinicClock clock;

    CampaignLinkService(CampaignLinkRepository repo, ActorDirectory actors, AuditService audit, ClinicClock clock) {
        this.repo = repo;
        this.actors = actors;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional
    CampaignLinkController.Link create(UUID tenantId, UUID staffId, CampaignLinkController.CreateRequest req, String ip) {
        String number = repo.whatsappNumber(tenantId);
        if (number == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "whatsapp-number-missing", "WhatsApp number missing",
                    "Add the clinic's WhatsApp number in settings before creating links.", Map.of("code", "WHATSAPP_NUMBER_MISSING"));
        }
        String tag = req.tag();
        if (repo.tagExists(tenantId, tag)) throw tagExists();
        String promo = req.promoCode() == null || req.promoCode().isBlank() ? null : req.promoCode().toUpperCase(java.util.Locale.ROOT);
        String url = "https://wa.me/" + number + "?text=CMP-" + tag;
        CampaignLinkController.Link link;
        try {
            link = repo.insert(tenantId, req.channel(), tag, promo, url, staffId, clock.now());
        } catch (org.springframework.dao.DuplicateKeyException e) { // a parallel request took the tag between the check and the insert
            throw tagExists();
        }
        ActorDirectory.Actor a = actors.findActor(tenantId, staffId).orElse(new ActorDirectory.Actor(staffId, "Unknown", "Unknown", false));
        audit.record(tenantId, "staff", staffId, a.name(), a.role(), ip, "growth.link_created", "campaign_link", link.id(), null,
                Map.of("channel", link.channel(), "tag", link.tag(), "hasPromo", promo != null));
        return link;
    }

    @Transactional(readOnly = true)
    List<CampaignLinkController.Link> list(UUID tenantId) {
        return repo.list(tenantId);
    }

    private static ApiException tagExists() {
        return new ApiException(HttpStatus.CONFLICT, "tag-exists", "Tag already used", "A link with this tag already exists.", Map.of("code", "TAG_EXISTS"));
    }
}
