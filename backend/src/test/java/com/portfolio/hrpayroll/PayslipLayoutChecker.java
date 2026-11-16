package com.portfolio.hrpayroll;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

/** Test helper: finds overlapping glyphs, glyphs outside the printable margins, and text the PDF does not actually contain. */
final class PayslipLayoutChecker {
    private PayslipLayoutChecker() {}

    static final float MARGIN = 50f;

    static List<TextPosition> glyphs(PDDocument d, int page) throws IOException {
        List<TextPosition> all = new ArrayList<>();
        PDFTextStripper s = new PDFTextStripper() {
            @Override
            protected void writeString(String text, List<TextPosition> positions) throws IOException {
                all.addAll(positions);
                super.writeString(text, positions);
            }
        };
        s.setSortByPosition(true);
        s.setStartPage(page + 1);
        s.setEndPage(page + 1);
        s.getText(d);
        return all;
    }

    /** Human-readable problems: more than one page, glyphs outside the margins or page, overlapping glyphs, U+FFFD. Empty means none. */
    static List<String> problems(byte[] pdf) throws IOException {
        List<String> out = new ArrayList<>();
        try (PDDocument d = Loader.loadPDF(pdf)) {
            if (d.getNumberOfPages() != 1) out.add("the payslip has " + d.getNumberOfPages() + " pages");
            PDRectangle box = d.getPage(0).getMediaBox();
            List<TextPosition> g = glyphs(d, 0);
            if (g.isEmpty()) out.add("no text");
            for (TextPosition t : g) {
                float left = t.getXDirAdj();
                float right = left + t.getWidthDirAdj();
                if (left < MARGIN - 0.5f || right > box.getWidth() - MARGIN + 0.5f) {
                    out.add("glyph '" + t.getUnicode() + "' outside the horizontal margins at x=" + left + ".." + right);
                }
                if (t.getYDirAdj() < 20 || t.getYDirAdj() > box.getHeight() - 20) {
                    out.add("glyph '" + t.getUnicode() + "' outside the vertical margins at y=" + t.getYDirAdj());
                }
                if (t.getUnicode().indexOf('�') >= 0) out.add("replacement character in the text layer");
            }
            for (int i = 0; i < g.size(); i++) {
                TextPosition a = g.get(i);
                if (a.getWidthDirAdj() <= 0.1f || a.getUnicode().isBlank()) continue;
                for (int j = i + 1; j < g.size(); j++) {
                    TextPosition b = g.get(j);
                    if (b.getWidthDirAdj() <= 0.1f || b.getUnicode().isBlank()) continue;
                    float ox = Math.min(a.getXDirAdj() + a.getWidthDirAdj(), b.getXDirAdj() + b.getWidthDirAdj()) - Math.max(a.getXDirAdj(), b.getXDirAdj());
                    float h = Math.min(a.getHeightDir(), b.getHeightDir());
                    // Two glyphs collide when their advance boxes intersect horizontally by more than a hair and their baselines are
                    // closer than most of a glyph height (the same line, or lines set too close together).
                    if (ox > 0.6f && Math.abs(a.getYDirAdj() - b.getYDirAdj()) < h * 0.8f) {
                        out.add("glyphs '" + a.getUnicode() + "' and '" + b.getUnicode() + "' overlap at x=" + a.getXDirAdj() + ", y=" + a.getYDirAdj());
                    }
                }
            }
        }
        return out;
    }

    /** True when every whitespace-separated word of {@code expected} appears, in order, in the text (other words may be interleaved). */
    static boolean containsWordsInOrder(String text, String expected) {
        String[] have = text.trim().split("\\s+");
        String[] want = expected.trim().split("\\s+");
        int w = 0;
        for (String h : have) {
            if (w < want.length && h.equals(want[w])) w++;
        }
        return w == want.length;
    }

    static String normalize(String s) {
        return String.join(" ", s.trim().split("[ \t\r\n\u00a0]+"));
    }

