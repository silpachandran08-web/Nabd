package com.nabd.hms.billing.document;

import java.util.List;

/** FIN-030: the estimate as an A4 PDF (same monospace writer as the invoice documents). */
public final class EstimatePdf {

    private EstimatePdf() {
    }

    public static byte[] render(List<String> lines) {
        return SimplePdf.render(lines, 595.3f, 841.9f, 40f, 9f, false);
    }
}
