package com.batterysaver.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Windows command-line quoting used when re-launching elevated.
 * A bug here silently drops arguments (e.g. --portable) or mangles paths
 * that end in a backslash, so the rules are pinned exactly.
 */
class ElevationQuotingTest {

    @Test
    void plainArgumentsAreUnchanged() {
        assertEquals("plain", ElevationUtil.quoteArg("plain"));
        assertEquals("--portable", ElevationUtil.quoteArg("--portable"));
        // A space forces quotes even for a path with backslashes.
        assertEquals("\"C:\\Program Files\\x\"", ElevationUtil.quoteArg("C:\\Program Files\\x"));
    }

    @Test
    void emptyArgumentBecomesEmptyQuotedPair() {
        assertEquals("\"\"", ElevationUtil.quoteArg(""));
    }

    @Test
    void spacesAndTabsForceQuotes() {
        assertEquals("\"a b\"", ElevationUtil.quoteArg("a b"));
        assertEquals("\"a\tb\"", ElevationUtil.quoteArg("a\tb"));
    }

    @Test
    void unquotedBackslashesAreUntouched() {
        assertEquals("a\\b", ElevationUtil.quoteArg("a\\b"));
        assertEquals("C:\\Windows\\System32", ElevationUtil.quoteArg("C:\\Windows\\System32"));
    }

    @Test
    void trailingBackslashesAreDoubledBeforeClosingQuote() {
        // A path ending in '\' must not escape the closing quote.
        assertEquals("\"C:\\dir with space\\\\\"", ElevationUtil.quoteArg("C:\\dir with space\\"));
        assertEquals("\"a b\\\\\\\\\"", ElevationUtil.quoteArg("a b\\\\"));
    }

    @Test
    void embeddedQuotesAreEscapedWithOddBackslashCount() {
        assertEquals("\"a\\\"b\"", ElevationUtil.quoteArg("a\"b"));
        // Backslashes immediately before a quote are doubled, then the quote is escaped.
        assertEquals("\"a \\\\\\\"b\"", ElevationUtil.quoteArg("a \\\"b"));
    }

    @Test
    void innerBackslashesSurviveQuoting() {
        assertEquals("\"a b\\c\"", ElevationUtil.quoteArg("a b\\c"));
    }
}
