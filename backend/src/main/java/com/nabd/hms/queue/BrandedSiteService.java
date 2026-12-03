package com.nabd.hms.queue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nabd.hms.common.ApiException;
import com.nabd.hms.common.AuditService;
import com.nabd.hms.common.TenantContext;
import com.nabd.hms.iam.api.ActorDirectory;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * ACC-047: the clinic's branded booking page settings (owner side). Public fields only; the Edge reads the published row by slug
 * (InternalBrandedSiteController) and does the OTP and booking. The custom-domain status moves past pending_dns only by infrastructure.
 */
@Service
class BrandedSiteService {

    static final Set<String> LANGUAGES = Set.of("en", "hi", "ar", "kn", "te");
    private static final Pattern SLUG = Pattern.compile("^[a-z0-9][a-z0-9-]{1,38}[a-z0-9]$");
    private static final Pattern COLOUR = Pattern.compile("^#[0-9a-fA-F]{6}$");
    private static final Pattern ORIGIN = Pattern.compile("^https://[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*(:[0-9]{1,5})?$");
    private static final Pattern DOMAIN = Pattern.compile("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$");
    private static final Set<String> THEME_KEYS = Set.of("primary", "accent", "background", "text");
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() { };

    @Schema(name = "BrandedSiteRequest")
    record Request(String slug, String customDomain, String logoUrl, Map<String, String> theme, String introText, List<UUID> doctorsShown,
                   List<String> languages, List<String> allowedEmbedOrigins, boolean published) {
    }

    @Schema(name = "BrandedSiteDoctor")
    record Doctor(UUID doctorId, String name) {
    }

    @Schema(name = "BrandedSite")
    record Site(String slug, String customDomain, String domainStatus, String logoUrl, Map<String, String> theme, String introText, List<UUID> doctorsShown,
                List<String> languages, List<String> allowedEmbedOrigins, boolean published, boolean configured) {
    }

    @Schema(name = "BrandedSiteSettings")
    record Settings(Site site, List<Doctor> selectableDoctors) {
    }

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final ObjectMapper json;
    private final AuditService audit;
    private final ActorDirectory actors;
    private final ScheduleRepository schedule;

