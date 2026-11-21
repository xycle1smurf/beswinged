package org.projectvoodoo.jsonlogviewer.ui.log;

import java.awt.Color;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.swing.table.AbstractTableModel;

import org.projectvoodoo.jsonlogviewer.files.Json;
import org.projectvoodoo.jsonlogviewer.files.LineIndex;
import org.projectvoodoo.jsonlogviewer.files.LogLevels;
import org.projectvoodoo.jsonlogviewer.files.Schema;

/**
 * Lazy TableModel: Zeilen werden erst gelesen und geparst, wenn die JTable sie anzeigt.
 * Ein LRU-Cache hält die zuletzt sichtbaren Zeilen.
 *
 * Model-Spalte 0 ist die Zeilennummer, Model-Spalte k+1 ist Schema-Spalte k.
 */
public final class LogTableModel extends AbstractTableModel {

    /** @param levelRank Rang des Loglevels der Zeile ({@link LogLevels}), 0 = unbekannt */
    public record Row(String[] cells, Color background, boolean invalid, int levelRank) {}

    private static final int CACHE_SIZE = 20_000;
    private static final int MAX_CELL_CHARS = 2_000;

    private final LineIndex index;
    private final Schema schema;
    private final Schema.Column[] cols; // aktueller Stand (Sichtbarkeit, Formatter, Breite)
    private int[] filter;      // null = alle Zeilen
    private int filterCount;
    private int rowCount;
    private int levelColumn; // Schema-Spalte mit dem Loglevel, -1 = keine

