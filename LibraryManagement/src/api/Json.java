package api;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JSON helpers (parser for flat request objects + string escaping
 * for responses) so the HTTP bridge needs no extra dependencies.
 * Values parse to String / Long / Double / Boolean / null / Map / List.
 */
final class Json {
    private Json() {
    }

    static Map<String, Object> parseObject(String text) {
        Parser p = new Parser(text == null ? "" : text);
        p.skipWs();
        Map<String, Object> obj = p.parseObjectValue();
        return obj == null ? new LinkedHashMap<>() : obj;
    }

    static String getString(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v == null ? "" : String.valueOf(v);
    }

    static int getInt(Map<String, Object> map, String key, int fallback) {
        Object v = map.get(key);
        return v instanceof Number ? ((Number) v).intValue() : fallback;
    }

    static boolean getBool(Map<String, Object> map, String key, boolean fallback) {
        Object v = map.get(key);
        return v instanceof Boolean ? (Boolean) v : fallback;
    }

    /** Escapes a Java string for safe inclusion inside JSON quotes. */
    static String escape(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    static String quote(String s) {
        return '"' + escape(s) + '"';
    }

    static String message(String text) {
        return "{\"message\":" + quote(text) + "}";
    }

    /** Tiny recursive-descent parser for JSON objects/arrays/primitives. */
    private static final class Parser {
        private final String s;
        private int pos;

        Parser(String s) {
            this.s = s;
        }

        void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
        }

        private char peek() {
            return pos < s.length() ? s.charAt(pos) : '\0';
        }

        private char next() {
            return pos < s.length() ? s.charAt(pos++) : '\0';
        }

        private void expect(char c) {
            skipWs();
            if (peek() == c) {
                pos++;
            }
        }

        Map<String, Object> parseObjectValue() {
            skipWs();
            if (next() != '{') {
                return null;
            }
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (peek() == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String key = parseString();
                skipWs();
                expect(':');
                map.put(key, parseValue());
                skipWs();
                char c = next();
                if (c == '}') {
                    break;
                }
                if (c != ',') {
                    break;
                }
            }
            return map;
        }

        private List<Object> parseArray() {
            List<Object> list = new ArrayList<>();
            expect('[');
            skipWs();
            if (peek() == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWs();
                char c = next();
                if (c == ']' || c == '\0') {
                    break;
                }
            }
            return list;
        }

        private Object parseValue() {
            skipWs();
            char c = peek();
            if (c == '{') {
                return parseObjectValue();
            }
            if (c == '[') {
                return parseArray();
            }
            if (c == '"') {
                return parseString();
            }
            if (s.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (s.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            if (s.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            int start = pos;
            while (pos < s.length() && "-+0123456789.eE".indexOf(s.charAt(pos)) >= 0) {
                pos++;
            }
            String num = s.substring(start, pos);
            try {
                return num.contains(".") || num.contains("e") || num.contains("E")
                        ? (Object) Double.valueOf(num) : (Object) Long.valueOf(num);
            } catch (NumberFormatException e) {
                return num;
            }
        }

        private String parseString() {
            StringBuilder out = new StringBuilder();
            if (next() != '"') {
                return "";
            }
            while (pos < s.length()) {
                char c = next();
                if (c == '"') {
                    break;
                }
                if (c == '\\' && pos < s.length()) {
                    char e = next();
                    switch (e) {
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'u' -> {
                            if (pos + 4 <= s.length()) {
                                out.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                                pos += 4;
                            }
                        }
                        default -> out.append(e);
                    }
                } else {
                    out.append(c);
                }
            }
            return out.toString();
        }
    }
}
