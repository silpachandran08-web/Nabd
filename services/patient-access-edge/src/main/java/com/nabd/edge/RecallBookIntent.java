package com.nabd.edge;

import com.nabd.edge.FlowHandler.Conversation;
import com.nabd.edge.FlowHandler.Message;
import com.nabd.edge.FlowHandler.Outcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * COM-054: the Book button of a recall message. The signed action {@code rb:<doctor id, 32 hex>:<due date, yyyyMMdd>} carries the doctor and the
 * date only (no name, no clinical content, no patient id); it works in any state and opens the normal booking steps for the person chosen in
 * them, with that doctor and the days within 7 days of the due date offered first. The action is a pre-filter, never an authorisation: Core still
 * decides the booking. A malformed action is not claimed, so it falls to the state's own handler (a miss).
 */
@Component
@ConditionalOnProperty(name = "edge.booking-flow", havingValue = "true", matchIfMissing = true)
public class RecallBookIntent implements Intent {

    private static final Pattern ACTION = Pattern.compile("rb:([0-9a-f]{32}):(\\d{8})");
    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    private final BookingFlow booking;

    RecallBookIntent(BookingFlow booking) {
        this.booking = booking;
    }

    public static String action(UUID doctorId, LocalDate due) {
        return "rb:" + doctorId.toString().replace("-", "") + ":" + DAY.format(due);
    }

    @Override
    public Optional<Outcome> handle(Conversation c, Message m) {
        var match = m.buttonAction() == null ? null : ACTION.matcher(m.buttonAction());
        if (match == null || !match.matches()) {
            return Optional.empty();
        }
        try {
            String h = match.group(1);
            UUID doctor = UUID.fromString(h.replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5"));
            return Optional.of(booking.beginRecall(c, doctor, LocalDate.parse(match.group(2), DAY)));
        } catch (DateTimeParseException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