    /** The normalized text lines of page 1, top to bottom, each line left to right (label then value). */
    static List<String> lines(byte[] pdf) throws IOException {
        try (PDDocument d = Loader.loadPDF(pdf)) {
            PDFTextStripper s = new PDFTextStripper();
            s.setSortByPosition(true);
            List<String> out = new ArrayList<>();
            for (String l : s.getText(d).split("\\R")) {
                if (!l.isBlank()) out.add(normalize(l));
            }
            return out;
        }
    }

    /**
     * Problems with each expected line: it must appear COMPLETE as one line (so a clipped title such as only its last characters, or a
     * row that lost its beginning or was overwritten by another row's value, is caught). Pass the lines in their printed order.
     */
    static List<String> lineProblems(byte[] pdf, List<String> expectedInOrder) throws IOException {
        List<String> have = lines(pdf);
        List<String> out = new ArrayList<>();
        int from = 0;
        for (String want : expectedInOrder) {
            String w = normalize(want);
            int at = -1;
            for (int i = from; i < have.size(); i++) {
                if (have.get(i).equals(w)) {
                    at = i;
                    break;
                }
            }
            if (at < 0) {
                out.add("line not found complete and in order: \"" + w + "\"");
            } else {
                from = at + 1;
            }
        }
        return out;
    }

    /**
     * Renders page 1 the way a reviewer's image would be made and checks the pixels: the image has the A4 proportions, every visible glyph
     * has ink where the PDF says it is (nothing clipped or missing), and nothing at all is drawn in the outer margins.
     */
    static List<String> renderProblems(byte[] pdf, float dpi) throws IOException {
        try (PDDocument d = Loader.loadPDF(pdf)) {
            BufferedImage img = new PDFRenderer(d).renderImageWithDPI(0, dpi, ImageType.RGB);
            return imageProblems(d, img, dpi);
        }
    }

    static List<String> imageProblems(PDDocument d, BufferedImage img, float dpi) throws IOException {
        List<String> out = new ArrayList<>();
        PDRectangle box = d.getPage(0).getMediaBox();
        float scale = dpi / 72f;
        if (Math.abs(img.getWidth() - box.getWidth() * scale) > 1.5f || Math.abs(img.getHeight() - box.getHeight() * scale) > 1.5f) {
            out.add("image is " + img.getWidth() + "x" + img.getHeight() + ", not the A4 proportions at " + dpi + " dpi");
        }
        int missing = 0;
        for (TextPosition t : glyphs(d, 0)) {
            if (t.getUnicode().isBlank() || t.getWidthDirAdj() <= 0.1f) continue;
            float fs = t.getFontSizeInPt();
            int x0 = Math.max(0, (int) Math.floor(t.getXDirAdj() * scale));
            int x1 = Math.min(img.getWidth() - 1, (int) Math.ceil((t.getXDirAdj() + t.getWidthDirAdj()) * scale));
            int y0 = Math.max(0, (int) Math.floor((t.getYDirAdj() - 0.8f * fs) * scale));
            int y1 = Math.min(img.getHeight() - 1, (int) Math.ceil((t.getYDirAdj() + 0.25f * fs) * scale));
            if (!hasInk(img, x0, y0, x1, y1)) {
                if (++missing <= 5) out.add("no ink in the image for glyph '" + t.getUnicode() + "' at x=" + t.getXDirAdj() + ", y=" + t.getYDirAdj());
            }
        }
        if (missing > 5) out.add((missing - 5) + " more glyphs without ink");
        int leftEdge = (int) ((MARGIN - 3f) * scale);
        int rightEdge = (int) ((box.getWidth() - MARGIN + 3f) * scale);
        if (hasInk(img, 0, 0, leftEdge, img.getHeight() - 1)) out.add("ink in the left margin");
        if (hasInk(img, rightEdge, 0, img.getWidth() - 1, img.getHeight() - 1)) out.add("ink in the right margin");
        return out;
    }

    static boolean hasInk(BufferedImage img, int x0, int y0, int x1, int y1) {
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                int rgb = img.getRGB(x, y);
                int r = (rgb >> 16) & 0xff;
                int g = (rgb >> 8) & 0xff;
                int b = rgb & 0xff;
                if (r < 160 && g < 160 && b < 160) return true;
            }
        }
        return false;
    }
}
