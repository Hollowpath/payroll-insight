package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.portfolio.hrpayroll.payroll.document.GlossaryService.Glossary;
import com.portfolio.hrpayroll.payroll.document.GlossaryService.Label;
import com.portfolio.hrpayroll.payroll.document.PayslipFields;
import com.portfolio.hrpayroll.payroll.document.PayslipFonts;
import com.portfolio.hrpayroll.payroll.document.PayslipRenderer;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

/** The bundled Noto Sans fonts: exact text, embedded fonts, accented and extended Latin, fail-closed for missing glyphs, determinism. */
class PayslipRendererTest {
    final PayslipRenderer renderer = new PayslipRenderer();
    static final Instant ISSUED = Instant.parse("2026-01-30T10:30:00Z");

    static Glossary glossary(String netPayMs) {
        Map<String, Label> labels = new LinkedHashMap<>();
        for (String k : PayslipFields.KEYS) labels.put(k, new Label("TEST-MS " + k, "TEST-EN " + k));
        if (netPayMs != null) labels.put("netPay", new Label(netPayMs, "TEST-EN netPay"));
        return new Glossary("PSG-TEST-1", "a".repeat(64), labels);
    }

    static OwnPayslipView view(String name) {
        Map<String, Object> days = new LinkedHashMap<>();
        for (String k : new String[] {"scheduledNormalWorkingDays", "paidNormalWorkingDays", "annualLeaveDays", "unpaidWorkingDays",
                "prorationEligibleCalendarDays", "prorationCalendarDaysInMonth"}) days.put(k, 22);
        Map<String, Object> earnings = new LinkedHashMap<>();
        for (String k : new String[] {"contractualMonthlyRate", "basicPayable", "overtimeMinutes", "overtimePay", "gross"}) earnings.put(k, "4000.00");
        Map<String, Object> deductions = new LinkedHashMap<>();
        for (String k : new String[] {"epf", "socso", "skbbk", "eis", "pcb"}) deductions.put(k, "10.00");
        Map<String, Object> employer = new LinkedHashMap<>();
        for (String k : new String[] {"epf", "socso", "eis", "total"}) employer.put(k, "20.00");
        return new OwnPayslipView(UUID.fromString("00000000-0000-0000-0000-000000000001"), "2026-01", LocalDate.of(2026, 1, 30),
                "Example Sdn Bhd (synthetic)", "EMP-0001", name, "2222", days, earnings, Map.of("epf", "440.00", "socso", "19.75", "skbbk", "0.00", "eis", "7.90", "pcb", "50.00"),
                "517.65", "3482.35", Map.of("epf", "520.00", "socso", "69.15", "eis", "7.90", "total", "597.05"));
    }

    static String text(byte[] pdf) throws IOException {
        try (PDDocument d = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(d);
        }
    }

    @Test
    void theBundledFontFilesAreTheRecordedOnesAndTheLicenceIsPresent() throws Exception {
        assertThat(sha(PayslipFonts.regular())).isEqualTo(PayslipFonts.REGULAR_SHA256);
        assertThat(sha(PayslipFonts.bold())).isEqualTo(PayslipFonts.BOLD_SHA256);
        try (var in = PayslipRendererTest.class.getResourceAsStream("/fonts/OFL.txt")) {
            String ofl = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(ofl).contains("SIL OPEN FONT LICENSE Version 1.1").contains("The Noto Project Authors");
            assertThat(sha(ofl.getBytes(StandardCharsets.UTF_8))).isEqualTo("cee9892f9f0cc8fe882c9e9537ee6a89621d86ee7ceaf70b02e2b2b1c25c061a");
        }
        try (var in = PayslipRendererTest.class.getResourceAsStream("/fonts/SOURCES.txt")) {
            String sources = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(sources).contains(PayslipFonts.REGULAR_SHA256).contains(PayslipFonts.BOLD_SHA256).contains("NotoSans-v2.015");
        }
    }

