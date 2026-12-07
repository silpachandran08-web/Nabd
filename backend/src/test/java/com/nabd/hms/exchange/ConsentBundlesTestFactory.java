package com.nabd.hms.exchange;

import com.nabd.hms.common.ClinicClock;
import com.nabd.hms.consent.api.ConsentArtefacts;
import com.nabd.hms.exchange.api.ConsentBundles;
import com.nabd.hms.exchange.reader.ClinicalRecordReader;
import com.nabd.hms.exchange.reader.ExchangeReaderDb;
import com.nabd.hms.identity.api.PersonPatients;
import org.springframework.beans.factory.ObjectProvider;

/** Test seam: the real custodian adapter (package-private) with the identity plane stood in, for tests outside this package. */
public final class ConsentBundlesTestFactory {

    private ConsentBundlesTestFactory() {
    }

    public static ConsentBundles create(ConsentArtefacts consent, PersonPatients people, ObjectProvider<ExchangeReaderDb> readerDb, ClinicalRecordReader reader, ClinicClock clock) {
        return new ConsentBundleService(consent, people, readerDb, reader, clock);
    }
}
