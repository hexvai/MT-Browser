package com.mt.browser;

/** Pure-Java file-name handling for Save as PDF. */
final class PdfNames {

    private PdfNames() {
    }

    /** Safe "<title>.pdf" display name; never empty, no path separators. */
    static String pdfFileName(String title, String fallback) {
        String base = title == null ? "" : title.trim();
        if (base.isEmpty()) {
            base = fallback == null ? "" : fallback.trim();
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            if (c < 0x20 || c == 0x7f || "\\/:*?\"<>|".indexOf(c) >= 0) {
                out.append(' ');
            } else {
                out.append(c);
            }
        }
        String cleaned = out.toString().replaceAll("\\s+", " ").trim();
        while (cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1).trim();
        }
        if (cleaned.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")) {
            cleaned = cleaned.substring(0, cleaned.length() - 4).trim();
        }
        if (cleaned.isEmpty()) {
            cleaned = "page";
        }
        if (cleaned.length() > 80) {
            cleaned = cleaned.substring(0, 80).trim();
        }
        return cleaned + ".pdf";
    }

    /** "name.pdf" -> "name (1).pdf" style dedupe candidate for attempt n (n>=1). */
    static String deduped(String fileName, int attempt) {
        if (attempt <= 0) {
            return fileName;
        }
        String base = fileName;
        if (base.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")) {
            base = base.substring(0, base.length() - 4);
        }
        return base + " (" + attempt + ").pdf";
    }
}
