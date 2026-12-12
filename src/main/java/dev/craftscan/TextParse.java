package dev.craftscan;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Plain-text helpers: small-caps normalisation and DonutSMP money/amount parsing. */
public final class TextParse {
    private TextParse() {}

    // DonutSMP GUIs often use Unicode small capitals. Map them to ASCII so regexes work.
    private static final String SMALL = "ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘǫʀꜱᴛᴜᴠᴡʏᴢ";
    private static final String ASCII = "abcdefghijklmnopqrstuvwyz";

    public static String normalize(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int idx = SMALL.indexOf(c);
            if (idx >= 0) b.append(ASCII.charAt(idx));
            else if (c == ' ') b.append(' ');
            else b.append(c);
        }
        return b.toString().toLowerCase(Locale.ROOT).trim();
    }

    private static final Pattern NUM = Pattern.compile("([0-9][0-9,]*(?:\\.[0-9]+)?)\\s*([kmbt])?", Pattern.CASE_INSENSITIVE);

    /** Parses "2.1K", "137k", "1,234", "3.5M" into a number. Returns -1 when nothing parses. */
    public static double parseAmount(String s) {
        if (s == null) return -1;
        Matcher m = NUM.matcher(s.trim());
        if (!m.find()) return -1;
        return toNumber(m.group(1), m.group(2));
    }

    public static double toNumber(String digits, String suffix) {
        double v;
        try {
            v = Double.parseDouble(digits.replace(",", ""));
        } catch (NumberFormatException e) {
            return -1;
        }
        if (suffix != null && !suffix.isEmpty()) {
            switch (Character.toLowerCase(suffix.charAt(0))) {
                case 'k' -> v *= 1e3;
                case 'm' -> v *= 1e6;
                case 'b' -> v *= 1e9;
                case 't' -> v *= 1e12;
                default -> { }
            }
        }
        return v;
    }

    /** First "$123.4K" style amount in the line, or -1. */
    public static double firstDollar(String line) {
        int i = line.indexOf('$');
        if (i < 0) return -1;
        return parseAmount(line.substring(i + 1));
    }

    public static String money(double v) {
        double a = Math.abs(v);
        String s;
        if (a >= 1e9) s = trim(v / 1e9) + "B";
        else if (a >= 1e6) s = trim(v / 1e6) + "M";
        else if (a >= 1e3) s = trim(v / 1e3) + "K";
        else s = trim(v);
        return "$" + s;
    }

    public static String count(double v) {
        double a = Math.abs(v);
        if (a >= 1e6) return trim(v / 1e6) + "M";
        if (a >= 1e3) return trim(v / 1e3) + "K";
        return trim(v);
    }

    private static String trim(double v) {
        if (Math.abs(v) >= 100) return String.valueOf(Math.round(v));
        String s = String.format(Locale.ROOT, "%.2f", v);
        s = s.replaceAll("0+$", "");
        if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s;
    }

    public static String prettyId(String id) {
        String p = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
        StringBuilder b = new StringBuilder();
        for (String w : p.split("_")) {
            if (w.isEmpty()) continue;
            if (b.length() > 0) b.append(' ');
            b.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
        }
        return b.toString();
    }
}