    static String sha(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    @Test
    void accentedAndExtendedLatinGreekAndCyrillicTextIsRenderedExactly() throws Exception {
        for (String name : new String[] {"José Muñoz", "Zoë Çelik", "Ångström Østergaard", "Łukasz Đorđević",
                "Şahin Župan", "Straße François", "Αλέξανδρος", "Владимир"}) {
            byte[] pdf = renderer.render(view(name), glossary(null), ISSUED);
            String t = text(pdf);
            assertThat(t).as(name).contains(name).doesNotContain("?");
            assertThat(t).contains("TEST-MS title / TEST-EN title").contains("3482.35").contains("********2222");
        }
    }

    @Test
    void theFontsAreEmbeddedNotReferencedAndNoHostFontOrStandardFontIsUsed() throws Exception {
        byte[] pdf = renderer.render(view("José Muñoz"), glossary(null), ISSUED);
        try (PDDocument d = Loader.loadPDF(pdf)) {
            PDPage page = d.getPage(0);
            Set<String> names = new TreeSet<>();
            for (COSName n : page.getResources().getFontNames()) {
                PDFont f = page.getResources().getFont(n);
                assertThat(f).isInstanceOf(PDType0Font.class);
                assertThat(f.isEmbedded()).as(f.getName()).isTrue();
                assertThat(f.isStandard14()).isFalse();
                names.add(f.getName());
            }
            assertThat(names).hasSize(2);
            assertThat(names).allMatch((n) -> n.contains("+NotoSans-"));                 // a subset of the bundled family
            assertThat(names).anyMatch((n) -> n.endsWith("NotoSans-Regular")).anyMatch((n) -> n.endsWith("NotoSans-Bold"));
        }
        // Each font carries its own font program (a FontFile2 stream), not a reference to a host font.
        try (PDDocument d = Loader.loadPDF(pdf)) {
            for (COSName n : d.getPage(0).getResources().getFontNames()) {
                PDType0Font f = (PDType0Font) d.getPage(0).getResources().getFont(n);
                assertThat(f.getDescendantFont().getFontDescriptor().getFontFile2()).as(f.getName()).isNotNull();
                assertThat(f.getDescendantFont().getFontDescriptor().getFontFile2().toByteArray().length).isPositive();
            }
        }
        assertThat(new String(pdf, StandardCharsets.ISO_8859_1)).doesNotContain("Helvetica").doesNotContain("Arial");
    }

    @Test
    void aCharacterTheBundledFontsLackFailsClosedWithNoOutputAndNoSubstitution() {
        // CJK, Arabic, Thai, Devanagari, an emoji and a private-use character have no glyph in Noto Sans.
        for (String bad : new String[] {"李小明", "محمد", "สมชาย", "राज", "Smile 😀", "AB"}) {
            var e = assertThrows(PayslipRenderer.UnsupportedTextException.class, () -> renderer.render(view(bad), glossary(null), ISSUED), bad);
            assertThat(e.getMessage()).doesNotContain(bad);
        }
        // A glossary label is held to the same rule, not just the name.
        assertThrows(PayslipRenderer.UnsupportedTextException.class, () -> renderer.render(view("Ali"), glossary("干工资"), ISSUED));
        // Control characters, the replacement character and an unpaired surrogate are refused, never dropped.
        for (String bad : new String[] {"A\nB", "A\tB", "A\u0000B", "A\u0085B", "A�B", "A\ud800B"}) {
            assertThrows(PayslipRenderer.UnsupportedTextException.class, () -> renderer.render(view(bad), glossary(null), ISSUED), bad);
        }
    }

    @Test
    void renderingIsDeterministicFromTheSnapshotGlossaryAndIssueTimestamp() throws Exception {
        byte[] a = renderer.render(view("José Muñoz"), glossary(null), ISSUED);
        byte[] b = renderer.render(view("José Muñoz"), glossary(null), ISSUED);
        assertThat(b).isEqualTo(a);                                                   // identical bytes for identical inputs
        assertThat(renderer.render(view("José Muñoz"), glossary(null), ISSUED.plusSeconds(1))).isNotEqualTo(a);   // the issue time is an input
        assertThat(renderer.render(view("José Muñoz K"), glossary(null), ISSUED)).isNotEqualTo(a);
        try (PDDocument d = Loader.loadPDF(a)) {
            assertThat(d.getDocumentInformation().getProducer()).isEqualTo("hrpayroll-payslip-renderer");
            assertThat(d.getDocumentInformation().getCreationDate().getTimeInMillis()).isEqualTo(ISSUED.toEpochMilli());
        }
    }

    // ---- the cached verified font bytes cannot be altered by a caller

    @Test
    void callersGetCopiesSoTheVerifiedCachedFontBytesCannotBeMutated() throws Exception {
        byte[] regular = PayslipFonts.regular();
        byte[] bold = PayslipFonts.bold();
        assertThat(PayslipFonts.regular()).isNotSameAs(regular);
        regular[0] ^= 0x7f;
        regular[regular.length / 2] ^= 0x7f;
        bold[10] ^= 0x7f;
        java.util.Arrays.fill(bold, (byte) 0);
        // Fresh calls still return the verified bytes, and rendering still works from them.
        assertThat(sha(PayslipFonts.regular())).isEqualTo(PayslipFonts.REGULAR_SHA256);
        assertThat(sha(PayslipFonts.bold())).isEqualTo(PayslipFonts.BOLD_SHA256);
        assertThat(text(renderer.render(view("Ali"), glossary(null), ISSUED))).contains("Ali");
    }

    // ---- the document ID is a canonical function of the values, not of map order or toString()

    /** The same logical snapshot with every map built in a chosen order and implementation. */
    static OwnPayslipView ordered(String name, java.util.function.Supplier<Map<String, Object>> make, boolean reverse) {
        OwnPayslipView base = view(name);
        return new OwnPayslipView(base.runId(), base.wageMonth(), base.actualPaymentDate(), base.employerName(), base.employeeNo(), base.fullName(),
                base.identitySuffix(), rebuild(base.dayCounts(), make, reverse), rebuild(base.earnings(), make, reverse),
                rebuild(base.deductions(), make, reverse), base.totalDeductions(), base.netPay(),
                rebuild(base.employerContributionsInformational(), make, reverse));
    }

    static Map<String, Object> rebuild(Map<String, Object> in, java.util.function.Supplier<Map<String, Object>> make, boolean reverse) {
        java.util.List<Map.Entry<String, Object>> entries = new java.util.ArrayList<>(in.entrySet());
        if (reverse) java.util.Collections.reverse(entries);
        Map<String, Object> out = make.get();
        for (var e : entries) out.put(e.getKey(), e.getValue());
        return out;
    }

    @Test
    void logicallyIdenticalSnapshotsWithDifferentMapOrderGiveIdenticalPdfBytes() throws Exception {
        byte[] reference = renderer.render(view("Jos\u00e9 Mu\u00f1oz"), glossary(null), ISSUED);
        var forward = ordered("Jos\u00e9 Mu\u00f1oz", LinkedHashMap::new, false);
        var reversed = ordered("Jos\u00e9 Mu\u00f1oz", LinkedHashMap::new, true);
        var sortedDescending = ordered("Jos\u00e9 Mu\u00f1oz", () -> new java.util.TreeMap<String, Object>(java.util.Comparator.reverseOrder()), false);
        var hashed = ordered("Jos\u00e9 Mu\u00f1oz", java.util.HashMap::new, true);
        // The maps really do iterate differently, so the test is meaningful.
        assertThat(java.util.List.copyOf(forward.earnings().keySet())).isNotEqualTo(java.util.List.copyOf(reversed.earnings().keySet()));
        assertThat(java.util.List.copyOf(forward.earnings().keySet())).isNotEqualTo(java.util.List.copyOf(sortedDescending.earnings().keySet()));
        assertThat(forward.toString()).isNotEqualTo(reversed.toString());                // toString() would differ: the ID must not use it
        for (OwnPayslipView v : new OwnPayslipView[] {forward, reversed, sortedDescending, hashed}) {
            assertThat(renderer.render(v, glossary(null), ISSUED)).isEqualTo(reference);
        }
    }

    @Test
    void theDocumentIdCoversEveryRenderedValueTheGlossaryAndTheIssueTime() throws Exception {
        OwnPayslipView b = view("Ali");
        byte[] reference = renderer.render(b, glossary(null), ISSUED);
        java.util.List<OwnPayslipView> changed = new java.util.ArrayList<>();
        changed.add(new OwnPayslipView(b.runId(), "2026-02", b.actualPaymentDate(), b.employerName(), b.employeeNo(), b.fullName(), b.identitySuffix(), b.dayCounts(), b.earnings(), b.deductions(), b.totalDeductions(), b.netPay(), b.employerContributionsInformational()));
        changed.add(new OwnPayslipView(b.runId(), b.wageMonth(), b.actualPaymentDate().plusDays(1), b.employerName(), b.employeeNo(), b.fullName(), b.identitySuffix(), b.dayCounts(), b.earnings(), b.deductions(), b.totalDeductions(), b.netPay(), b.employerContributionsInformational()));
        changed.add(new OwnPayslipView(b.runId(), b.wageMonth(), b.actualPaymentDate(), b.employerName(), b.employeeNo(), b.fullName(), "3333", b.dayCounts(), b.earnings(), b.deductions(), b.totalDeductions(), b.netPay(), b.employerContributionsInformational()));
        changed.add(new OwnPayslipView(b.runId(), b.wageMonth(), b.actualPaymentDate(), b.employerName(), b.employeeNo(), b.fullName(), b.identitySuffix(), b.dayCounts(), b.earnings(), b.deductions(), b.totalDeductions(), "3482.36", b.employerContributionsInformational()));
        Map<String, Object> days = new LinkedHashMap<>(b.dayCounts());
        days.put("annualLeaveDays", 1);
        changed.add(new OwnPayslipView(b.runId(), b.wageMonth(), b.actualPaymentDate(), b.employerName(), b.employeeNo(), b.fullName(), b.identitySuffix(), days, b.earnings(), b.deductions(), b.totalDeductions(), b.netPay(), b.employerContributionsInformational()));
        Map<String, Object> earnings = new LinkedHashMap<>(b.earnings());
        earnings.put("overtimePay", "37.50");
        changed.add(new OwnPayslipView(b.runId(), b.wageMonth(), b.actualPaymentDate(), b.employerName(), b.employeeNo(), b.fullName(), b.identitySuffix(), b.dayCounts(), earnings, b.deductions(), b.totalDeductions(), b.netPay(), b.employerContributionsInformational()));
        Map<String, Object> deductions = new LinkedHashMap<>(b.deductions());
        deductions.put("pcb", "51.00");
        changed.add(new OwnPayslipView(b.runId(), b.wageMonth(), b.actualPaymentDate(), b.employerName(), b.employeeNo(), b.fullName(), b.identitySuffix(), b.dayCounts(), b.earnings(), deductions, b.totalDeductions(), b.netPay(), b.employerContributionsInformational()));
        Map<String, Object> employer = new LinkedHashMap<>(b.employerContributionsInformational());
        employer.put("total", "597.06");
        changed.add(new OwnPayslipView(b.runId(), b.wageMonth(), b.actualPaymentDate(), b.employerName(), b.employeeNo(), b.fullName(), b.identitySuffix(), b.dayCounts(), b.earnings(), b.deductions(), b.totalDeductions(), b.netPay(), employer));
        for (OwnPayslipView v : changed) {
            assertThat(renderer.render(v, glossary(null), ISSUED)).isNotEqualTo(reference);
        }
        // The glossary version, its checksum and the issue time are inputs too.
        Glossary otherVersion = new Glossary("PSG-TEST-2", "a".repeat(64), glossary(null).labels());
        Glossary otherChecksum = new Glossary("PSG-TEST-1", "b".repeat(64), glossary(null).labels());
        assertThat(renderer.render(b, otherVersion, ISSUED)).isNotEqualTo(reference);
        assertThat(renderer.render(b, otherChecksum, ISSUED)).isNotEqualTo(reference);
        assertThat(renderer.render(b, glossary(null), ISSUED.plusNanos(1_000))).isNotEqualTo(reference);
        // Field boundaries are unambiguous: moving text between two adjacent fields changes the ID input.
        OwnPayslipView x = new OwnPayslipView(b.runId(), b.wageMonth(), b.actualPaymentDate(), "AB", "C", b.fullName(), b.identitySuffix(), b.dayCounts(), b.earnings(), b.deductions(), b.totalDeductions(), b.netPay(), b.employerContributionsInformational());
        OwnPayslipView y = new OwnPayslipView(b.runId(), b.wageMonth(), b.actualPaymentDate(), "A", "BC", b.fullName(), b.identitySuffix(), b.dayCounts(), b.earnings(), b.deductions(), b.totalDeductions(), b.netPay(), b.employerContributionsInformational());
        assertThat(PayslipRenderer.canonicalIdInput(x, glossary(null), ISSUED)).isNotEqualTo(PayslipRenderer.canonicalIdInput(y, glossary(null), ISSUED));
    }

    // ---- surrogates: malformed UTF-16 is detected directly; valid pairs reach the font's own glyph check

    static final String MALFORMED = "A payslip value contains a character that cannot be printed exactly.";
    static final String NO_GLYPH = "A payslip value contains a character the bundled font does not have.";

    @Test
    void unpairedSurrogatesAreRefusedAsMalformedWithoutEchoingThem() {
        for (String bad : new String[] {"A\ud83dB", "A\ude00B", "\ud83d", "\ude00", "AB\ud83d", "\ude00AB", "A\ud83d\ud83d\ude00B", "A\ude00\ud83dB"}) {
            var e = assertThrows(PayslipRenderer.UnsupportedTextException.class, () -> renderer.render(view(bad), glossary(null), ISSUED), bad);
            assertThat(e.getMessage()).isEqualTo(MALFORMED).doesNotContain("\ud83d").doesNotContain("\ude00");
        }
    }

    @Test
    void aValidSurrogatePairIsNotMalformedAndFailsOnlyBecauseTheFontLacksItsGlyph() {
        // U+1F600 (emoji) and U+20000 (a CJK ideograph) are well-formed pairs that Noto Sans has no glyph for.
        for (String pair : new String[] {"Smile \ud83d\ude00", "\ud840\udc00", "A\ud83d\ude00B"}) {
            var e = assertThrows(PayslipRenderer.UnsupportedTextException.class, () -> renderer.render(view(pair), glossary(null), ISSUED), pair);
            assertThat(e.getMessage()).isEqualTo(NO_GLYPH).isNotEqualTo(MALFORMED);                 // the reason is the missing glyph
        }
        // A supplementary code point whose low 16 bits fall in the surrogate range is still not mistaken for a surrogate
        // (U+1D800 cast to char would be 0xD800): it also reaches the glyph check.
        String tricky = new String(Character.toChars(0x1D800));
        var e = assertThrows(PayslipRenderer.UnsupportedTextException.class, () -> renderer.render(view("A" + tricky), glossary(null), ISSUED));
        assertThat(e.getMessage()).isEqualTo(NO_GLYPH);
    }

    /** The first supplementary code point that both bundled fonts have a glyph for, or -1 (discovered from the fonts' own cmaps). */
    static int supportedSupplementary() throws IOException {
        try (var regular = new org.apache.fontbox.ttf.TTFParser().parse(new org.apache.pdfbox.io.RandomAccessReadBuffer(PayslipFonts.regular()));
             var bold = new org.apache.fontbox.ttf.TTFParser().parse(new org.apache.pdfbox.io.RandomAccessReadBuffer(PayslipFonts.bold()))) {
            var r = regular.getUnicodeCmapLookup();
            var b = bold.getUnicodeCmapLookup();
            for (int cp = 0x10000; cp <= 0x1FFFF; cp++) {
                if (Character.isDefined(cp) && !Character.isISOControl(cp) && r.getGlyphId(cp) > 0 && b.getGlyphId(cp) > 0) return cp;
            }
            return -1;
        }
    }

    @Test
    void aSupplementaryCodePointTheBundledFontsDoHaveIsRenderedExactly() throws Exception {
        int cp = supportedSupplementary();
        // Noto Sans 2.015 does contain supplementary glyphs (U+10780..U+107BA, U+1DF00..U+1DF1E): the first is U+10780.
        assertThat(cp).isEqualTo(0x10780);
        String name = "Ali " + new String(Character.toChars(cp)) + " Bin";
        byte[] pdf = renderer.render(view(name), glossary(null), ISSUED);
        assertThat(text(pdf)).contains(name);
    }

    // ---- RM on every monetary value, none on counts; wrapping instead of overlap or clipping

    @Test
    void everyMonetaryValueIsPrintedAsRmAndCountsAreNot() throws Exception {
        String t = String.join(" ", text(renderer.render(view("Ali"), glossary(null), ISSUED)).trim().split("[ \t\r\n]+"));
        // view(): earnings 4000.00 each (overtimeMinutes is a count); deductions 440.00, 19.75, 0.00, 7.90, 50.00; total 517.65; net 3482.35;
        // employer 520.00, 69.15, 7.90 and total 597.05.
        for (String amount : new String[] {"RM 440.00", "RM 19.75", "RM 0.00", "RM 7.90", "RM 50.00", "RM 517.65", "RM 3482.35", "RM 520.00", "RM 69.15", "RM 597.05"}) {
            assertThat(t).contains(amount);
        }
        assertThat(t.split("RM 4000[.]00", -1).length - 1).isEqualTo(4);           // rate, basic, overtime pay, gross; not overtime minutes
        assertThat(t.split("RM 7[.]90", -1).length - 1).isEqualTo(2);              // EIS under deductions and under employer contributions
        assertThat(t).contains("TEST-EN overtimeMinutes 4000.00").doesNotContain("RM 22");   // overtime minutes and day counts carry no RM
        assertThat(t).doesNotContainPattern("TEST-EN (scheduledNormalWorkingDays|paidNormalWorkingDays|annualLeaveDays|unpaidWorkingDays|prorationEligibleCalendarDays|prorationCalendarDaysInMonth) RM");
        // Every printed "RM" is followed by a number, and nothing like "RM null" appears.
        assertThat(t).doesNotContain("RM null").doesNotContainPattern("RM [^0-9]");
    }

    @Test
    void aMissingAmountIsNeverPrintedAsRmNull() {
        OwnPayslipView b = view("Ali");
        Map<String, Object> earnings = new LinkedHashMap<>(b.earnings());
        earnings.remove("gross");
        var e = assertThrows(PayslipRenderer.UnsupportedTextException.class, () -> renderer.render(new OwnPayslipView(b.runId(), b.wageMonth(), b.actualPaymentDate(),
                b.employerName(), b.employeeNo(), b.fullName(), b.identitySuffix(), b.dayCounts(), earnings, b.deductions(), b.totalDeductions(), b.netPay(),
                b.employerContributionsInformational()), glossary(null), ISSUED));
        assertThat(e.getMessage()).isEqualTo("A payslip amount is missing.");
    }

    @Test
    void longNamesLongLabelsAndWideAmountsWrapWithoutOverlapClippingOrSubstitution() throws Exception {
        String longName = "Muhammad Syafiq Hakimi bin Abdul Rahman Al-Haddad @ Muhammad Syafiq Zoë Çelik";
        String unbroken = "Averyveryveryverylongunbrokensurnamewithoutanyspacesatall-José-Muñoz-Đorđević";
        String longLabel = "Hari Kalendar Layak (Pro Rata) dan Hari Tambahan Untuk Pengiraan Yang Sangat Panjang";
        Glossary g = glossaryWith("prorationEligibleCalendarDays", longLabel + " / Eligible calendar days used in the proration of a part month");
        for (String name : new String[] {longName, unbroken, longName + " " + longName}) {
            byte[] pdf = renderer.render(view(name), g, ISSUED);
            assertThat(PayslipLayoutChecker.problems(pdf)).as(name).isEmpty();
            String flat = String.join("", text(pdf).split("[ \t\r\n]+"));
            assertThat(flat).contains(String.join("", name.split(" ")));                        // nothing dropped or substituted
        }
        // A name so long that the payslip cannot fit one page is refused, not clipped.
        String absurd = ("Muhammad ".repeat(400)).trim();
        assertThrows(IllegalStateException.class, () -> renderer.render(view(absurd), glossary(null), ISSUED));
    }

    static Glossary glossaryWith(String key, String ms_en) {
        Map<String, Label> labels = new LinkedHashMap<>(glossary(null).labels());
        String[] parts = ms_en.split(" / ", 2);
        labels.put(key, new Label(parts[0], parts[1]));
        return new Glossary("PSG-TEST-1", "a".repeat(64), labels);
    }

    // ---- regression: a clipped title or a day-count row that lost its beginning / was overwritten by a neighbour's value

    static java.util.List<String> expectedLines(OwnPayslipView v, Glossary g) {
        java.util.List<String> e = new java.util.ArrayList<>();
        e.add(g.label("title").ms() + " / " + g.label("title").en() + " - " + v.wageMonth());
        for (String k : PayslipRenderer.DAY_KEYS) e.add(g.label(k).ms() + " / " + g.label(k).en() + " " + v.dayCounts().get(k));
        for (String k : PayslipRenderer.EARNING_KEYS) {
            e.add(g.label(k).ms() + " / " + g.label(k).en() + " " + ("overtimeMinutes".equals(k) ? "" : "RM ") + v.earnings().get(k));
        }
        for (String k : PayslipRenderer.DEDUCTION_KEYS) e.add(g.label(k).ms() + " / " + g.label(k).en() + " RM " + v.deductions().get(k));
        e.add(g.label("totalDeductions").ms() + " / " + g.label("totalDeductions").en() + " RM " + v.totalDeductions());
        e.add(g.label("netPay").ms() + " / " + g.label("netPay").en() + " RM " + v.netPay());
        for (String k : PayslipRenderer.EMPLOYER_KEYS) e.add(g.label(k).ms() + " / " + g.label(k).en() + " RM " + v.employerContributionsInformational().get(k));
        e.add(g.label("employerTotal").ms() + " / " + g.label("employerTotal").en() + " RM " + v.employerContributionsInformational().get("total"));
        return e;
    }

    @Test
    void theTitleAndEveryDayCountRowAreCompleteOnTheirOwnLine() throws Exception {
        // Day counts that differ row by row, so a value landing on the wrong row cannot go unnoticed.
        OwnPayslipView b = view("Nur Aisyah binti Ahmad");
        Map<String, Object> days = new LinkedHashMap<>();
        int n = 17;
        for (String k : PayslipRenderer.DAY_KEYS) days.put(k, n++);
        OwnPayslipView v = new OwnPayslipView(b.runId(), "2026-01", b.actualPaymentDate(), b.employerName(), b.employeeNo(), b.fullName(), b.identitySuffix(),
                days, b.earnings(), b.deductions(), b.totalDeductions(), b.netPay(), b.employerContributionsInformational());
        byte[] pdf = renderer.render(v, glossary(null), ISSUED);
        assertThat(PayslipLayoutChecker.lineProblems(pdf, expectedLines(v, glossary(null)))).isEmpty();
        // The title is a whole line of its own: the first line, never a fragment such as only its last characters.
        assertThat(PayslipLayoutChecker.lines(pdf).get(0)).isEqualTo("TEST-MS title / TEST-EN title - 2026-01");
        // The checker really does catch the corruption: a title cut to "6-01" and a row without its beginning are not accepted.
        assertThat(PayslipLayoutChecker.lineProblems(pdf, java.util.List.of("6-01"))).isNotEmpty();
        assertThat(PayslipLayoutChecker.lineProblems(pdf, java.util.List.of("working days 19"))).isNotEmpty();
        assertThat(PayslipLayoutChecker.lineProblems(pdf, java.util.List.of("TEST-MS annualLeaveDays / TEST-EN annualLeaveDays 20"))).isNotEmpty();   // another row's value
    }

    @Test
    void theRenderedImageHasInkForEveryGlyphAndNothingInTheMargins() throws Exception {
        for (String name : new String[] {"Ali", "Muhammad Syafiq Hakimi bin Abdul Rahman Al-Haddad @ Muhammad Syafiq", "Jos\u00e9 Mu\u00f1oz"}) {
            byte[] pdf = renderer.render(view(name), glossary(null), ISSUED);
            assertThat(PayslipLayoutChecker.renderProblems(pdf, 130f)).as(name).isEmpty();
            assertThat(PayslipLayoutChecker.renderProblems(pdf, 72f)).as(name + " at 72 dpi").isEmpty();
        }
    }
}

