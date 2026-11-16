package com.portfolio.hrpayroll.payroll.document;

import com.portfolio.hrpayroll.payroll.document.GlossaryService.Glossary;
import com.portfolio.hrpayroll.payroll.document.GlossaryService.Label;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.GregorianCalendar;
import java.util.Map;
import java.util.TimeZone;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.springframework.stereotype.Component;

/**
 * Renders one bilingual (Bahasa Malaysia / English) payslip PDF from the employee-safe snapshot view and a reviewed glossary
 * (plan section 9). Inputs are only those two plus the stored issue timestamp: no clock, no live employee data, no
 * translation, no host font. Every label comes from the glossary in both languages. Text is set in the bundled Noto Sans
 * Regular and Bold (see {@link PayslipFonts}), embedded in the PDF as subsets through PDFBox. The renderer fails closed: a
 * character the bundled fonts genuinely lack (or a control character) raises {@link UnsupportedTextException} and nothing is
 * produced, so no payslip ever prints a substituted, dropped or changed character. The output is deterministic: the same
 * snapshot, glossary and issue timestamp give identical bytes (fixed metadata and a document ID derived from those inputs).
 */
@Component
public class PayslipRenderer {
    static final String PRODUCER = "hrpayroll-payslip-renderer";

    /** The fixed, ordered fields the payslip prints. The same lists drive the layout and the document ID, so they cannot drift apart. */
    public static final java.util.List<String> DAY_KEYS = java.util.List.of("scheduledNormalWorkingDays", "paidNormalWorkingDays", "annualLeaveDays",
            "unpaidWorkingDays", "prorationEligibleCalendarDays", "prorationCalendarDaysInMonth");
    public static final java.util.List<String> EARNING_KEYS = java.util.List.of("contractualMonthlyRate", "basicPayable", "overtimeMinutes", "overtimePay", "gross");
    public static final java.util.List<String> DEDUCTION_KEYS = java.util.List.of("epf", "socso", "skbbk", "eis", "pcb");
    public static final java.util.List<String> EMPLOYER_KEYS = java.util.List.of("epf", "socso", "eis");

    /** Page geometry in points (A4). Labels and values share one line; both wrap rather than overlap or run off the page. */
    static final float LEFT = 50;
    static final float RIGHT = PDRectangle.A4.getWidth() - 50;
    static final float SECTION_INDENT = 12;
    static final float GUTTER = 14;
    static final float MAX_VALUE_WIDTH = 250;
    static final float BOTTOM = 40;

    /** A monetary value as printed: {@code RM <amount>}, the amount exactly as stored. A missing amount is never printed. */
    static String money(Object amount) {
        String text = amount == null ? "" : String.valueOf(amount).trim();
        if (text.isEmpty() || "null".equals(text)) {
            throw new UnsupportedTextException("A payslip amount is missing.");
        }
        return "RM " + text;
    }

