package com.nabd.hms.organization.export;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * ADM-015: the export archive (zip), written straight to the stream it is given (a temp file in the worker), so memory stays flat
 * whatever the clinic's size: rows are written as they are read, each file's row count, size and SHA-256 are counted on the way
 * through and listed in manifest.json (written last), so the owner can check the archive against the clinic's own counts.
 * CSV is RFC 4180; XLSX is a minimal SpreadsheetML workbook (inline strings, no dependency); NDJSON is one JSON object per line.
 */
final class ExportArchive {

    /** A destination for the rows of one table: header() once, then row() per row. */
    interface RowSink {
        void header(List<String> columns);

        void row(List<Object> cells);
    }

    record Sheet(String name, Consumer<RowSink> fill) {
    }

    record Entry(String file, long rows, long bytes, String sha256) {
    }

    private final ZipOutputStream zip;
    private final List<Entry> entries = new ArrayList<>();

    ExportArchive(OutputStream sink) {
        this.zip = new ZipOutputStream(sink);
    }

    /** One archive entry: counts bytes and SHA-256 as they pass. */
    private final class Open extends OutputStream {
        private final String path;
        private final MessageDigest md = digest();
        private long bytes;

        Open(String path) {
            this.path = path;
            try {
                zip.putNextEntry(new ZipEntry(path));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            zip.write(b, off, len);
            md.update(b, off, len);
            bytes += len;
        }

        void end(long rows) {
            try {
                zip.closeEntry();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            entries.add(new Entry(path, rows, bytes, HexFormat.of().formatHex(md.digest())));
        }

        @Override
        public void close() {
            // the archive closes the entry through end(rows)
        }
    }

    void csv(String path, Consumer<RowSink> fill) {
        Open o = new Open(path);
        Writer w = new BufferedWriter(new OutputStreamWriter(o, StandardCharsets.UTF_8), 1 << 16);
        long[] rows = {0};
        fill.accept(new RowSink() {
            public void header(List<String> columns) {
                csvLine(w, new ArrayList<>(columns));
            }

            public void row(List<Object> cells) {
                csvLine(w, cells);
                rows[0]++;
            }
        });
        flush(w);
        o.end(rows[0]);
    }

    void xlsx(String path, List<Sheet> sheets) {
        Open o = new Open(path);
        long rows = 0;
        try {
            ZipOutputStream x = new ZipOutputStream(o);
            StringBuilder types = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>");
            StringBuilder wb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                    + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets>");
            StringBuilder rels = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
            for (int i = 0; i < sheets.size(); i++) {
                Sheet t = sheets.get(i);
                int n = i + 1;
                types.append("<Override PartName=\"/xl/worksheets/sheet").append(n).append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>");
                wb.append("<sheet name=\"").append(xml(t.name().length() > 31 ? t.name().substring(0, 31) : t.name())).append("\" sheetId=\"").append(n).append("\" r:id=\"rId").append(n).append("\"/>");
                rels.append("<Relationship Id=\"rId").append(n).append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet").append(n).append(".xml\"/>");
                x.putNextEntry(new ZipEntry("xl/worksheets/sheet" + n + ".xml"));
                Writer w = new BufferedWriter(new OutputStreamWriter(x, StandardCharsets.UTF_8), 1 << 16);
                w.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?><worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>");
                long[] r = {0};
                t.fill().accept(new RowSink() {
                    public void header(List<String> columns) {
                        xmlRow(w, new ArrayList<>(columns));
                    }

                    public void row(List<Object> cells) {
                        xmlRow(w, cells);
                        r[0]++;
                    }
                });
                w.write("</sheetData></worksheet>");
                w.flush();
                x.closeEntry();
                rows += r[0];
            }
            put(x, "[Content_Types].xml", types.append("</Types>").toString());
            put(x, "_rels/.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>");
            put(x, "xl/workbook.xml", wb.append("</sheets></workbook>").toString());
            put(x, "xl/_rels/workbook.xml.rels", rels.append("</Relationships>").toString());
            x.finish();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        o.end(rows);
    }

    /** One JSON document per line; the caller passes each line without the newline. */
    void ndjson(String path, Consumer<Consumer<String>> fill) {
        Open o = new Open(path);
        Writer w = new BufferedWriter(new OutputStreamWriter(o, StandardCharsets.UTF_8), 1 << 16);
        long[] rows = {0};
        fill.accept(l -> {
            try {
                w.write(l);
                w.write('\n');
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            rows[0]++;
        });
        flush(w);
        o.end(rows[0]);
    }

    void add(String path, byte[] data, long rows) {
        Open o = new Open(path);
        try {
            o.write(data, 0, data.length);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        o.end(rows);
    }

    List<Entry> entries() {
        return List.copyOf(entries);
    }

    /** Writes manifest.json last (it is not listed in itself) and finishes the archive; the sink is closed by the caller. */
    void finish(String manifestJson) {
        try {
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(manifestJson.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.finish();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Map<String, Object> manifestEntry(Entry e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("file", e.file());
        m.put("rows", e.rows());
        m.put("bytes", e.bytes());
        m.put("sha256", e.sha256());
        return m;
    }

    static String sha256(byte[] data) {
        return HexFormat.of().formatHex(digest().digest(data));
    }

    static String sha256(Path file) {
        MessageDigest md = digest();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] b = new byte[1 << 16];
            for (int n; (n = in.read(b)) > 0; ) {
                md.update(b, 0, n);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void flush(Writer w) {
        try {
            w.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void csvLine(Writer sb, List<Object> cells) {
        try {
            for (int i = 0; i < cells.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                String v = cells.get(i) == null ? "" : String.valueOf(cells.get(i));
                sb.append(v.matches("^[^,\"\r\n]*$") && !v.startsWith("=") && !v.startsWith("+") && !v.startsWith("@") ? v
                        : "\"" + (v.startsWith("=") || v.startsWith("+") || v.startsWith("@") ? "'" : "") + v.replace("\"", "\"\"") + "\""); // no formula injection
            }
            sb.append("\r\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void xmlRow(Writer s, List<Object> cells) {
        try {
            s.append("<row>");
            for (Object c : cells) {
                s.append("<c t=\"inlineStr\"><is><t xml:space=\"preserve\">").append(xml(c == null ? "" : String.valueOf(c))).append("</t></is></c>");
            }
            s.append("</row>");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void put(ZipOutputStream x, String name, String body) throws IOException {
        x.putNextEntry(new ZipEntry(name));
        x.write(body.getBytes(StandardCharsets.UTF_8));
        x.closeEntry();
    }

    private static String xml(String v) {
        StringBuilder b = new StringBuilder(v.length());
        for (char ch : v.toCharArray()) {
            switch (ch) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                default -> {
                    if (ch >= 0x20 || ch == '\t' || ch == '\n' || ch == '\r') {
                        b.append(ch);
                    }
                }
            }
        }
        return b.toString();
    }
}
