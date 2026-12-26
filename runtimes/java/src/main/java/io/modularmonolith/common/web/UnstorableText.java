package io.modularmonolith.common.web;

/** Text a PostgreSQL {@code text} column refuses: a NUL character or half of a surrogate pair. */
final class UnstorableText {
    private UnstorableText() {
    }

    static boolean isIn(String text) {
        return text.codePoints().anyMatch(c -> c == 0 || c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE);
    }
}