    public byte[] render(OwnPayslipView p, Glossary g, Instant issuedAt) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDDocumentInformation info = doc.getDocumentInformation();
            info.setProducer(PRODUCER);
            info.setCreator(PRODUCER);
            info.setTitle(both(g.label("title")) + " " + p.wageMonth());
            GregorianCalendar created = new GregorianCalendar(TimeZone.getTimeZone(ZoneOffset.UTC));
            created.setTimeInMillis(issuedAt.toEpochMilli());
            info.setCreationDate(created);
            info.setModificationDate(created);

            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            // Embedded (subset) from the bundled files; nothing is looked up on the host.
            PDFont regular = PDType0Font.load(doc, new ByteArrayInputStream(PayslipFonts.regular()), true);
            PDFont bold = PDType0Font.load(doc, new ByteArrayInputStream(PayslipFonts.bold()), true);
            doc.getDocument().setDocumentID(documentId(p, g, issuedAt));
            try (PDPageContentStream out = new PDPageContentStream(doc, page)) {
                Sheet pg = new Sheet(out, regular, bold, PDRectangle.A4.getHeight() - 50);
                pg.line(bold, 15, both(g.label("title")) + " - " + p.wageMonth());
                pg.gap(6);
                pg.pair(g.label("employer"), p.employerName(), 0);
                pg.pair(g.label("employeeName"), p.fullName(), 0);
                pg.pair(g.label("employeeNo"), p.employeeNo(), 0);
                pg.pair(g.label("identity"), "********" + p.identitySuffix(), 0);
                pg.pair(g.label("wageMonth"), p.wageMonth(), 0);
                pg.pair(g.label("paymentDate"), String.valueOf(p.actualPaymentDate()), 0);
                pg.gap(8);
                pg.heading(g.label("dayCounts"));
                Map<String, Object> d = p.dayCounts();
                for (String k : DAY_KEYS) {
                    pg.pair(g.label(k), String.valueOf(d.get(k)), SECTION_INDENT);          // a count, never money
                }
                pg.gap(8);
                pg.heading(g.label("earnings"));
                Map<String, Object> e = p.earnings();
                for (String k : EARNING_KEYS) {
                    pg.pair(g.label(k), "overtimeMinutes".equals(k) ? String.valueOf(e.get(k)) : money(e.get(k)), SECTION_INDENT);
                }
                pg.gap(8);
                pg.heading(g.label("deductions"));
                for (String k : DEDUCTION_KEYS) {
                    pg.pair(g.label(k), money(p.deductions().get(k)), SECTION_INDENT);
                }
                pg.pair(g.label("totalDeductions"), money(p.totalDeductions()), SECTION_INDENT);
                pg.gap(6);
                pg.pairBold(g.label("netPay"), money(p.netPay()), SECTION_INDENT);
                pg.gap(10);
                pg.heading(g.label("employerContributions"));
                for (String k : EMPLOYER_KEYS) {
                    pg.pair(g.label(k), money(p.employerContributionsInformational().get(k)), SECTION_INDENT);
                }
                pg.pair(g.label("employerTotal"), money(p.employerContributionsInformational().get("total")), SECTION_INDENT);
                pg.gap(4);
                pg.line(regular, 8, both(g.label("employerNote")));
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            doc.save(bytes);
            return bytes.toByteArray();
        }
    }

    private static String both(Label l) {
        return l.ms() + " / " + l.en();
    }

    /**
     * A stable /ID derived only from the inputs (PDFBox would otherwise use the current time). It is the first 16 bytes of the
     * SHA-256 of {@link #canonicalIdInput}: a fixed-field, length-prefixed encoding, never a record or map {@code toString()}, so
     * it does not depend on map iteration or insertion order.
     */
    private static COSArray documentId(OwnPayslipView p, Glossary g, Instant issuedAt) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonicalIdInput(p, g, issuedAt));
            byte[] id = java.util.Arrays.copyOf(digest, 16);
            COSArray array = new COSArray();
            array.add(new COSString(id));
            array.add(new COSString(id));
            return array;
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    /**
     * Every rendered snapshot value in a fixed order (the same lists the layout uses; each value as the layout prints it), then the
     * glossary version and checksum and the issue timestamp (seconds and nanoseconds). Every string is written as a 4-byte length
     * and its UTF-8 bytes, so field boundaries are unambiguous.
     */
    public static byte[] canonicalIdInput(OwnPayslipView p, Glossary g, Instant issuedAt) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        put(out, "hrpayroll-payslip-document-id-v1");
        put(out, p.wageMonth());
        put(out, String.valueOf(p.actualPaymentDate()));
        put(out, p.employerName());
        put(out, p.employeeNo());
        put(out, p.fullName());
        put(out, p.identitySuffix());
        for (String k : DAY_KEYS) put(out, String.valueOf(p.dayCounts().get(k)));
        for (String k : EARNING_KEYS) put(out, String.valueOf(p.earnings().get(k)));
        for (String k : DEDUCTION_KEYS) put(out, String.valueOf(p.deductions().get(k)));
        put(out, p.totalDeductions());
        put(out, p.netPay());
        for (String k : EMPLOYER_KEYS) put(out, String.valueOf(p.employerContributionsInformational().get(k)));
        put(out, String.valueOf(p.employerContributionsInformational().get("total")));
        put(out, g.versionId());
        put(out, g.checksum());
        out.writeLong(issuedAt.getEpochSecond());
        out.writeInt(issuedAt.getNano());
        out.flush();
        return bytes.toByteArray();
    }

    private static void put(DataOutputStream out, String value) throws IOException {
        if (value == null) {
            out.writeInt(-1);
            return;
        }
        byte[] b = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    /**
     * Returns the text unchanged if the font has a real glyph for every character, otherwise throws. Control characters, the
     * replacement character and unassigned code points are refused too, and a message never contains the offending value.
     */
    static String exact(PDFont font, String s) throws IOException {
        String text = String.valueOf(s);
        for (int i = 0; i < text.length(); ) {
            char c = text.charAt(i);
            int cp;
            if (Character.isHighSurrogate(c)) {
                // A high surrogate must be followed by a low one; together they are one supplementary code point.
                if (i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                    cp = Character.toCodePoint(c, text.charAt(i + 1));
                    i += 2;
                } else {
                    throw new UnsupportedTextException("A payslip value contains a character that cannot be printed exactly.");
                }
            } else if (Character.isLowSurrogate(c)) {
                throw new UnsupportedTextException("A payslip value contains a character that cannot be printed exactly.");   // a low surrogate with no high one before it
            } else {
                cp = c;
                i++;
            }
            // cp is a whole code point here (never a lone surrogate); it is tested as an int, never cast to char.
            if (Character.isISOControl(cp) || cp == 0xFFFD || !Character.isDefined(cp)) {
                throw new UnsupportedTextException("A payslip value contains a character that cannot be printed exactly.");
            }
        }
        try {
            font.encode(text);       // throws if any character has no glyph in the font
        } catch (IllegalArgumentException e) {
            throw new UnsupportedTextException("A payslip value contains a character the bundled font does not have.");
        }
        return text;
    }

    /** Raised, with no value in the message, when the text cannot be rendered exactly: the document is not issued. */
    public static final class UnsupportedTextException extends RuntimeException {
        UnsupportedTextException(String message) {
            super(message);
        }
    }

    private static final class Sheet {
        private final PDPageContentStream out;
        private final PDFont regular;
        private final PDFont bold;
        private float y;

        Sheet(PDPageContentStream out, PDFont regular, PDFont bold, float top) {
            this.out = out;
            this.regular = regular;
            this.bold = bold;
            this.y = top;
        }

        void gap(float h) {
            y -= h;
        }

        private static float width(PDFont font, float size, String text) throws IOException {
            return font.getStringWidth(exact(font, text)) / 1000f * size;
        }

        /** Greedy word wrap to the given width; a single word wider than the width is split between code points, never cut. */
        private static java.util.List<String> wrap(PDFont font, float size, String text, float max) throws IOException {
            exact(font, text);
            java.util.List<String> lines = new java.util.ArrayList<>();
            StringBuilder cur = new StringBuilder();
            for (String word : text.split(" ", -1)) {
                String candidate = cur.length() == 0 ? word : cur + " " + word;
                if (width(font, size, candidate) <= max) {
                    cur = new StringBuilder(candidate);
                    continue;
                }
                if (cur.length() > 0) {
                    lines.add(cur.toString());
                    cur = new StringBuilder();
                }
                // the word on its own line; split it between code points if it is still too wide
                StringBuilder piece = new StringBuilder();
                for (int cp : word.codePoints().toArray()) {
                    String next = piece + new String(Character.toChars(cp));
                    if (piece.length() > 0 && width(font, size, next) > max) {
                        lines.add(piece.toString());
                        piece = new StringBuilder();
                    }
                    piece.append(Character.toChars(cp));
                }
                cur = piece;
            }
            if (cur.length() > 0 || lines.isEmpty()) lines.add(cur.toString());
            return lines;
        }

        private void ensureRoom(int lines, float leading) {
            if (y - lines * leading < BOTTOM) {
                // Fail closed rather than clip: the payslip does not fit one page.
                throw new IllegalStateException("The payslip does not fit on the page.");
            }
        }

        void line(PDFont font, float size, String text) throws IOException {
            java.util.List<String> lines = wrap(font, size, text, RIGHT - LEFT);
            ensureRoom(lines.size(), size + 4);
            for (String l : lines) {
                out.beginText();
                out.setFont(font, size);
                out.newLineAtOffset(LEFT, y);
                out.showText(exact(font, l));
                out.endText();
                y -= size + 4;
            }
        }

        void heading(Label l) throws IOException {
            ensureRoom(2, 15);
            out.setLineWidth(0.5f);
            out.moveTo(LEFT, y + 12);
            out.lineTo(RIGHT, y + 12);
            out.stroke();
            line(bold, 11, both(l));
        }

        void pair(Label l, String value, float indent) throws IOException {
            row(regular, l, value, indent);
        }

        void pairBold(Label l, String value, float indent) throws IOException {
            row(bold, l, value, indent);
        }

        /** The label on the left and the value right-aligned; each wraps to its own column, so they cannot overlap. */
        private void row(PDFont font, Label l, String value, float indent) throws IOException {
            float size = 9.5f;
            java.util.List<String> values = wrap(font, size, value, MAX_VALUE_WIDTH);
            float widest = 0;
            for (String v : values) widest = Math.max(widest, width(font, size, v));
            float labelMax = (RIGHT - LEFT) - indent - widest - GUTTER;
            java.util.List<String> labels = wrap(font, size, both(l), labelMax);
            int n = Math.max(labels.size(), values.size());
            ensureRoom(n, 14);
            for (int i = 0; i < n; i++) {
                if (i < labels.size()) {
                    out.beginText();
                    out.setFont(font, size);
                    out.newLineAtOffset(LEFT + indent, y);
                    out.showText(exact(font, labels.get(i)));
                    out.endText();
                }
                if (i < values.size()) {
                    out.beginText();
                    out.setFont(font, size);
                    out.newLineAtOffset(RIGHT - width(font, size, values.get(i)), y);
                    out.showText(exact(font, values.get(i)));
                    out.endText();
                }
                y -= 14;
            }
        }
    }
}
