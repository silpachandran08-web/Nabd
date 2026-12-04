package com.nabd.hms.pharmacy;

import com.nabd.hms.clinical.api.UsableLots;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** CLN-050: the lot lookup moved here from the dental repository (same statement) so stock SQL stays in pharmacy. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
class UsableLotsImpl implements UsableLots {

    private static final String USABLE_LOTS = "SELECT b.item_id, c.name, b.batch_no, b.expiry_date FROM stock_batches b "
            + "JOIN charge_catalogue c ON c.tenant_id = b.tenant_id AND c.id = b.item_id "
            + "WHERE b.tenant_id = ? AND b.status = 'active' AND b.qty_on_hand > 0 AND c.active AND (b.expiry_date IS NULL OR b.expiry_date >= ?) ";

    private final JdbcTemplate jdbc;

    UsableLotsImpl(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Lot> search(UUID tenantId, LocalDate today, String query, int limit) {
        return jdbc.query(USABLE_LOTS + "AND position(lower(?) in lower(c.name)) > 0 ORDER BY b.expiry_date NULLS LAST, c.name, b.id LIMIT ?",
                (rs, i) -> lot(rs), tenantId, Date.valueOf(today), query, limit);
    }

    @Override
    public Optional<Lot> find(UUID tenantId, LocalDate today, UUID itemId, String batchNo) {
        return jdbc.query(USABLE_LOTS + "AND b.item_id = ? AND b.batch_no = ? LIMIT 1", (rs, i) -> lot(rs),
                tenantId, Date.valueOf(today), itemId, batchNo).stream().findFirst();
    }

    private static Lot lot(java.sql.ResultSet rs) throws java.sql.SQLException {
        Date d = rs.getDate(4);
        return new Lot(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), d == null ? null : d.toLocalDate());
    }
}
