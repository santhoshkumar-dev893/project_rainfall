package com.c360.ai;

/** Cleaning of untrusted text (names from the CRM, text from the model): printable characters only, length limited. */
final class AiText {
    private AiText() {}

    static final int NAME_MAX = 80;

    /** False for control, format (such as bidi overrides), separator, surrogate, private-use and unassigned characters. */
    private static boolean ok(int cp) {
        if (cp == ' ') return true;
        return switch (Character.getType(cp)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
                 Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SPACE_SEPARATOR -> false;
            default -> true;
        };
    }

    static boolean printable(String s) { return s.codePoints().allMatch(AiText::ok); }

    /** Drops what is not printable, then cuts to max code points. */
    static String limit(String s, int max) {
        if (s == null) return "";
        var sb = new StringBuilder();
        int[] n = {0};
        s.codePoints().filter(AiText::ok).forEach(cp -> { if (n[0]++ < max) sb.appendCodePoint(cp); });
        return sb.toString();
    }
}
