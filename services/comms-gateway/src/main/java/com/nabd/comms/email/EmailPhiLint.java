package com.nabd.comms.email;

import org.springframework.jdbc.core.JdbcTemplate;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * COM-029.2 (COM-014's rules for email): nothing medical may sit in a subject line or the first lines of a mail; the document stays behind
 * a secure link. The deny words are email_lint_rules (a copy of Core's list, any language); Latin terms match as whole words, Indic and
 * Arabic terms as substrings. Rules are read per call (small reference table). HTML is reduced to text before matching: comments and tags are removed without a space (so an inline split
 * such as diab&lt;b&gt;&lt;/b&gt;etes cannot hide a word), attribute values are linted too, and entities (numeric and named) are decoded.
 */
public final class EmailPhiLint {

    private static final Pattern LATIN = Pattern.compile("[\\p{IsLatin}\\p{N} \\-]+");
    private static final Pattern INVISIBLE = Pattern.compile("[\\u200B-\\u200D\\uFEFF\\u00AD\\u064B-\\u065F\\u0670\\u0640]");
    private static final Pattern COMMENTS = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern TAGS = Pattern.compile("<[^>]*>");
    private static final Pattern ATTR = Pattern.compile("=\\s*(?:\"([^\"]*)\"|'([^']*)')");
    private static final Pattern ENTITY = Pattern.compile("&(?:#(\\d{1,7})|#[xX]([0-9a-fA-F]{1,6})|([A-Za-z][A-Za-z0-9]{1,31}));?");

    private final JdbcTemplate jdbc;

    public EmailPhiLint(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static String normalise(String s) {
        String n = Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFKC);
        return INVISIBLE.matcher(n).replaceAll("").replaceAll("\\s+", " ").strip();
    }

    private static String entities(String s) {
        var m = ENTITY.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String r = m.group();
            try {
                if (m.group(1) != null || m.group(2) != null) {
                    int cp = m.group(1) != null ? Integer.parseInt(m.group(1)) : Integer.parseInt(m.group(2), 16);
                    r = Character.isValidCodePoint(cp) ? new String(Character.toChars(cp)) : "";
                } else {
                    r = switch (m.group(3).toLowerCase()) {
                        case "amp" -> "&";
                        case "lt" -> "<";
                        case "gt" -> ">";
                        case "quot" -> "\"";
                        case "apos" -> "'";
                        case "nbsp", "shy", "zwnj", "zwj" -> " ";
                        default -> r;
                    };
                }
            } catch (NumberFormatException e) { // keep the text as written
            }
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(r));
        }
        return m.appendTail(sb).toString();
    }

    /** Visible text plus attribute values of an HTML body, entities decoded (once, so &amp;amp;x stays literal). */
    static String htmlText(String html) {
        String h = COMMENTS.matcher(html == null ? "" : html).replaceAll("");
        StringBuilder attrs = new StringBuilder();
        var tags = TAGS.matcher(h);
        while (tags.find()) {
            var a = ATTR.matcher(tags.group());
            while (a.find()) {
                attrs.append(' ').append(a.group(1) != null ? a.group(1) : a.group(2));
            }
        }
        return entities(TAGS.matcher(h).replaceAll("") + attrs);
    }

    /** @return the deny phrases found in the subject and body (empty = clean) */
    public List<String> lint(String subject, String bodyHtml, String bodyText) {
        String text = normalise(subject + " " + htmlText(bodyHtml) + " " + bodyText);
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
