package org.projectvoodoo.jsonlogviewer;

import java.awt.EventQueue;
import java.nio.file.Path;

import javax.swing.UIManager;

import org.projectvoodoo.jsonlogviewer.files.LineIndex;
import org.projectvoodoo.jsonlogviewer.ui.log.JsonLogViewer;

public class JsonLogMain {

    // ================================================================== main

    public static void main(String[] args) {
        Path log = null;
        Path schema = null;
        LineIndex.Mode mode = null;
        boolean tail = false;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ((a.equals("--schema") || a.equals("-s")) && i + 1 < args.length) schema = Path.of(args[++i]);
            else if (a.equals("--ram")) mode = LineIndex.Mode.RAM;
            else if (a.equals("--seek")) mode = LineIndex.Mode.SEEK;
            else if (a.equals("--tail") || a.equals("-f")) tail = true;
            else if (a.equals("-h") || a.equals("--help")) {
                System.out.println("Aufruf: java -jar beswinged.jar [logdatei] [--schema schema.yaml|schema.properties]"
                        + " [--ram|--seek] [--tail]");
                return;
            } else log = Path.of(a);
        }
        Path fLog = log, fSchema = schema;
        LineIndex.Mode fMode = mode;
        boolean fTail = tail;
        EventQueue.invokeLater(() -> {
            try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); } catch (Exception ignored) { }
            JsonLogViewer v = new JsonLogViewer();
            v.restoreOpenFiles(); // Menü Fenster wie beim letzten Mal
            if (fSchema != null) v.loadSchema(fSchema);
            if (fTail) v.setTail(true);
            if (fLog != null) { if (fMode != null) v.openLog(fLog, fMode, true); else v.openLog(fLog); }
            else if (fSchema == null) v.showRestoredActive();
            v.tick();
            v.setVisible(true);
        });
    }
}
