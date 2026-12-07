package com.nabd.hms.identity.link;

import com.nabd.hms.identity.api.PersonPatients;
import com.nabd.hms.identity.internal.IdentityPersons;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/** IDC-044: see {@link PersonPatients}. A single identity-plane read, no tenant-plane table. */
@Service
class PersonPatientsService implements PersonPatients {

    private final IdentityPersons persons;

    PersonPatientsService(IdentityPersons persons) {
        this.persons = persons;
    }

    @Override
    public Optional<UUID> patientAt(String region, UUID personId, UUID tenantId) {
        return persons.patientAt(region, personId, tenantId);
    }

    @Override
    public Optional<UUID> personOf(String region, UUID tenantId, UUID patientId) {
        return persons.linkedPerson(region, tenantId, patientId);
    }
}
