package com.termux.x11.input;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class ComposingTextEditTest {
    private void edit(String oldText, String newText, int deleted, String inserted) {
        ComposingTextEdit value = ComposingTextEdit.between(oldText, newText);
        assertEquals(deleted, value.deleteBefore);
        assertEquals(inserted, value.text);
        int end = oldText.offsetByCodePoints(oldText.length(), -value.deleteBefore);
        assertEquals(newText, oldText.substring(0, end) + value.text);
    }

    @Test public void replacesPinyinWithSelectedChineseCandidate() { edit("nihao", "你好", 5, "你好"); }
    @Test public void extendsAndShrinksPreedit() {
        edit("ni", "nih", 0, "h");
        edit("nih", "ni", 1, "");
    }
    @Test public void predictionKeepsTheUnchangedPrefix() { edit("hellp", "hello", 1, "o"); }
    @Test public void replacementNeverSplitsASurrogatePair() { edit("a🙂", "a🙃", 1, "🙃"); }
    @Test public void backspaceDeletesOneSupplementaryCharacter() { edit("你好🙂", "你好", 1, ""); }
    @Test public void repeatedCommitDoesNotDuplicatePreedit() { edit("你好", "你好", 0, ""); }
    @Test public void cancellationClearsPreeditOnly() { edit("你好🙂", "", 3, ""); }
    @Test public void utf16DeletionDoesNotEraseTheCharacterBeforeAnEmoji() {
        assertEquals(1, ComposingTextEdit.deletionCodePoints("a🙂", 2));
        assertEquals(1, ComposingTextEdit.deletionCodePoints("a🙂", 1));
        assertEquals(2, ComposingTextEdit.deletionCodePoints("a🙂", 3));
    }
    @Test public void committedEmojiRetainsUtf16DeletionKnowledge() {
        String tail = ComposingTextEdit.updateTail("hello", 0, "🙂");
        int deleted = ComposingTextEdit.deletionCodePoints(tail, 2);
        assertEquals("hello", ComposingTextEdit.updateTail(tail, deleted, ""));
        assertEquals("", ComposingTextEdit.updateTail(tail, 100, ""));
    }

}
