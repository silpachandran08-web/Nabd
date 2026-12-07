package com.nabd.hms.exchange;

import com.nabd.hms.shared.PatientDataExporter;
import org.springframework.stereotype.Component;

import java.util.List;

/** PHL-051, IDC-059 (a HIU request is the consent trail; the received outside records are another facility's copy and go with an erasure), IDC-057 (care contexts name a retained encounter; a link request is transient): the exchange module's patient tables. A submission only names the (retained) lab report and a status; the opt-out is the patient's own choice and goes with an erasure. */
@Component
class ExchangePatientData implements PatientDataExporter {

    @Override
    public String module() {
        return "exchange";
    }

    @Override
    public List<Table> tables() {
        return List.of(Table.of("abdm_hi_requests").retain("consent"), Table.of("abdm_hiu_requests").retain("consent"), Table.of("abdm_hiu_records").delete(), Table.of("lab_exchange_submissions").retain("clinical"), Table.of("rx_exchange_submissions").retain("clinical"),
                Table.of("hie_opt_outs").retain("audit"), Table.of("abdm_care_contexts").retain("clinical"), Table.of("abdm_link_requests").delete());
    }
}
