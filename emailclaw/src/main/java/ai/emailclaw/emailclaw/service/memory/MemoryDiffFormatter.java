/*
 * The MIT License (MIT)
 * Copyright © 2026 the original author or authors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the “Software”), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED “AS IS”, WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package ai.emailclaw.emailclaw.service.memory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure-Java line-by-line LCS diff formatter for rendering proposed long-term memory changes in
 * both JavaFX dialogs and CLI output with zero external dependencies.
 */
public final class MemoryDiffFormatter {

    private static final int MAX_LCS_CELLS = 250_000;

    /** Classification of one rendered diff line. */
    public enum LineKind {
        CONTEXT,
        ADDED,
        REMOVED
    }

    /**
     * Immutable representation of a single line inside a unified diff view.
     *
     * @param kind line change classification
     * @param text line text without prefix marker
     */
    public record DiffLine(LineKind kind, String text) {}

    private MemoryDiffFormatter() {}

    /**
     * Computes a line-by-line unified diff between {@code beforeContent} and {@code afterContent}.
     * Falls back to a simple block replacement diff if the input matrix exceeds {@value
     * #MAX_LCS_CELLS} cells.
     */
    public static List<DiffLine> computeDiff(String beforeContent, String afterContent) {
        List<String> beforeLines = splitLines(beforeContent);
        List<String> afterLines = splitLines(afterContent);
        int m = beforeLines.size();
        int n = afterLines.size();

        if (m == 0 && n == 0) {
            return List.of();
        }
        if (m == 0) {
            return afterLines.stream().map(line -> new DiffLine(LineKind.ADDED, line)).toList();
        }
        if (n == 0) {
            return beforeLines.stream().map(line -> new DiffLine(LineKind.REMOVED, line)).toList();
        }
        if ((long) m * (long) n > MAX_LCS_CELLS) {
            return fallbackDiff(beforeLines, afterLines);
        }

        int[][] dp = new int[m + 1][n + 1];
        for (int i = m - 1; i >= 0; i--) {
            for (int j = n - 1; j >= 0; j--) {
                if (beforeLines.get(i).equals(afterLines.get(j))) {
                    dp[i][j] = dp[i + 1][j + 1] + 1;
                } else {
                    dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                }
            }
        }

        List<DiffLine> out = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < m && j < n) {
            if (beforeLines.get(i).equals(afterLines.get(j))) {
                out.add(new DiffLine(LineKind.CONTEXT, beforeLines.get(i)));
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                out.add(new DiffLine(LineKind.REMOVED, beforeLines.get(i)));
                i++;
            } else {
                out.add(new DiffLine(LineKind.ADDED, afterLines.get(j)));
                j++;
            }
        }
        while (i < m) {
            out.add(new DiffLine(LineKind.REMOVED, beforeLines.get(i)));
            i++;
        }
        while (j < n) {
            out.add(new DiffLine(LineKind.ADDED, afterLines.get(j)));
            j++;
        }
        return Collections.unmodifiableList(out);
    }

    /** Formats a unified text diff using {@code "  "}, {@code "+ "}, and {@code "- "} prefixes. */
    public static String formatUnifiedText(String beforeContent, String afterContent) {
        List<DiffLine> lines = computeDiff(beforeContent, afterContent);
        if (lines.isEmpty()) {
            return "(no textual changes)";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            DiffLine line = lines.get(i);
            String prefix =
                    switch (line.kind()) {
                        case ADDED -> "+ ";
                        case REMOVED -> "- ";
                        case CONTEXT -> "  ";
                    };
            sb.append(prefix).append(line.text());
            if (i + 1 < lines.size()) {
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private static List<DiffLine> fallbackDiff(List<String> beforeLines, List<String> afterLines) {
        List<DiffLine> out = new ArrayList<>(beforeLines.size() + afterLines.size());
        for (String line : beforeLines) {
            out.add(new DiffLine(LineKind.REMOVED, line));
        }
        for (String line : afterLines) {
            out.add(new DiffLine(LineKind.ADDED, line));
        }
        return Collections.unmodifiableList(out);
    }

    private static List<String> splitLines(String content) {
        if (content == null || content.isEmpty()) {
            return List.of();
        }
        return List.of(content.split("\\R", -1));
    }
}