    BrandedSiteService(JdbcTemplate jdbc, TenantContext tenantContext, ObjectMapper json, AuditService audit, ActorDirectory actors, ScheduleRepository schedule) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.json = json;
        this.audit = audit;
        this.actors = actors;
        this.schedule = schedule;
    }

    /** The clinic's bookable doctors (those with working hours). */
    @Transactional
    List<Doctor> bookableDoctors(UUID tid) {
        return actors.findActors(tid, schedule.doctorsWithHours(tid)).values().stream()
                .sorted(java.util.Comparator.comparing(ActorDirectory.Actor::name)).map(a -> new Doctor(a.id(), a.name())).toList();
    }

    @Transactional
    Settings get() {
        UUID tid = tenantContext.current();
        return new Settings(read(tid).orElse(new Site(null, null, "none", null, Map.of(), null, List.of(), List.of("en"), List.of(), false, false)), bookableDoctors(tid));
    }

    @Transactional
    Settings put(UUID staffId, Request r) {
        UUID tid = tenantContext.current();
        var doctors = bookableDoctors(tid);
        String slug = r.slug() == null ? "" : r.slug().trim();
        if (!SLUG.matcher(slug).matches()) throw invalid("slug must be 3-40 lowercase letters, digits or hyphens, not starting or ending with a hyphen.");
        String domain = blank(r.customDomain()) ? null : r.customDomain().trim().toLowerCase();
        if (domain != null && !DOMAIN.matcher(domain).matches()) throw invalid("customDomain must be a host name such as book.example.com.");
        String logo = blank(r.logoUrl()) ? null : r.logoUrl().trim();
        if (logo != null && (!logo.startsWith("https://") || logo.length() > 500 || logo.chars().anyMatch(c -> c <= 32 || c == '"' || c == '<' || c == '>'))) {
            throw invalid("logoUrl must be an https address.");
        }
        Map<String, String> theme = r.theme() == null ? Map.of() : r.theme();
        for (var e : theme.entrySet()) {
            if (!THEME_KEYS.contains(e.getKey()) || e.getValue() == null || !COLOUR.matcher(e.getValue()).matches()) throw invalid("theme colours must be #RRGGBB for primary, accent, background or text.");
        }
        String intro = blank(r.introText()) ? null : r.introText().trim();
        if (intro != null && intro.length() > 500) throw invalid("introText is at most 500 characters.");
        List<String> langs = r.languages() == null || r.languages().isEmpty() ? List.of("en") : r.languages().stream().distinct().toList();
        if (!LANGUAGES.containsAll(langs)) throw invalid("languages must be among " + new java.util.TreeSet<>(LANGUAGES) + ".");
        List<String> origins = r.allowedEmbedOrigins() == null ? List.of() : r.allowedEmbedOrigins().stream().map(String::trim).distinct().toList();
        if (origins.size() > 20 || !origins.stream().allMatch(o -> o.length() <= 255 && ORIGIN.matcher(o).matches())) throw invalid("allowedEmbedOrigins are at most 20 exact origins like https://clinic.example (no path, no wildcard).");
        List<UUID> shown = r.doctorsShown() == null ? List.of() : r.doctorsShown().stream().distinct().toList();
        var bookable = doctors.stream().map(Doctor::doctorId).collect(java.util.stream.Collectors.toSet());
        if (!bookable.containsAll(shown)) throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "unknown-doctor", "Unknown doctor", "doctorsShown may only name this clinic's bookable doctors.");
        if (r.published() && shown.isEmpty()) throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "no-doctors", "No doctors", "Choose at least one doctor before publishing.");
        var before = read(tid);
        String domainStatus = domain == null ? "none" : domain.equals(before.map(Site::customDomain).orElse(null)) ? before.get().domainStatus() : "pending_dns";
        String themeJson;
        try {
            themeJson = json.writeValueAsString(theme);
        } catch (JsonProcessingException e) {
            throw invalid("theme is not valid.");
        }
        try {
        jdbc.update("""
                INSERT INTO branded_sites (tenant_id, slug, custom_domain, domain_status, logo_url, theme, intro_text, doctors_shown, languages, allowed_embed_origins, status, published_at, updated_by)
                VALUES (?,?,?,?,?,?::jsonb,?,?,?,?,?, CASE WHEN ? THEN now() END, ?)
                ON CONFLICT (tenant_id) DO UPDATE SET slug = EXCLUDED.slug, custom_domain = EXCLUDED.custom_domain, domain_status = EXCLUDED.domain_status,
                  logo_url = EXCLUDED.logo_url, theme = EXCLUDED.theme, intro_text = EXCLUDED.intro_text, doctors_shown = EXCLUDED.doctors_shown,
                  languages = EXCLUDED.languages, allowed_embed_origins = EXCLUDED.allowed_embed_origins, status = EXCLUDED.status,
                  published_at = CASE WHEN EXCLUDED.status = 'published' THEN coalesce(branded_sites.published_at, now()) END,
                  updated_by = EXCLUDED.updated_by, updated_at = now()""",
                tid, slug, domain, domainStatus, logo, themeJson, intro, uuidArray(shown), textArray(langs), textArray(origins),
                r.published() ? "published" : "draft", r.published(), staffId);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // RLS hides other clinics' rows, so the unique index is the only check; one answer for a slug and a domain.
            throw new ApiException(HttpStatus.CONFLICT, "name-taken", "Name taken", "That page address or domain is already in use.");
        }
        var actor = actors.findActor(tid, staffId).orElseThrow();
        Map<String, Object> was = new LinkedHashMap<>();
        before.ifPresent(b -> { was.put("slug", b.slug()); was.put("published", b.published()); });
        audit.record(tid, "staff", staffId, actor.name(), actor.role(), null, "booking_page.updated", "clinic", tid, was,
                Map.of("slug", slug, "published", r.published(), "doctors", shown.size(), "embedOrigins", origins.size(), "customDomain", domain == null ? "" : domain));
        return get();
    }

    @Transactional
    Optional<Site> read(UUID tid) {
        return jdbc.query("SELECT slug, custom_domain, domain_status, logo_url, theme::text, intro_text, doctors_shown, languages, allowed_embed_origins, status FROM branded_sites WHERE tenant_id = ?",
                (rs, i) -> new Site(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), parseTheme(rs.getString(5)), rs.getString(6),
                        uuids(rs.getArray(7)), strings(rs.getArray(8)), strings(rs.getArray(9)), "published".equals(rs.getString(10)), true), tid).stream().findFirst();
    }

    /** Published slug to tenant (SECURITY DEFINER lookup: the caller has no tenant yet). */
    Optional<UUID> tenantOfSlug(String slug) {
        return Optional.ofNullable(jdbc.queryForObject("SELECT branded_site_tenant(?)", UUID.class, slug));
    }

    private Map<String, String> parseTheme(String s) {
        try {
            return json.readValue(s, STRING_MAP);
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }

    private static List<UUID> uuids(Array a) throws java.sql.SQLException {
        var out = new ArrayList<UUID>();
        if (a != null) for (Object o : (Object[]) a.getArray()) out.add((UUID) o);
        return out;
    }

    private static List<String> strings(Array a) throws java.sql.SQLException {
        var out = new ArrayList<String>();
        if (a != null) for (Object o : (Object[]) a.getArray()) out.add((String) o);
        return out;
    }

    private java.sql.Array uuidArray(List<UUID> l) {
        return jdbc.execute((java.sql.Connection c) -> c.createArrayOf("uuid", l.toArray()));
    }

    private java.sql.Array textArray(List<String> l) {
        return jdbc.execute((java.sql.Connection c) -> c.createArrayOf("text", l.toArray()));
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static ApiException invalid(String detail) {
        return new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "validation-failed", "Validation failed", detail);
    }
}
