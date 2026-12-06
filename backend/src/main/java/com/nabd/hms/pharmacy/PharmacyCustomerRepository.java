package com.nabd.hms.pharmacy;

import com.nabd.hms.pharmacy.dto.CustomerDtos;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** PHL-033: a customer's recent bills (invoices that are not void), five at most each, with the item names on them. */
@Repository
class PharmacyCustomerRepository {

    static final int LAST_PURCHASES = 5;

    private final JdbcTemplate jdbc;

    PharmacyCustomerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private record Head(UUID patientId, UUID id, String number, java.time.Instant at, java.math.BigDecimal total) {
    }

    /** patient id -> newest-first purchases; a patient with none is absent from the map. One round trip for the bills, one for the lines. */
    Map<UUID, List<CustomerDtos.Purchase>> lastPurchases(UUID tenantId, Collection<UUID> patientIds) {
        Map<UUID, List<CustomerDtos.Purchase>> out = new LinkedHashMap<>();
        if (patientIds.isEmpty()) return out;
        List<Head> heads = jdbc.query(con -> {
            var ps = con.prepareStatement("SELECT p.pid, x.id, x.invoice_number, x.created_at, x.total FROM unnest(?::uuid[]) AS p(pid) CROSS JOIN LATERAL (" +
                    "SELECT i.id, i.invoice_number, i.created_at, i.total FROM invoices i WHERE i.tenant_id = ? AND i.patient_id = p.pid AND i.status <> 'void' " +
                    "ORDER BY i.created_at DESC, i.id DESC LIMIT " + LAST_PURCHASES + ") x ORDER BY p.pid, x.created_at DESC, x.id DESC");
            ps.setArray(1, con.createArrayOf("uuid", patientIds.toArray(UUID[]::new)));
            ps.setObject(2, tenantId);
            return ps;
        }, (rs, i) -> new Head(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getTimestamp(4).toInstant(), rs.getBigDecimal(5)));
        if (heads.isEmpty()) return out;
        Map<UUID, List<String>> items = new LinkedHashMap<>();
        jdbc.query(con -> {
            var ps = con.prepareStatement("SELECT invoice_id, charge_name FROM invoice_line_items WHERE tenant_id = ? AND invoice_id = ANY (?) ORDER BY invoice_id, display_order, id");
            ps.setObject(1, tenantId);
            ps.setArray(2, con.createArrayOf("uuid", heads.stream().map(Head::id).toArray(UUID[]::new)));
            return ps;
        }, (RowCallbackHandler) rs -> items.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>()).add(rs.getString(2)));
        for (Head h : heads) {
            List<String> names = items.getOrDefault(h.id(), List.of());
            out.computeIfAbsent(h.patientId(), k -> new ArrayList<>())
                    .add(new CustomerDtos.Purchase(h.id(), h.number(), h.at(), h.total(), names.size() > 5 ? names.subList(0, 5) : names));
        }
        return out;
    }
}
