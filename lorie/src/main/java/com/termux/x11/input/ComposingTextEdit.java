package com.termux.x11.input;

/** Minimal replacement of a previously emitted preedit, measured in Unicode code points. */
public final class ComposingTextEdit {
    public final int deleteBefore;
    public final String text;

    private ComposingTextEdit(int deleteBefore, String text) {
        this.deleteBefore = deleteBefore;
        this.text = text;
    }

    public static ComposingTextEdit between(CharSequence previous, CharSequence next) {
        String oldText = previous == null ? "" : previous.toString();
        String newText = next == null ? "" : next.toString();
        int oldOffset = 0, newOffset = 0;
        while (oldOffset < oldText.length() && newOffset < newText.length()) {
            int oldPoint = oldText.codePointAt(oldOffset);
            int newPoint = newText.codePointAt(newOffset);
            if (oldPoint != newPoint) break;
            oldOffset += Character.charCount(oldPoint);
            newOffset += Character.charCount(newPoint);
        }
        return new ComposingTextEdit(oldText.codePointCount(oldOffset, oldText.length()),
                newText.substring(newOffset));
    }

    /** Translate Android UTF-16 deletion units for the part of the preedit we know. */
    public static int deletionCodePoints(CharSequence composing, int units) {
        if (composing == null || units <= 0) return units;
        String text = composing.toString();
        int known = Math.min(units, text.length());
        int start = text.length() - known;
        // A one-unit backspace must not split the tail surrogate pair.
        if (start > 0 && start < text.length() && Character.isLowSurrogate(text.charAt(start))
                && Character.isHighSurrogate(text.charAt(start - 1))) start--;
        return units - known + text.codePointCount(start, text.length());
    }
    /** Keep only the bounded suffix we emitted; never query text from the guest. */
    public static String updateTail(String tail, int deleted, String inserted) {
        int points = tail.codePointCount(0, tail.length());
        String updated = tail.substring(0, tail.offsetByCodePoints(tail.length(), -Math.min(points, deleted))) + inserted;
        int start = Math.max(0, updated.length() - 4096);
        if (start > 0 && Character.isLowSurrogate(updated.charAt(start))) start++;
        return updated.substring(start);
    }

}
