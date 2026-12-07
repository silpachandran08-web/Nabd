package com.nabd.hms.exchange;

import com.nabd.hms.exchange.api.ClinicalFhir;
import com.nabd.hms.exchange.internal.bundle.fhir.FhirMapper;
import org.springframework.stereotype.Service;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/** IDC-056: the public face of {@link FhirMapper#clinical}; the mapping itself is pure. */
@Service
class ClinicalFhirService implements ClinicalFhir {

    @Override
    public List<ObjectNode> map(HiType hiType, Records records) {
        return FhirMapper.clinical(hiType, records);
    }
}
