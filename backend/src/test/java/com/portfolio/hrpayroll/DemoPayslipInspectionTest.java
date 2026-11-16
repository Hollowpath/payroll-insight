package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.payroll.document.PayslipFields;
import java.awt.image.BufferedImage;
import java.io.File;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import javax.imageio.ImageIO;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Opt-in inspection of a payslip PDF that the real application issued and the employee downloaded (demo database only). Reads
 * {@code downloaded-payslip.pdf} and {@code details.json} (the employee's own payslip view) from {@code -DdemoPdf.dir}, renders page 1
 * to a PNG, and checks the real document: layout, exact labels from the released glossary resource, RM on every money value and on
 * no count, values equal to the employee's view, embedded Noto Sans fonts, one page, no substitution. Skipped unless the property is set.
 */
class DemoPayslipInspectionTest {
    @Test
    @EnabledIfSystemProperty(named = "demoPdf.dir", matches = ".+")
    void theDownloadedPayslipIsCleanAndMatchesTheEmployeesView() throws Exception {
        System.setProperty("java.awt.headless", "true");
        Path dir = Path.of(System.getProperty("demoPdf.dir"));
        byte[] pdf = Files.readAllBytes(dir.resolve("downloaded-payslip.pdf"));
        JsonNode d = JsonMapper.builder().build().readTree(Files.readString(dir.resolve("details.json"), StandardCharsets.UTF_8));
        JsonNode glossary;
        byte[] gbytes;
        try (var in = DemoPayslipInspectionTest.class.getResourceAsStream("/payslip-glossary/PSG-2026-01.json")) {
            gbytes = in.readAllBytes();
            glossary = JsonMapper.builder().build().readTree(new String(gbytes, StandardCharsets.UTF_8));
        }
        String gsha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(gbytes));
        StringBuilder report = new StringBuilder();
        report.append("pdf sha256 ").append(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pdf))).append(", ").append(pdf.length).append(" bytes\n");
        report.append("glossary resource sha256 ").append(gsha).append("\n");

        List<String> problems = new ArrayList<>(PayslipLayoutChecker.problems(pdf));
        problems.addAll(PayslipLayoutChecker.renderProblems(pdf, 130f));
        List<String> lines = PayslipLayoutChecker.lines(pdf);

        java.util.function.Function<String, String> both = (k) -> glossary.path("fields").path(k).path("ms").asText() + " / " + glossary.path("fields").path(k).path("en").asText();
        if (!lines.get(0).equals(both.apply("title") + " - " + d.path("wageMonth").asText())) problems.add("title line is: " + lines.get(0));

        // label + value rows: the value must follow the exact approved label, in RM for money and plain for counts, equal to the employee's view
        record Row(String key, JsonNode value, boolean money) {}
        List<Row> rows = new ArrayList<>();
        for (String k : new String[] {"scheduledNormalWorkingDays", "paidNormalWorkingDays", "annualLeaveDays", "unpaidWorkingDays", "prorationEligibleCalendarDays", "prorationCalendarDaysInMonth"}) {
            rows.add(new Row(k, d.path("dayCounts").path(k), false));
        }
        for (String k : new String[] {"contractualMonthlyRate", "basicPayable", "overtimeMinutes", "overtimePay", "gross"}) {
            rows.add(new Row(k, d.path("earnings").path(k), !k.equals("overtimeMinutes")));
        }
        for (String k : new String[] {"epf", "socso", "skbbk", "eis", "pcb"}) rows.add(new Row(k, d.path("deductions").path(k), true));
        rows.add(new Row("totalDeductions", d.path("totalDeductions"), true));
        rows.add(new Row("netPay", d.path("netPay"), true));
        int from = 0;
        for (Row r : rows) {
            String label = both.apply(r.key());
            int at = -1;
            for (int i = from; i < lines.size(); i++) {
                if (lines.get(i).startsWith(label + " ")) {
                    at = i;
                    break;
                }
            }
            if (at < 0) {
                problems.add("row not found with the exact approved label: " + label);
                continue;
            }
            from = at + 1;
            String printed = lines.get(at).substring(label.length() + 1);
            if (r.money()) {
                if (!printed.matches("RM \\d+\\.\\d{2}")) problems.add("not RM money: '" + printed + "' for " + r.key());
                else if (new BigDecimal(printed.substring(3)).compareTo(new BigDecimal(r.value().asText())) != 0) problems.add("value differs from the employee's view for " + r.key());
            } else if (!printed.matches("\\d+") || new BigDecimal(printed).compareTo(new BigDecimal(r.value().asText())) != 0) {
                problems.add("count wrong or carrying RM: '" + printed + "' for " + r.key());
            }
            report.append(String.format("%-34s %s%n", r.key(), lines.get(at)));
        }
        // the employer section: heading, then the three contributions and the total, each in RM, under the employer heading
        int employerHeading = lines.indexOf(both.apply("employerContributions"));
        int deductionHeading = lines.indexOf(both.apply("deductions"));
        if (employerHeading < 0 || deductionHeading < 0 || employerHeading < deductionHeading) problems.add("section headings missing or out of order");
        for (String k : new String[] {"epf", "socso", "eis", "employerTotal"}) {
            String label = both.apply(k);
            int at = -1;
            for (int i = Math.max(employerHeading, 0); i < lines.size(); i++) if (lines.get(i).startsWith(label + " RM ")) { at = i; break; }
            if (at < 0) problems.add("employer row missing under the employer heading: " + label);
            else report.append(String.format("employer %-26s %s%n", k, lines.get(at)));
        }
        for (String k : PayslipFields.KEYS) {
            if (glossary.path("fields").path(k).path("ms").asText().isBlank()) problems.add("glossary label blank for " + k);
        }
        String note = both.apply("employerNote");
        if (!lines.contains(note)) problems.add("closing note missing or altered");
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            String text = String.join("\n", lines);
            if (text.contains("?") || text.indexOf('�') >= 0) problems.add("question mark or replacement character in the text");
            for (var n : doc.getPage(0).getResources().getFontNames()) {
                PDFont f = doc.getPage(0).getResources().getFont(n);
                if (!f.isEmbedded() || !f.getName().contains("NotoSans")) problems.add("font is not an embedded Noto Sans: " + f.getName());
            }
            BufferedImage img = new PDFRenderer(doc).renderImageWithDPI(0, 130, ImageType.RGB);
            File png = dir.resolve("downloaded-payslip-page1.png").toFile();
            ImageIO.write(img, "png", png);
            BufferedImage back = ImageIO.read(png);
            problems.addAll(PayslipLayoutChecker.imageProblems(doc, back, 130f));
            report.append("page image ").append(img.getWidth()).append("x").append(img.getHeight()).append("\n");
        }
        report.append(problems.isEmpty() ? "NO PROBLEMS\n" : "PROBLEMS: " + problems + "\n");
        Files.writeString(dir.resolve("inspection.txt"), report.toString(), StandardCharsets.UTF_8);
        assertThat(problems).isEmpty();
    }
}
