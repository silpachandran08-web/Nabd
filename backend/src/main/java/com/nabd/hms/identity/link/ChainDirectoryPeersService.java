package com.nabd.hms.identity.link;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.common.FieldCipher;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.identity.api.ChainDirectoryPeers;
import com.nabd.hms.identity.internal.IdentityPersons;
import com.nabd.hms.patient.api.PatientRefs;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** IDC-054: see {@link ChainDirectoryPeers}. Keys and sealing come from the same sources as the IDC-033 link. */
@Service
@Transactional
class ChainDirectoryPeersService implements ChainDirectoryPeers {

    /** A directory search never returns more than this many records. */
    static final int MAX_PEERS = 50;
    private static final int DOB_CANDIDATES = 200;

    private final IdentityPersons persons;
    private final LinkKeys keys;
    private final FieldCipher cipher;
    private final TenantContext tenantContext;
    private final ClinicClock clock;
    private final PatientRefs patientRefs;
    private final AuditService audit;

    ChainDirectoryPeersService(IdentityPersons persons, LinkKeys keys, FieldCipher cipher, TenantContext tenantContext, ClinicClock clock, PatientRefs patientRefs,
                               AuditService audit) {
        this.persons = persons;
        this.keys = keys;
        this.cipher = cipher;
        this.tenantContext = tenantContext;
        this.clock = clock;
        this.patientRefs = patientRefs;
        this.audit = audit;
    }

    @Override
    @Transactional(readOnly = true)
    public List<Peer> byMobile(String region, String mobileDigits) {
        UUID tenant = tenantContext.current();
        return persons.peersByMobile(region, tenant, keys.blind("MOBILE", region, mobileDigits), MAX_PEERS).stream().map(p -> peer(p, tenant)).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<Peer> byNameAndDob(String region, String name, LocalDate dob) {
        UUID tenant = tenantContext.current();
        String wanted = normalise(name);
        return persons.peersByDob(region, tenant, keys.blind("DOB", region, dob.toString()), DOB_CANDIDATES).stream()
                .filter(p -> normalise(new String(cipher.decrypt(p.nameEnc(), FieldCipher.Aad.of("identity", "persons", "name_enc", p.personId())), StandardCharsets.UTF_8)).equals(wanted))
                .limit(MAX_PEERS).map(p -> peer(p, tenant)).toList();
    }

    @Override
    public boolean setOptOut(String patientRef, boolean optOut) {
        UUID tenant = tenantContext.current();
        UUID patient = patientRefs.patientIdFor(patientRef).orElseThrow(ApiException::notFound);
        String region = clock.region(tenant);
        if (region == null || !persons.setChainDirectoryOptOut(region, tenant, patient, optOut)) {
            return false;
        }
        audit.record(tenant, "system", null, "patient via edge", "Patient Access Edge", null, "identity.chain_directory_opt_out_changed", "patient", patient, null, Map.of("optOut", optOut));
        return true;
    }

    private Peer peer(IdentityPersons.Peer p, UUID callerTenant) {
        return new Peer(p.personId(), keys.personRef(p.personId(), callerTenant), p.tenantId(), p.patientId());
    }

    private static String normalise(String name) {
        return name == null ? "" : name.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
}
