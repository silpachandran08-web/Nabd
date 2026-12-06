package com.nabd.hms.platform.aggregator;

import com.nabd.hms.platform.aggregator.dto.AggregatorDemandReport;
import com.nabd.hms.platform.aggregator.dto.AggregatorDemandRow;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.shared.integration.EdgeDemandLink;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ACC-054: demand vs coverage by area and specialty for the commercial operator (aggregator_demand:view: super_admin and commercial).
 * Aggregates from the Edge rollup only: it holds no phone, name or position finer than a geohash-5 cell. Each row is copied by field name
 * and number, so a field the Edge adds later never passes through to the console.
 */
@RestController
@PreAuthorize("hasAuthority('aggregator_demand:view')")
class AggregatorDemandController {

    private final EdgeDemandLink edge;
    private final String cell;
    private final com.nabd.hms.common.ClinicClock clock;

    AggregatorDemandController(EdgeDemandLink edge, @Value("${app.cell:}") String cell, com.nabd.hms.common.ClinicClock clock) {
        this.edge = edge;
        this.clock = clock;
        this.cell = cell;
    }

    @GetMapping("/v1/platform/aggregator/demand")
    @SuppressWarnings("unchecked")
    AggregatorDemandReport demand(@RequestParam(required = false) String from, @RequestParam(required = false) String to,
                                  @RequestParam(required = false) String region) {
        LocalDate f, t;
        try {
            t = to == null ? clock.today(com.nabd.hms.common.ClinicClock.UTC).minusDays(1) : LocalDate.parse(to);
            f = from == null ? t : LocalDate.parse(from);
        } catch (DateTimeParseException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation", "Invalid dates", "from and to are dates (yyyy-mm-dd)");
        }
        if (t.isBefore(f) || f.plusDays(92).isBefore(t)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "validation", "Invalid range", "from to to is at most 93 days");
        }
        String mine = cell == null || cell.isBlank() ? null : cell.toUpperCase(Locale.ROOT);
        String asked = region == null || region.isBlank() ? mine : region.toUpperCase(Locale.ROOT);
        if (mine != null && !mine.equals(asked)) { // this cell has only its own region's searches; another region is another cell's report
            return new AggregatorDemandReport(asked, f.toString(), t.toString(), true, List.of());
        }
        Map<String, Object> body = edge.demand(f, t);
        if (body == null) return new AggregatorDemandReport(asked, f.toString(), t.toString(), false, List.of());
        List<AggregatorDemandRow> rows = new ArrayList<>();
        if (body.get("rows") instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m && m.get("area") instanceof String a && m.get("specialty") instanceof String s
                        && m.get("searches") instanceof Number n && m.get("unmatched") instanceof Number u && m.get("listedClinics") instanceof Number c) {
                    rows.add(new AggregatorDemandRow(a, s, n.longValue(), u.longValue(), c.longValue()));
                }
            }
        }
        return new AggregatorDemandReport(asked, f.toString(), t.toString(), true, rows);
    }
}
