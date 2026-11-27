package com.gmr.rfidh907;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Text <-> EPC rules shared with the Pi web app, plus list import (csv/txt/xlsx). */
final class Txt {
    private Txt() {}

    static String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(String.format("%02X", x & 0xFF));
        return s.toString();
    }

    static byte[] bytes(String hex) {
        hex = hex.replaceAll("[^0-9A-Fa-f]", "");
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    /** EPC hex -> label when it holds printable ASCII (trailing 00 / copy byte / spaces dropped), else "". */
    static String text(String hex) {
        if (hex == null || hex.length() < 4 || hex.length() % 2 != 0) return "";
        byte[] b = bytes(hex);
        int end = b.length;
        while (end > 0 && ((b[end - 1] & 0xFF) < 0x20 || b[end - 1] == ' ')) end--;
        if (end < 2) return "";
        for (int i = 0; i < end; i++) { int c = b[i] & 0xFF; if (c < 0x20 || c > 0x7E) return ""; }
        return new String(b, 0, end, StandardCharsets.US_ASCII);
    }

    /** What to show for a tag: its label, or the hex when it is not text. */
    static String label(String hex) { String t = text(hex); return t.isEmpty() ? hex : t; }

    /** Comparison key: ignore dashes, spaces and case (same as the Pi). */
    static String norm(String s) { return s == null ? "" : s.toUpperCase(Locale.US).replaceAll("[-\\s]", ""); }

    static boolean printable(String s) {
        for (int i = 0; i < s.length(); i++) { char c = s.charAt(i); if (c < 0x20 || c > 0x7E) return false; }
        return !s.isEmpty();
    }

    /**
     * Label -> EPC hex. The copy number goes in the free padding byte (odd length)
     * or one extra word (even length), so the 2 tags of a pair never share an EPC.
     * noDash = 96-bit tags: dashes removed and no extra word.
     */
    static String epcFor(String label, int copyNo, boolean noDash) {
        String t = noDash ? label.replace("-", "") : label;
        StringBuilder h = new StringBuilder();
        for (int i = 0; i < t.length(); i++) h.append(String.format("%02X", (int) t.charAt(i) & 0xFF));
        String copy = String.format("%02X", Math.min(31, Math.max(1, copyNo)));
        if (h.length() % 4 != 0) h.append(copy);
        else if (!noDash) h.append(copy).append("00");
        return h.toString();
    }

    private static final SecureRandom RNG = new SecureRandom();

    /** 96-bit random EPC starting with E200 (never decodes as text = a blank tag). */
    static String randomEpc() {
        byte[] b = new byte[10];
        RNG.nextBytes(b);
        return "E200" + hex(b);
    }

    // ------------------------------------------------------------ import --
    /** Rows of cells from a csv/txt/tab file, or from the first sheet of an .xlsx. */
    static List<List<String>> readTable(InputStream in, String name) throws Exception {
        byte[] data = readAll(in);
        boolean zip = data.length > 4 && data[0] == 'P' && data[1] == 'K';
        if (zip || (name != null && name.toLowerCase(Locale.US).endsWith(".xlsx"))) return readXlsx(data);
        String s = new String(data, StandardCharsets.UTF_8);
        if (s.startsWith("﻿")) s = s.substring(1);
        return rows(s);
    }

    static List<List<String>> rows(String text) {
        List<List<String>> out = new ArrayList<>();
        for (String line : text.replace("\r", "").split("\n")) {
            if (line.trim().isEmpty()) continue;
            String sep = line.contains("\t") ? "\t" : (line.contains(";") && !line.contains(",")) ? ";" : ",";
            List<String> cells = new ArrayList<>();
            for (String c : line.split(java.util.regex.Pattern.quote(sep), -1)) {
                c = c.trim();
                if (c.length() >= 2 && c.startsWith("\"") && c.endsWith("\"")) c = c.substring(1, c.length() - 1).trim();
                cells.add(c);
            }
            out.add(cells);
        }
        return out;
    }

    /** Distinct non-empty values of one column. */
    static List<String> column(List<List<String>> table, int col, boolean header) {
        LinkedHashSet<String> v = new LinkedHashSet<>();
        for (int r = header ? 1 : 0; r < table.size(); r++) {
            List<String> row = table.get(r);
            if (col < row.size() && !row.get(col).trim().isEmpty()) v.add(row.get(col).trim());
        }
        return new ArrayList<>(v);
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[65536];
        int n;
        while ((n = in.read(b)) > 0) o.write(b, 0, n);
        return o.toByteArray();
    }

    /** Minimal .xlsx reader: shared strings + first worksheet. */
    private static List<List<String>> readXlsx(byte[] data) throws Exception {
        Map<String, byte[]> parts = new HashMap<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                String n = e.getName();
                if (n.equals("xl/sharedStrings.xml") || n.startsWith("xl/worksheets/sheet")) parts.put(n, readAll(z));
            }
        }
        List<String> shared = new ArrayList<>();
        if (parts.containsKey("xl/sharedStrings.xml")) {
            XmlPullParser p = parser(parts.get("xl/sharedStrings.xml"));
            StringBuilder cur = null;
            for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
                if (ev == XmlPullParser.START_TAG && p.getName().equals("si")) cur = new StringBuilder();
                else if (ev == XmlPullParser.START_TAG && p.getName().equals("t") && cur != null) cur.append(p.nextText());
                else if (ev == XmlPullParser.END_TAG && p.getName().equals("si") && cur != null) { shared.add(cur.toString()); cur = null; }
            }
        }
        String sheet = parts.containsKey("xl/worksheets/sheet1.xml") ? "xl/worksheets/sheet1.xml" : null;
        if (sheet == null) for (String k : parts.keySet()) if (k.startsWith("xl/worksheets/sheet")) { sheet = k; break; }
        List<List<String>> out = new ArrayList<>();
        if (sheet == null) return out;
        XmlPullParser p = parser(parts.get(sheet));
        List<String> row = null;
        String ref = null, type = null;
        for (int ev = p.getEventType(); ev != XmlPullParser.END_DOCUMENT; ev = p.next()) {
            if (ev == XmlPullParser.START_TAG) {
                switch (p.getName()) {
                    case "row": row = new ArrayList<>(); break;
                    case "c": ref = p.getAttributeValue(null, "r"); type = p.getAttributeValue(null, "t"); break;
                    case "v":
                    case "t": {
                        if (row == null) break;
                        String v = p.nextText();
                        if ("s".equals(type)) { int i = Integer.parseInt(v.trim()); v = i < shared.size() ? shared.get(i) : ""; }
                        int col = colIndex(ref, row.size());
                        while (row.size() < col) row.add("");
                        if (row.size() == col) row.add(v.trim()); else row.set(col, v.trim());
                        break;
                    }
                    default: break;
                }
            } else if (ev == XmlPullParser.END_TAG && p.getName().equals("row") && row != null) {
                out.add(row);
                row = null;
            }
        }
        return out;
    }

    private static int colIndex(String ref, int fallback) {
        if (ref == null) return fallback;
        int c = 0;
        for (int i = 0; i < ref.length() && Character.isLetter(ref.charAt(i)); i++) c = c * 26 + (Character.toUpperCase(ref.charAt(i)) - 'A' + 1);
        return c == 0 ? fallback : c - 1;
    }

    private static XmlPullParser parser(byte[] xml) throws Exception {
        XmlPullParser p = XmlPullParserFactory.newInstance().newPullParser();
        p.setInput(new InputStreamReader(new ByteArrayInputStream(xml), StandardCharsets.UTF_8));
        return p;
    }
}
