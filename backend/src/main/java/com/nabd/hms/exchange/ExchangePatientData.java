package com.nabd.hms.exchange;

import com.nabd.hms.shared.PatientDataExporter;
import org.springframework.stereotype.Component;

import java.util.List;

/** PHL-051: the exchange module's patient tables. A submission only names the (retained) lab report and a status; the opt-out is the patient's own choice and goes with an erasure. */
@Component
class ExchangePatientData implements PatientDataExporter {

    @Override
    public String module() {
        return "exchange";
    }

    @Override
    public List<Table> tables() {
        return List.of(Table.of("lab_exchange_submissions").retain("clinical"), Table.of("rx_exchange_submissions").retain("clinical"), Table.of("hie_opt_outs").delete());
    }
}
