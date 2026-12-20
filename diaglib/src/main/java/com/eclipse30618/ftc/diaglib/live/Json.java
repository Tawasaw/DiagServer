package com.eclipse30618.ftc.diaglib.live;

/** The little JSON the live protocol needs: one-line output, escaped strings, non-finite numbers as null. */
final class Json {
    private Json() {}

    /** Appends {@code s} as a JSON string (null as {@code ""}). */
    static StringBuilder str(StringBuilder b, String s) {
        b.append('"');
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"': b.append("\\\""); break;
                    case '\\': b.append("\\\\"); break;
                    case '\n': b.append("\\n"); break;
                    case '\r': b.append("\\r"); break;
                    case '\t': b.append("\\t"); break;
                    default:
                        if (c < 0x20) {
                            b.append("\\u00").append(HEX[c >> 4]).append(HEX[c & 0xF]);
                        } else {
                            b.append(c);
                        }
                }
            }
        }
        return b.append('"');
    }

    /** Appends a number; NaN and the infinities become {@code null}; whole numbers have no ".0". */
    static StringBuilder num(StringBuilder b, double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return b.append("null");
        if (v == Math.rint(v) && Math.abs(v) < 1e15) return b.append((long) v);
        return b.append(v);
    }

    /** Appends {@code ,"key":} (without the comma for the first key after '{'). */
    static StringBuilder key(StringBuilder b, String key) {
        char last = b.length() == 0 ? '{' : b.charAt(b.length() - 1);
        if (last != '{' && last != '[') b.append(',');
        return str(b, key).append(':');
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    /**
     * Reads one string value from a flat JSON object such as a WPILOG run header
     * ({@code {"opMode":"Qual2 TeleOp",...}}); "" if the key is missing or the text isn't such an object.
     */
    static String flatString(String json, String key) {
        if (json == null) return "";
        int i = skipWs(json, 0);
        if (i >= json.length() || json.charAt(i) != '{') return "";
        i++;
        StringBuilder k = new StringBuilder(), v = new StringBuilder();
        while (true) {
            i = skipWs(json, i);
            if (i >= json.length() || json.charAt(i) != '"') return "";
            k.setLength(0);
            i = readString(json, i, k);
            if (i < 0) return "";
            i = skipWs(json, i);
            if (i >= json.length() || json.charAt(i) != ':') return "";
            i = skipWs(json, i + 1);
            if (i >= json.length() || json.charAt(i) != '"') return "";   // flat string values only
            v.setLength(0);
            i = readString(json, i, v);
            if (i < 0) return "";
            if (k.toString().equals(key)) return v.toString();
            i = skipWs(json, i);
            if (i >= json.length()) return "";
            char c = json.charAt(i);
            if (c == '}') return "";
            if (c != ',') return "";
            i++;
        }
    }

    private static int skipWs(String s, int i) {
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t' || s.charAt(i) == '\n' || s.charAt(i) == '\r')) i++;
        return i;
    }

    /** Reads the string starting at the quote at {@code i}; returns the index after its closing quote, or -1. */
    private static int readString(String s, int i, StringBuilder out) {
        i++;
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') return i;
            if (c != '\\') {
                out.append(c);
                continue;
            }
            if (i >= s.length()) return -1;
            char e = s.charAt(i++);
            switch (e) {
                case '"': out.append('"'); break;
                case '\\': out.append('\\'); break;
                case '/': out.append('/'); break;
                case 'b': out.append('\b'); break;
                case 'f': out.append('\f'); break;
                case 'n': out.append('\n'); break;
                case 'r': out.append('\r'); break;
                case 't': out.append('\t'); break;
                case 'u':
                    if (i + 4 > s.length()) return -1;
                    try {
                        out.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                    } catch (NumberFormatException ex) {
                        return -1;
                    }
                    i += 4;
                    break;
                default:
                    return -1;
            }
        }
        return -1;
    }
}
