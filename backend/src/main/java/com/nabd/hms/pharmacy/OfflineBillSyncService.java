package com.nabd.hms.pharmacy;

import com.nabd.hms.common.ApiException;
import com.nabd.hms.pharmacy.dto.OfflineBillDtos;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * PHL-036: uploads a device's queued offline bills. Deliberately not transactional: each bill commits on its own (OfflineBillWriter), so
 * one bill that cannot be billed (stock gone, Rx refused) does not hold back the others, and a replay of the whole batch returns
 * "duplicate" for what already synced. Results come back in request order.
 */
@Service
public class OfflineBillSyncService {

    static final int MAX_BATCH = 100; // shortcut: fixed cap, make it a clinic setting if counters queue more than a shift's bills

    private final OfflineBillWriter writer;

    OfflineBillSyncService(OfflineBillWriter writer) {
        this.writer = writer;
    }

    public OfflineBillDtos.Response sync(UUID staffId, String ip, OfflineBillDtos.Request req) {
        if (req.bills().size() > MAX_BATCH) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "batch-too-large", "Batch too large", "Send at most " + MAX_BATCH + " bills per request.");
        }
        List<OfflineBillDtos.Result> out = new ArrayList<>();
        java.util.Map<UUID, OfflineBillDtos.Result> inBatch = new java.util.HashMap<>();
        for (OfflineBillDtos.Bill b : req.bills()) {
            OfflineBillDtos.Result prior = inBatch.get(b.clientId());
            if (prior != null) { // the same bill twice in one request
                out.add(new OfflineBillDtos.Result(b.clientId(), "duplicate", prior.invoiceNumber(), prior.invoiceId(), prior.error()));
                continue;
            }
            OfflineBillDtos.Result r;
            try {
                r = writer.sync(staffId, ip, req.deviceId(), b);
            } catch (ApiException e) {
                r = new OfflineBillDtos.Result(b.clientId(), "conflict", null, null, e.typeSlug());
            } catch (DuplicateKeyException e) { // a parallel sync of the same bill or number won the claim: the loser is retried by the device
                r = new OfflineBillDtos.Result(b.clientId(), "conflict", null, null, "sync-in-progress");
            }
            inBatch.put(b.clientId(), r);
            out.add(r);
        }
        return new OfflineBillDtos.Response(out);
    }
}
