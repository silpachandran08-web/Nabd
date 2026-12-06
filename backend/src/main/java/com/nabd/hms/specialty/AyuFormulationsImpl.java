package com.nabd.hms.specialty;

import com.nabd.hms.specialty.api.AyuFormulations;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/** CLN-057: specialty.api.AyuFormulations on the module's own table. */
@Component
class AyuFormulationsImpl implements AyuFormulations {

    private final AyuRepository repo;

    AyuFormulationsImpl(AyuRepository repo) {
        this.repo = repo;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<Formulation> find(UUID tenantId, UUID id) {
        return repo.find(tenantId, id);
    }
}
