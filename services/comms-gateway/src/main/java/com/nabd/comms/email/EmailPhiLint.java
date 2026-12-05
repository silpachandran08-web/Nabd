package com.nabd.comms.email;

import org.springframework.jdbc.core.JdbcTemplate;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * COM-029.2 (COM-014's rules for email): nothing medical may sit in a subject line or the first lines of a mail; the document stays behind
 * a secure link. The deny words are email_lint_rules (a copy of Core's list, any language); Latin terms match as whole words, Indic and
 * Arabic terms as substrings. Rules are read per call (small reference table). HTML tags are dropped before matching.
 */
public final class EmailPhiLint {

    private static final Pattern LATIN = Pattern.compile("[\\p{IsLatin}\\p{N} \\-]+");
    private static final Pattern INVISIBLE = Pattern.compile("[\\u200B-\\u200D\\uFEFF\\u00AD\\u064B-\\u065F\\u0670\\u0640]");
    private static final Pattern TAGS = Pattern.compile("<[^>]*>");

    private final JdbcTemplate jdbc;

    public EmailPhiLint(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static String normalise(String s) {
        String n = Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFKC);
        return INVISIBLE.matcher(n).replaceAll("").replaceAll("\\s+", " ").strip();
    }

    /** @return the deny phrases found in the subject and body (empty = clean) */
    public List<String> lint(String subject, String bodyHtml, String bodyText) {
        String text = normalise(subject + " " + TAGS.matcher(bodyHtml == null ? "" : bodyHtml).replaceAll(" ") + " " + bodyText);
        List<String> found = new ArrayList<>();
        for (String raw : jdbc.queryForList("SELECT pattern FROM email_lint_rules", String.class)) {
            String p = normalise(raw);
            if (p.isEmpty()) {
                continue;
            }
            String regex = LATIN.matcher(p).matches() ? "(?<![\\p{L}\\p{N}])" + Pattern.quote(p) + "(?![\\p{L}\\p{N}])" : Pattern.quote(p);
            if (Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(text).find() && !found.contains(p)) {
                found.add(p);
            }
        }
        return found;
    }
}
