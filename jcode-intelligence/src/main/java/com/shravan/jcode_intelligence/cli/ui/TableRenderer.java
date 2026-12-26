package com.shravan.jcode_intelligence.cli.ui;

import com.shravan.jcode_intelligence.cli.util.TerminalUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Renders Unicode box-drawing tables with ANSI-aware visible column alignment,
 * optional right-aligned numeric columns, and horizontal section dividers.
 */
public class TableRenderer {
    private final String[] headers;
    private final List<String[]> rows;
    private final Set<Integer> rightAlignedColumns = new HashSet<>();

    public TableRenderer(String... headers) {
        this.headers = headers;
        this.rows = new ArrayList<>();
    }

    public void addRow(String... row) {
        rows.add(row);
    }

    /** Inserts a horizontal box-drawing divider row ({@code ├───┼───┤}) between row groups. */
    public TableRenderer addSeparator() {
        rows.add(null);
        return this;
    }

    /** Marks zero-based column indices as right-aligned when padding cells. */
    public TableRenderer rightAlign(int... columnIndices) {
        if (columnIndices != null) {
            for (int col : columnIndices) {
                if (col >= 0) {
                    rightAlignedColumns.add(col);
                }
            }
        }
        return this;
    }

    public String render() {
        int[] colWidths = new int[headers.length];
        for (int i = 0; i < headers.length; i++) {
            colWidths[i] = TerminalUtils.visibleLength(headers[i]);
        }
        for (String[] row : rows) {
            if (row == null) {
                continue;
            }
            for (int i = 0; i < row.length && i < colWidths.length; i++) {
                int len = TerminalUtils.visibleLength(row[i]);
                if (len > colWidths[i]) {
                    colWidths[i] = len;
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        appendHorizontalBorder(sb, colWidths, '┌', '┬', '┐');
        sb.append('\n');

        // Headers
        sb.append("│");
        for (int i = 0; i < headers.length; i++) {
            String h = headers[i] != null ? headers[i] : "";
            sb.append(" ").append(padCell(h, colWidths[i], rightAlignedColumns.contains(i))).append(" │");
        }
        sb.append("\n");

        // Header separator
        appendHorizontalBorder(sb, colWidths, '├', '┼', '┤');
        sb.append('\n');

        // Rows
        for (String[] row : rows) {
            if (row == null) {
                appendHorizontalBorder(sb, colWidths, '├', '┼', '┤');
                sb.append('\n');
                continue;
            }
            sb.append("│");
            for (int i = 0; i < colWidths.length; i++) {
                String val = (i < row.length && row[i] != null) ? row[i] : "";
                sb.append(" ").append(padCell(val, colWidths[i], rightAlignedColumns.contains(i))).append(" │");
            }
            sb.append("\n");
        }

        appendHorizontalBorder(sb, colWidths, '└', '┴', '┘');

        return sb.toString();
    }

    private static void appendHorizontalBorder(StringBuilder sb, int[] colWidths, char left, char mid, char right) {
        sb.append(left);
        for (int i = 0; i < colWidths.length; i++) {
            sb.append(TerminalUtils.repeat('─', colWidths[i] + 2));
            if (i < colWidths.length - 1) {
                sb.append(mid);
            }
        }
        sb.append(right);
    }

    private static String padCell(String s, int targetWidth, boolean rightAlign) {
        int visible = TerminalUtils.visibleLength(s);
        if (visible >= targetWidth) {
            return s;
        }
        String spaces = TerminalUtils.repeat(' ', targetWidth - visible);
        return rightAlign ? spaces + s : s + spaces;
    }
}
