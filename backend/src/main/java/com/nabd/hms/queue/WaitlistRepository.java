package com.nabd.hms.queue;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.nabd.hms.queue.QueueModels.WaitlistEntryRow;

@Repository
class WaitlistRepository {

    private static final String SELECT =
            "SELECT w.id, COALESCE(w.doctor_id, w.offered_doctor_id) AS doctor_id, w.patient_id, p.name AS patient_name, w.joined_at, w.status, " +
                    "w.offered_slot_start, w.offer_expires_at, w.booked_appointment_id, w.channel, w.scope, w.preferred_date, w.window_start, w.window_end " +
                    "FROM waitlist_entries w JOIN patients p ON p.id = w.patient_id ";

    private final JdbcTemplate jdbc;

    WaitlistRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    UUID insert(UUID tenantId, UUID doctorId, UUID patientId) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO waitlist_entries (id, tenant_id, doctor_id, patient_id) VALUES (?,?,?,?)",
                id, tenantId, doctorId, patientId);
        return id;
    }

    Optional<WaitlistEntryRow> findById(UUID tenantId, UUID id) {
        return jdbc.query(SELECT + "WHERE w.tenant_id = ? AND w.id = ?", mapper(), tenantId, id).stream().findFirst();
    }

    /** waiting/offered (active) plus expired (still worth showing — "your offer lapsed") — booked/cancelled are done and drop off. */
    List<WaitlistEntryRow> listForDoctor(UUID tenantId, UUID doctorId) {
        return jdbc.query(SELECT + "WHERE w.tenant_id = ? AND (w.doctor_id = ? OR w.offered_doctor_id = ? OR (w.scope = 'day' AND " + SPECIALTY_OF_DOCTOR + ")) " +
                        "AND w.status IN ('waiting','offered','expired') ORDER BY w.joined_at",
                mapper(), tenantId, doctorId, doctorId, tenantId, doctorId);
    }

    /** Every 'offered' row whose window has lapsed — the lazy-expiry scan, doctor-wide. */
    List<WaitlistEntryRow> findStaleOffers(UUID tenantId, UUID doctorId) {
        return jdbc.query(SELECT + "WHERE w.tenant_id = ? AND COALESCE(w.doctor_id, w.offered_doctor_id) = ? " +
                        "AND w.status = 'offered' AND w.offer_expires_at <= now() ORDER BY w.joined_at",
                mapper(), tenantId, doctorId);
    }

    /** A day entry matches a doctor whose specialty profile has the entry's code (params: tenant, doctor). */
    private static final String SPECIALTY_OF_DOCTOR = "EXISTS (SELECT 1 FROM staff_specialty_profiles sp WHERE sp.tenant_id = ? " +
            "AND sp.staff_id = ? AND sp.code = w.specialty_code)";

    /**
     * ACC-027: the waiting entries a freed slot may go to, oldest join first. A doctor entry matches its doctor; a day entry any doctor of its
     * specialty on its day; a preferred day / time window (chat entries) must contain the slot. An entry that already had an offer for this
     * exact slot (declined, lapsed, lost) is not asked again.
     */
    List<WaitlistEntryRow> findEligible(UUID tenantId, UUID doctorId, Instant slotStart, LocalDate clinicDate, LocalTime clinicTime, int limit) {
        return jdbc.query(SELECT + "WHERE w.tenant_id = ? AND w.status = 'waiting' " +
                        "AND ((w.scope = 'doctor' AND w.doctor_id = ?) OR (w.scope = 'day' AND " + SPECIALTY_OF_DOCTOR + ")) " +
                        "AND (w.preferred_date IS NULL OR w.preferred_date = ?) " +
                        "AND (w.window_start IS NULL OR ? >= w.window_start) AND (w.window_end IS NULL OR ? < w.window_end) " +
                        "AND NOT EXISTS (SELECT 1 FROM waitlist_offers o WHERE o.waitlist_entry_id = w.id AND o.doctor_id = ? AND o.slot_start = ?) " +
                        "ORDER BY w.joined_at LIMIT ?",
                mapper(), tenantId, doctorId, tenantId, doctorId, java.sql.Date.valueOf(clinicDate), java.sql.Time.valueOf(clinicTime),
                java.sql.Time.valueOf(clinicTime), doctorId, Timestamp.from(slotStart), limit);
    }

    void markExpired(UUID tenantId, UUID id) {
        jdbc.update("UPDATE waitlist_entries SET status = 'expired' WHERE tenant_id = ? AND id = ? AND status = 'offered'",
                tenantId, id);
    }

    /** Marks the entry offered and records the offer row; returns the offer id. */
    UUID offer(UUID tenantId, UUID entryId, UUID doctorId, Instant slotStart, Instant expiresAt) {
        int rows = jdbc.update("UPDATE waitlist_entries SET status = 'offered', offered_slot_start = ?, offer_expires_at = ?, offered_doctor_id = ? " +
                "WHERE tenant_id = ? AND id = ? AND status = 'waiting'", Timestamp.from(slotStart), Timestamp.from(expiresAt), doctorId, tenantId, entryId);
        if (rows != 1) {
            return null;
        }
        UUID offerId = UUID.randomUUID();
        jdbc.update("INSERT INTO waitlist_offers (id, tenant_id, waitlist_entry_id, doctor_id, slot_start, expires_at) VALUES (?,?,?,?,?,?)",
                offerId, tenantId, entryId, doctorId, Timestamp.from(slotStart), Timestamp.from(expiresAt));
        return offerId;
    }

    record OfferRow(UUID id, UUID entryId, UUID doctorId, Instant slotStart, String status, Instant expiresAt) {
    }

    /** The newest offer of this slot to this entry, row-locked so a concurrent accept of a broadcast offer waits. */
    Optional<OfferRow> lockOffer(UUID tenantId, UUID entryId, Instant slotStart) {
        return offer(tenantId, entryId, slotStart, " FOR UPDATE");
    }

    /** Same read without the row lock: used before the doctor-day lock is taken (locks are always advisory first, rows second, or accepts deadlock). */
    Optional<OfferRow> findOffer(UUID tenantId, UUID entryId, Instant slotStart) {
        return offer(tenantId, entryId, slotStart, "");
    }

    private Optional<OfferRow> offer(UUID tenantId, UUID entryId, Instant slotStart, String lock) {
        return jdbc.query("SELECT id, waitlist_entry_id, doctor_id, slot_start, status, expires_at FROM waitlist_offers " +
                        "WHERE tenant_id = ? AND waitlist_entry_id = ? AND slot_start = ? ORDER BY created_at DESC LIMIT 1" + lock,
                (rs, i) -> new OfferRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getTimestamp(4).toInstant(), rs.getString(5), rs.getTimestamp(6).toInstant()),
                tenantId, entryId, Timestamp.from(slotStart)).stream().findFirst();
    }

    /** First accept wins: only an open, unexpired offer flips to accepted, and the unique index allows one accepted offer per slot. */
    boolean acceptOffer(UUID tenantId, UUID offerId) {
        return jdbc.update("UPDATE waitlist_offers SET status = 'accepted', decided_at = now() " +
                "WHERE tenant_id = ? AND id = ? AND status = 'open' AND expires_at > now()", tenantId, offerId) == 1;
    }

    /** This entry's open offers (all slots) close with the given status ('expired' or 'lost'). */
    void closeOffers(UUID tenantId, UUID entryId, String status) {
        jdbc.update("UPDATE waitlist_offers SET status = ?, decided_at = now() WHERE tenant_id = ? AND waitlist_entry_id = ? AND status = 'open'",
                status, tenantId, entryId);
    }

    /** Broadcast losers: every other open offer of the slot is lost and its entry goes back to waiting (it keeps its place in the queue). */
    int loseOtherOffers(UUID tenantId, UUID doctorId, Instant slotStart, UUID winnerEntryId) {
        List<UUID> entries = jdbc.queryForList("UPDATE waitlist_offers SET status = 'lost', decided_at = now() WHERE tenant_id = ? AND doctor_id = ? " +
                "AND slot_start = ? AND status = 'open' AND waitlist_entry_id <> ? RETURNING waitlist_entry_id", UUID.class,
                tenantId, doctorId, Timestamp.from(slotStart), winnerEntryId);
        for (UUID e : entries) {
            jdbc.update("UPDATE waitlist_entries SET status = 'waiting', offered_slot_start = NULL, offer_expires_at = NULL, offered_doctor_id = NULL " +
                    "WHERE tenant_id = ? AND id = ? AND status = 'offered'", tenantId, e);
        }
        return entries.size();
    }

    boolean hasLiveOffer(UUID tenantId, UUID doctorId, Instant slotStart) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM waitlist_offers WHERE tenant_id = ? AND doctor_id = ? " +
                "AND slot_start = ? AND status = 'open' AND expires_at > now())", Boolean.class, tenantId, doctorId, Timestamp.from(slotStart)));
    }

    /** The patient declined: the entry waits again (the same slot is not offered to it twice, see findEligible). */
    void declineOffer(UUID tenantId, UUID entryId, UUID offerId) {
        jdbc.update("UPDATE waitlist_offers SET status = 'expired', decided_at = now() WHERE tenant_id = ? AND id = ? AND status = 'open'", tenantId, offerId);
        jdbc.update("UPDATE waitlist_entries SET status = 'waiting', offered_slot_start = NULL, offer_expires_at = NULL, offered_doctor_id = NULL " +
                "WHERE tenant_id = ? AND id = ? AND status = 'offered'", tenantId, entryId);
    }

    /** Self-join from chat: the entry and its 1-based place among the waiting entries of the same doctor / specialty. */
    UUID insertChat(UUID tenantId, UUID doctorId, String specialtyCode, UUID patientId, LocalDate date, LocalTime from, LocalTime to) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO waitlist_entries (id, tenant_id, doctor_id, patient_id, scope, specialty_code, preferred_date, window_start, window_end, channel) " +
                        "VALUES (?,?,?,?,?,?,?,?,?, 'chat')", id, tenantId, doctorId, patientId, doctorId == null ? "day" : "doctor", specialtyCode,
                java.sql.Date.valueOf(date), from == null ? null : java.sql.Time.valueOf(from), to == null ? null : java.sql.Time.valueOf(to));
        return id;
    }

    int position(UUID tenantId, UUID entryId) {
        return jdbc.queryForObject("SELECT count(*) FROM waitlist_entries x JOIN waitlist_entries me ON me.id = ? " +
                "WHERE x.tenant_id = ? AND x.status IN ('waiting','offered') AND x.joined_at <= me.joined_at " +
                "AND x.scope = me.scope AND x.doctor_id IS NOT DISTINCT FROM me.doctor_id AND x.specialty_code IS NOT DISTINCT FROM me.specialty_code",
                Integer.class, entryId, tenantId);
    }

    /**
     * Atomically claims the offer: only succeeds while still 'offered' and not yet past its
     * expiry — the same check-in-the-WHERE-clause shape as consumeWhatsAppOtp, so a client racing
     * the 15-minute window can never accept a slot that's simultaneously being re-offered to the
     * next person in line.
     */
    boolean claimOffer(UUID tenantId, UUID id, UUID appointmentId) {
        int rows = jdbc.update(
                "UPDATE waitlist_entries SET status = 'booked', booked_appointment_id = ? " +
                        "WHERE tenant_id = ? AND id = ? AND status = 'offered' AND offer_expires_at > now()",
                appointmentId, tenantId, id);
        return rows == 1;
    }

    /**
     * REC-028: books an entry into a slot the front desk chose. Any not-yet-closed entry qualifies (waiting,
     * offered, or an offer that lapsed); booked/cancelled rows are final. Same check-in-the-WHERE shape as
     * claimOffer, so a concurrent remove or accept makes this return false instead of double-booking.
     */
    boolean claimForChosenSlot(UUID tenantId, UUID id, UUID appointmentId) {
        int rows = jdbc.update(
                "UPDATE waitlist_entries SET status = 'booked', booked_appointment_id = ? " +
                        "WHERE tenant_id = ? AND id = ? AND status IN ('waiting','offered','expired')",
                appointmentId, tenantId, id);
        return rows == 1;
    }

    /** ACC-026: when another entry's live (unexpired) offer of exactly this slot with this doctor runs out; empty if none. */
    Optional<Instant> liveOfferExpiry(UUID tenantId, UUID doctorId, Instant slotStart, UUID exceptEntryId) {
        return jdbc.query("SELECT offer_expires_at FROM waitlist_entries WHERE tenant_id = ? AND COALESCE(doctor_id, offered_doctor_id) = ? " +
                        "AND status = 'offered' AND offer_expires_at > now() AND offered_slot_start = ? AND id IS DISTINCT FROM ?",
                (rs, i) -> rs.getTimestamp(1).toInstant(), tenantId, doctorId, Timestamp.from(slotStart), exceptEntryId)
                .stream().findFirst();
    }

    /** ACC-026: doctors with at least one offer past its window, for the expiry job. */
    List<UUID> doctorsWithStaleOffers(UUID tenantId) {
        return jdbc.queryForList("SELECT DISTINCT COALESCE(doctor_id, offered_doctor_id) FROM waitlist_entries WHERE tenant_id = ? " +
                "AND status = 'offered' AND offer_expires_at <= now()", UUID.class, tenantId);
    }

    void cancelMembership(UUID tenantId, UUID id) {
        jdbc.update("UPDATE waitlist_entries SET status = 'cancelled' " +
                "WHERE tenant_id = ? AND id = ? AND status IN ('waiting','offered')", tenantId, id);
    }

    private RowMapper<WaitlistEntryRow> mapper() {
        return (rs, i) -> {
            Timestamp slotStart = rs.getTimestamp("offered_slot_start");
            Timestamp expiresAt = rs.getTimestamp("offer_expires_at");
            String bookedAppointmentId = rs.getString("booked_appointment_id");
            return new WaitlistEntryRow(
                    UUID.fromString(rs.getString("id")),
                    rs.getString("doctor_id") == null ? null : UUID.fromString(rs.getString("doctor_id")),
                    UUID.fromString(rs.getString("patient_id")),
                    rs.getString("patient_name"),
                    rs.getTimestamp("joined_at").toInstant(),
                    rs.getString("status"),
                    slotStart == null ? null : slotStart.toInstant(),
                    expiresAt == null ? null : expiresAt.toInstant(),
                    bookedAppointmentId == null ? null : UUID.fromString(bookedAppointmentId),
                    rs.getString("channel"), rs.getString("scope"),
                    rs.getObject("preferred_date", java.time.LocalDate.class), rs.getObject("window_start", java.time.LocalTime.class),
                    rs.getObject("window_end", java.time.LocalTime.class));
        };
    }
}