    private final Map<Integer, Row> cache = new LinkedHashMap<>(1024, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Integer, Row> e) { return size() > CACHE_SIZE; }
    };

    public LogTableModel(LineIndex index, Schema schema) {
        this.index = index;
        this.schema = schema;
        this.cols = schema.columns.toArray(new Schema.Column[0]);
        this.rowCount = index == null ? 0 : index.lineCount();
        this.levelColumn = findLevelColumn(cols);
    }

    /** Spalte vom Typ Loglevel, sonst eine Spalte mit "level" im Pfad. */
    private static int findLevelColumn(Schema.Column[] cols) {
        for (int k = 0; k < cols.length; k++) if (cols[k].logLevel()) return k;
        for (int k = 0; k < cols.length; k++) {
            String p = cols[k].path().toLowerCase(java.util.Locale.ROOT);
            if (!cols[k].isRaw() && (p.equals("level") || p.endsWith(".level") || p.endsWith("loglevel") || p.equals("severity"))) return k;
        }
        return -1;
    }

    public Schema schema() { return schema; }
    public LineIndex index() { return index; }
    public boolean isFiltered() { return filter != null; }

    /** Anzahl Schema-Spalten (ohne Zeilennummer). */
    public int schemaColumnCount() { return cols.length; }

    /** Schema-Spalte k (0-basiert, ohne Zeilennummer). */
    public Schema.Column column(int k) { return cols[k]; }

    /** Ersetzt Schema-Spalte k; bei geändertem Formatter werden die Zellen neu berechnet. */
    public void setColumn(int k, Schema.Column c) {
        boolean reformat = c.formatter() != cols[k].formatter();
        cols[k] = c;
        int lc = findLevelColumn(cols);
        if (lc != levelColumn) { levelColumn = lc; reformat = true; }
        if (reformat) {
            cache.clear();
            if (rowCount > 0) fireTableRowsUpdated(0, rowCount - 1); // erhält die Auswahl
        }
    }

    /** Neue indizierte Zeilen übernehmen (vom EDT aus periodisch aufgerufen). */
    public void refreshRowCount() {
        if (index == null || filter != null) return;
        int n = index.lineCount();
        if (n > rowCount) {
            int old = rowCount;
            rowCount = n;
            fireTableRowsInserted(old, n - 1);
        }
    }


    /** Zeile neu lesen lassen (Tail: die letzte Zeile kann beim Schreiben noch gewachsen sein). */
    public void invalidateLine(int line) {
        if (cache.remove(line) != null) {
            int r = filter == null ? line : Arrays.binarySearch(filter, 0, filterCount, line);
            if (r >= 0 && r < rowCount) fireTableRowsUpdated(r, r);
        }
    }

    /** Filter um Zeilen ab {@code fromLine} ersetzen (Tail mit aktivem Filter). Zeilen aufsteigend. */
    public void replaceFilterTail(int fromLine, int[] lines, int count) {
        if (filter == null) return;
        int keep = Arrays.binarySearch(filter, 0, filterCount, fromLine);
        if (keep < 0) keep = -keep - 1;
        int old = rowCount;
        int need = keep + count;
        if (need > filter.length) filter = Arrays.copyOf(filter, Math.max(need, filter.length * 2));
        System.arraycopy(lines, 0, filter, keep, count);
        filterCount = need;
        rowCount = need;
        if (need < old) fireTableRowsDeleted(need, old - 1);
        if (keep < Math.min(old, need)) fireTableRowsUpdated(keep, Math.min(old, need) - 1);
        if (need > old) fireTableRowsInserted(old, need - 1);
    }

    public void setFilter(int[] lines, int count) {
        this.filter = lines;
        this.filterCount = count;
        this.rowCount = lines == null ? (index == null ? 0 : index.lineCount()) : count;
        fireTableDataChanged();
    }

    /** View-Zeile -> Zeilennummer in der Datei (0-basiert). */
    public int lineAt(int viewRow) {
        return filter == null ? viewRow : filter[viewRow];
    }

    /** Nächste View-Zeile mit Zeilennummer >= line (für "Gehe zu" im Filter). */
    public int nearestViewRow(int line) {
        if (filter == null) return Math.min(line, rowCount - 1);
        int idx = Arrays.binarySearch(filter, 0, filterCount, line);
        if (idx < 0) idx = -idx - 1;
        return Math.min(idx, filterCount - 1);
    }

    @Override public int getRowCount() { return rowCount; }
    @Override public int getColumnCount() { return cols.length + 1; }

    @Override public String getColumnName(int c) {
        return c == 0 ? "#" : cols[c - 1].name();
    }

    @Override public Class<?> getColumnClass(int c) {
        return c == 0 ? Integer.class : String.class;
    }

    @Override public Object getValueAt(int r, int c) {
        if (c == 0) return lineAt(r) + 1;
        return row(r).cells()[c - 1];
    }

    public Row row(int viewRow) {
        int line = lineAt(viewRow);
        Row row = cache.get(line);
        if (row == null) {
            row = load(line);
            cache.put(line, row);
        }
        return row;
    }

    private Row load(int line) {
        String text;
        try {
            text = index.readLine(line);
        } catch (IOException e) {
            String[] cells = new String[cols.length];
            Arrays.fill(cells, "");
            cells[0] = "Lesefehler: " + e.getMessage();
            return new Row(cells, null, true, 0);
        }
        return extract(text);
    }

    private Row extract(String text) {
        int n = cols.length;
        String[] cells = new String[n];
        Object root;
        try {
            root = index.parse(text);
        } catch (RuntimeException e) {
            Arrays.fill(cells, "");
            for (int k = 0; k < n; k++) if (cols[k].isRaw()) cells[k] = cell(text);
            if (n > 0 && cells[0].isEmpty()) cells[0] = cell("⚠ kein JSON: " + text);
            return new Row(cells, null, true, 0);
        }
        for (int k = 0; k < n; k++) cells[k] = cell(displayValue(cols[k], root, text));
        int rank = levelColumn >= 0 ? LogLevels.rank(displayValue(cols[levelColumn], root, text)) : 0;
        return new Row(cells, schema.colorFor(root), false, rank);
    }

    /** Wert einer Spalte, wie er angezeigt (und gefiltert) wird: inkl. Formatter. */
    static String displayValue(Schema.Column col, Object root, String rawLine) {
        if (col.isRaw()) return rawLine;
        return col.formatter().apply(Json.toDisplay(Json.get(root, col.segments())));
    }

    /** Zelltext einzeilig und begrenzt halten (Rendering großer Werte ist teuer). */
    private static String cell(String s) {
        if (s.length() > MAX_CELL_CHARS) s = s.substring(0, MAX_CELL_CHARS) + " …";
        if (s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0 || s.indexOf('\t') >= 0)
            s = s.replace("\r\n", " ⏎ ").replace('\n', '⏎').replace('\r', ' ').replace('\t', ' ');
        return s;
    }
}
