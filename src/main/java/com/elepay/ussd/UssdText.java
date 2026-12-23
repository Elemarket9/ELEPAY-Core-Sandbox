package com.elepay.ussd;

import java.util.List;
import java.util.function.IntFunction;

/**
 * Text for a basic phone. One USSD screen carries at most {@value #SCREEN} GSM 7-bit characters; anything outside
 * that alphabet (such as a typographic ellipsis) cuts the limit by more than half, and a line break inside a stored
 * name could pass for a menu option.
 */
final class UssdText {
    static final int SCREEN = 182;
    static final int NAME = 35;
    static final int PAGE_SIZE = 4;
    static final String MORE = "98";
    /** Two-digit choices below {@link #MORE}. */
    static final int MAX_CHOICES = 97;
    private static final int OPTION = 24;

    private UssdText() {}

    /** A stored name as one short line. */
    static String name(String raw) { return name(raw, NAME); }

    static String name(String raw, int max) {
        if (raw == null) return "";
        String line = raw.replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}\\s]+", " ").strip();
        return line.length() <= max ? line : line.substring(0, max - 3).stripTrailing() + "...";
    }

    /** An account label keeps its end, because the last digits tell accounts apart. */
    static String account(String label) {
        String line = name(label, Integer.MAX_VALUE);
        return line.length() <= OPTION ? line : line.substring(line.length() - OPTION);
    }

    static String option(String raw) { return name(raw, OPTION); }

    static String clamp(String message) {
        return message == null || message.length() <= SCREEN ? message : message.substring(0, SCREEN - 3) + "...";
    }

    /** One page of a numbered list. Numbers run on across pages, so a choice means the same on every page. */
    static String page(String title, int size, int page, IntFunction<String> label) {
        int total = Math.min(size, MAX_CHOICES);
        int from = pageIndex(total, page) * PAGE_SIZE;
        var out = new StringBuilder(title);
        for (int i = from; i < Math.min(total, from + PAGE_SIZE); i++) {
            out.append('\n').append(i + 1).append(". ").append(label.apply(i));
        }
        if (total > PAGE_SIZE) out.append('\n').append(MORE).append(". More");
        return out.append("\n0. Back").toString();
    }

    /** Wraps round, so More on the last page returns to the first. */
    static int pageIndex(int size, int page) {
        int pages = Math.max(1, (Math.min(size, MAX_CHOICES) + PAGE_SIZE - 1) / PAGE_SIZE);
        return Math.floorMod(page, pages);
    }

    /**
     * The merchant and bill codes a gateway passed at the start. It may use the extension field, the input, or both,
     * and may repeat the whole dial string in each, so the fullest valid reading wins.
     */
    static List<String> bestCodes(String extension, String input, String shortCode) {
        List<String> best = List.of();
        int bestScore = -1;
        for (String candidate : List.of(extension, input, extension + "*" + input)) {
            var codes = UssdBillMenu.dialedCodes(candidate, shortCode);
            int score = UssdBillMenu.score(codes);
            if (score > bestScore) {
                best = codes;
                bestScore = score;
            }
        }
        return best;
    }
}
