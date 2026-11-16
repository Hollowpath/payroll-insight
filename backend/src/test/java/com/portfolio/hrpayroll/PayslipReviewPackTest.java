package com.portfolio.hrpayroll;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.hrpayroll.payroll.document.GlossaryService.Glossary;
import com.portfolio.hrpayroll.payroll.document.GlossaryService.Label;
import com.portfolio.hrpayroll.payroll.document.PayslipFields;
import com.portfolio.hrpayroll.payroll.document.PayslipRenderer;
import com.portfolio.hrpayroll.payroll.web.PayrollManagementViews.OwnPayslipView;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Opt-in generator for the human visual-review pack: renders representative payslips from a PROPOSED glossary file that lives only
 * under planning/ (never a production resource), writes the PDFs and page images, and checks the layout. Run with
 * {@code -DreviewPack.glossary=<json> -DreviewPack.out=<dir>}; without them the test is skipped and nothing is written.
 */
class PayslipReviewPackTest {
    @Test
    @EnabledIfSystemProperty(named = "reviewPack.glossary", matches = ".+")
    void rendersTheReviewPackFromTheProposedGlossaryAndChecksTheLayout() throws Exception {
        System.setProperty("java.awt.headless", "true");
        Path jsonPath = Path.of(System.getProperty("reviewPack.glossary"));
        Path outDir = Path.of(System.getProperty("reviewPack.out"));
        Files.createDirectories(outDir);
        byte[] raw = Files.readAllBytes(jsonPath);
        String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        JsonNode root = JsonMapper.builder().build().readTree(new String(raw, StandardCharsets.UTF_8));
        Map<String, Label> labels = new LinkedHashMap<>();
        for (String k : PayslipFields.KEYS) {
            labels.put(k, new Label(root.path("fields").path(k).path("ms").asText(), root.path("fields").path(k).path("en").asText()));
        }
        assertThat(root.path("fields").size()).isEqualTo(31);
        Glossary g = new Glossary(root.path("version").asText(), checksum, labels);
        Instant issued = Instant.parse("2026-06-30T09:00:00Z");

        Map<String, OwnPayslipView> samples = new LinkedHashMap<>();
        samples.put("A-long-names", view("Syarikat Pembinaan dan Perkhidmatan Kejuruteraan Nusantara Maju (Malaysia) Sdn. Bhd.",
                "Muhammad Syafiq Hakimi bin Abdul Rahman Al-Haddad @ Muhammad Syafiq", "EMP-2026-000123", "4321", "2026-06",
                "26875.00", "25000.00", "540", "1875.00", "26875.00", "2956.25", "69.05", "1.20", "52.90", "3420.60", "6500.00", "20375.00",
                "3493.75", "87.45", "52.90", "3634.10"));
        samples.put("B-typical", view("Example Sdn Bhd (synthetic)", "Nur Aisyah binti Ahmad", "EMP-0007", "2222", "2026-01",
                "2637.50", "2600.00", "120", "37.50", "2637.50", "286.00", "13.15", "0.00", "5.25", "0.00", "304.40", "2333.10",
                "342.00", "46.15", "5.25", "393.40"));
        samples.put("C-accents-and-extremes", view("Kejuruteraan Łukasz & Zoë Çelik Enterprise (Cawangan Pulau Pinang) Berhad",
                "Averyveryveryverylongunbrokensurnamewithoutanyspacesatall José Muñoz-Đorđević", "EMP-9999999999", "9999", "2026-12",
                "9999999.99", "9999999.99", "99999", "9999999.99", "9999999.99", "9999999.99", "9999999.99", "9999999.99", "9999999.99", "9999999.99",
                "9999999.99", "9999999.99", "9999999.99", "9999999.99", "9999999.99", "9999999.99"));

        PayslipRenderer renderer = new PayslipRenderer();
        StringBuilder report = new StringBuilder();
        report.append("Glossary ").append(g.versionId()).append(" sha256 ").append(checksum).append("\n");
        for (var entry : samples.entrySet()) {
            byte[] pdf = renderer.render(entry.getValue(), g, issued);
            Files.write(outDir.resolve("review-" + entry.getKey() + ".pdf"), pdf);
            List<String> problems = PayslipLayoutChecker.problems(pdf);
            try (PDDocument d = Loader.loadPDF(pdf)) {
                String text = new PDFTextStripper().getText(d);
                for (String k : PayslipFields.KEYS) {
                    Label l = g.label(k);
                    if (!PayslipLayoutChecker.containsWordsInOrder(text, l.ms() + " / " + l.en())) problems.add("label text for " + k + " not found in the PDF");
                }
                if (text.contains("?")) problems.add("question mark in the text layer");
                var names = d.getPage(0).getResources().getFontNames();
                for (var n : names) {
                    PDFont f = d.getPage(0).getResources().getFont(n);
                    if (!f.isEmbedded() || !f.getName().contains("NotoSans")) problems.add("font not an embedded Noto Sans: " + f.getName());
                }
                BufferedImage img = new PDFRenderer(d).renderImageWithDPI(0, 130, org.apache.pdfbox.rendering.ImageType.RGB);
                File png = new File(outDir.toFile(), "review-" + entry.getKey() + "-page1.png");
                ImageIO.write(img, "png", png);
                // Read the PNG back from disk and check THAT file: same size, same pixels, ink for every glyph, nothing in the margins.
                BufferedImage back = ImageIO.read(png);
                if (back.getWidth() != img.getWidth() || back.getHeight() != img.getHeight()) problems.add("PNG on disk has a different size");
                for (int y = 0; y < img.getHeight() && problems.isEmpty(); y += 3) {
                    for (int x = 0; x < img.getWidth(); x += 3) {
                        if ((back.getRGB(x, y) & 0xffffff) != (img.getRGB(x, y) & 0xffffff)) {
                            problems.add("PNG on disk differs from the rendered page at " + x + "," + y);
                            break;
                        }
                    }
                }
                problems.addAll(PayslipLayoutChecker.imageProblems(d, back, 130f));
            }
            // Title and every day-count / money row must be complete on one line, with the approved wording.
            OwnPayslipView v = entry.getValue();
            List<String> expected = new ArrayList<>();
            expected.add(g.label("title").ms() + " / " + g.label("title").en() + " - " + v.wageMonth());
            for (String k : new String[] {"scheduledNormalWorkingDays", "paidNormalWorkingDays", "annualLeaveDays", "unpaidWorkingDays",
                    "prorationEligibleCalendarDays", "prorationCalendarDaysInMonth"}) {
                expected.add(g.label(k).ms() + " / " + g.label(k).en() + " " + v.dayCounts().get(k));
            }
            for (String k : new String[] {"contractualMonthlyRate", "basicPayable", "overtimeMinutes", "overtimePay", "gross"}) {
                expected.add(g.label(k).ms() + " / " + g.label(k).en() + " " + ("overtimeMinutes".equals(k) ? "" : "RM ") + v.earnings().get(k));
            }
            for (String k : new String[] {"epf", "socso", "skbbk", "eis", "pcb"}) {
                expected.add(g.label(k).ms() + " / " + g.label(k).en() + " RM " + v.deductions().get(k));
            }
            expected.add(g.label("totalDeductions").ms() + " / " + g.label("totalDeductions").en() + " RM " + v.totalDeductions());
            expected.add(g.label("netPay").ms() + " / " + g.label("netPay").en() + " RM " + v.netPay());
            for (String k : new String[] {"epf", "socso", "eis"}) {
                expected.add(g.label(k).ms() + " / " + g.label(k).en() + " RM " + v.employerContributionsInformational().get(k));
            }
            expected.add(g.label("employerTotal").ms() + " / " + g.label("employerTotal").en() + " RM " + v.employerContributionsInformational().get("total"));
            problems.addAll(PayslipLayoutChecker.lineProblems(pdf, expected));
            report.append(entry.getKey()).append(": ").append(problems.isEmpty() ? "no problems" : problems).append("\n");
            assertThat(problems).as(entry.getKey()).isEmpty();
        }
        // A manifest, so a reviewer can confirm they are looking at exactly these files.
        StringBuilder manifest = new StringBuilder();
        try (var files = Files.list(outDir)) {
            for (Path f : (Iterable<Path>) files.filter((f) -> f.getFileName().toString().startsWith("review-")).sorted()::iterator) {
                manifest.append(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f)))).append("  ")
                        .append(f.getFileName()).append("  ").append(Files.size(f)).append(" bytes\n");
            }
        }
        Files.writeString(outDir.resolve("files.sha256"), manifest.toString());
        Files.writeString(outDir.resolve("layout-check.txt"), report.toString());
    }

    static OwnPayslipView view(String employer, String name, String no, String idSuffix, String month, String gross, String rate, String otMinutes,
            String otPay, String gross2, String epf, String socso, String skbbk, String eis, String pcb, String totalDeductions, String net,
            String erEpf, String erSocso, String erEis, String erTotal) {
        Map<String, Object> days = new LinkedHashMap<>();
        days.put("scheduledNormalWorkingDays", 21);
        days.put("paidNormalWorkingDays", 21);
        days.put("annualLeaveDays", 0);
        days.put("unpaidWorkingDays", 0);
        days.put("prorationEligibleCalendarDays", 30);
        days.put("prorationCalendarDaysInMonth", 30);
        Map<String, Object> earnings = new LinkedHashMap<>();
        earnings.put("contractualMonthlyRate", rate);
        earnings.put("basicPayable", rate);
        earnings.put("overtimeMinutes", otMinutes);
        earnings.put("overtimePay", otPay);
        earnings.put("gross", gross2);
        Map<String, Object> deductions = new LinkedHashMap<>();
        deductions.put("epf", epf);
        deductions.put("socso", socso);
        deductions.put("skbbk", skbbk);
        deductions.put("eis", eis);
        deductions.put("pcb", pcb);
        Map<String, Object> employer2 = new LinkedHashMap<>();
        employer2.put("epf", erEpf);
        employer2.put("socso", erSocso);
        employer2.put("eis", erEis);
        employer2.put("total", erTotal);
        return new OwnPayslipView(UUID.fromString("00000000-0000-0000-0000-000000000042"), month, LocalDate.parse(month + "-28"), employer, no, name, idSuffix,
                days, earnings, deductions, totalDeductions, net, employer2);
    }
}
