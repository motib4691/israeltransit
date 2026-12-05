package javax.lang.model;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public enum SourceVersion {
    RELEASE_0,
    RELEASE_1,
    RELEASE_2,
    RELEASE_3,
    RELEASE_4,
    RELEASE_5,
    RELEASE_6,
    RELEASE_7,
    RELEASE_8,
    RELEASE_9,
    RELEASE_10,
    RELEASE_11,
    RELEASE_12,
    RELEASE_13,
    RELEASE_14,
    RELEASE_15,
    RELEASE_16,
    RELEASE_17;

    private static final SourceVersion LATEST_SUPPORTED = RELEASE_17;

    private static final Set<String> KEYWORDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "abstract", "continue", "for", "new", "switch",
            "assert", "default", "goto", "package", "synchronized",
            "boolean", "do", "if", "private", "this",
            "break", "double", "implements", "protected", "throw",
            "byte", "else", "import", "public", "throws",
            "case", "enum", "instanceof", "return", "transient",
            "catch", "extends", "int", "short", "try",
            "char", "final", "interface", "static", "void",
            "class", "finally", "long", "strictfp", "volatile",
            "const", "float", "native", "super", "while",
            "true", "false", "null"
    )));

    public static SourceVersion latest() {
        return RELEASE_17;
    }

    public static SourceVersion latestSupported() {
        return LATEST_SUPPORTED;
    }

    public static boolean isIdentifier(CharSequence name) {
        if (name == null) {
            return false;
        }
        int len = name.length();
        if (len == 0) {
            return false;
        }
        int cp = Character.codePointAt(name, 0);
        if (!Character.isJavaIdentifierStart(cp)) {
            return false;
        }
        int i = Character.charCount(cp);
        while (i < len) {
            cp = Character.codePointAt(name, i);
            if (!Character.isJavaIdentifierPart(cp)) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    public static boolean isName(CharSequence name) {
        return isName(name, latest());
    }

    public static boolean isName(CharSequence name, SourceVersion version) {
        if (name == null || version == null) {
            return false;
        }
        String id = name.toString();
        if (id.isEmpty()) {
            return false;
        }
        int start = 0;
        while (true) {
            int dot = id.indexOf('.', start);
            String part = (dot < 0) ? id.substring(start) : id.substring(start, dot);
            if (!isIdentifier(part) || isKeyword(part, version)) {
                return false;
            }
            if (dot < 0) {
                break;
            }
            start = dot + 1;
            if (start >= id.length()) {
                return false;
            }
        }
        return true;
    }

    public static boolean isKeyword(CharSequence s) {
        return isKeyword(s, latest());
    }

    public static boolean isKeyword(CharSequence s, SourceVersion version) {
        if (s == null || version == null) {
            return false;
        }
        String str = s.toString();
        if ("_".equals(str)) {
            return version.ordinal() >= RELEASE_9.ordinal();
        }
        return KEYWORDS.contains(str);
    }
}
