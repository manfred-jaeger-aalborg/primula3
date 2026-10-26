package RBNgui;

import PyManager.JepManager;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.*;
import java.awt.event.*;
import java.io.File;

/**
 * Settings for GNN models (COMPUTEWITHTORCH): the Python environment with
 * jep and torch. The environment is used right away and saved for later
 * runs, also by the command line (see JepManager.getPythonHome).
 */
public class GNNSettings extends JFrame implements ActionListener {

    private final Primula myprimula;
    private final JTextField pythonHomePath = new JTextField(36);
    private final JLabel status = new JLabel();
    private final JLabel current = new JLabel();
    private final JButton browseButton = new JButton("Browse...");
    private final JButton saveButton = new JButton("Save");
    private final JButton removeButton = new JButton("Remove saved");
    private final JButton closeButton = new JButton("Close");

    public GNNSettings(Primula primula) {
        myprimula = primula;

        setTitle("GNN Settings");
        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);

        JPanel envPanel = new JPanel(new BorderLayout(6, 0));
        envPanel.add(new JLabel("Python environment:"), BorderLayout.WEST);
        envPanel.add(pythonHomePath, BorderLayout.CENTER);
        envPanel.add(browseButton, BorderLayout.EAST);

        JPanel infoPanel = new JPanel(new GridLayout(2, 1, 0, 4));
        infoPanel.add(status);
        infoPanel.add(current);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        buttons.add(removeButton);
        buttons.add(saveButton);
        buttons.add(closeButton);

        JPanel content = new JPanel(new BorderLayout(0, 8));
        content.setBorder(BorderFactory.createEmptyBorder(10, 10, 6, 10));
        content.add(new JLabel("<html>Folder of the Python environment with jep and torch "
                + "(e.g. ~/miniconda3/envs/torch), or its bin/python.</html>"), BorderLayout.NORTH);
        JPanel middle = new JPanel(new BorderLayout(0, 8));
        middle.add(envPanel, BorderLayout.NORTH);
        middle.add(infoPanel, BorderLayout.CENTER);
        content.add(middle, BorderLayout.CENTER);
        content.add(buttons, BorderLayout.SOUTH);
        setContentPane(content);

        browseButton.addActionListener(this);
        saveButton.addActionListener(this);
        removeButton.addActionListener(this);
        closeButton.addActionListener(this);
        pythonHomePath.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { checkEnvironment(); }
            public void removeUpdate(DocumentEvent e) { checkEnvironment(); }
            public void changedUpdate(DocumentEvent e) { checkEnvironment(); }
        });

        String home = JepManager.getPythonHome();
        pythonHomePath.setText(home != null ? home : "");
        checkEnvironment();
        showCurrent();

        pack();
        setLocationRelativeTo(null);
        setVisible(true);
    }

    /* Shows whether the entered environment has jep; returns the jep library or null */
    private File checkEnvironment() {
        String text = pythonHomePath.getText().trim();
        File lib = null;
        if (text.isEmpty())
            setStatus("No environment set: GNN models cannot be loaded.", false);
        else {
            File env = JepManager.normalizePythonHome(text);
            if (!env.isDirectory())
                setStatus("This folder does not exist.", false);
            else if ((lib = JepManager.findJepLibrary(env)) == null)
                setStatus("No jep found in this environment (install it with: pip install jep).", false);
            else
                setStatus("jep found: " + lib.getPath(), true);
        }
        saveButton.setEnabled(lib != null);
        return lib;
    }

    private void setStatus(String text, boolean ok) {
        status.setText(text);
        status.setForeground(ok ? new Color(0, 120, 0) : new Color(180, 0, 0));
    }

    private void showCurrent() {
        String home = JepManager.getPythonHome();
        String text = "In use: " + (home != null ? home + " (" + JepManager.getPythonHomeSource() + ")" : "none");
        String loaded = JepManager.getInitializedPythonHome();
        if (JepManager.isJepInitialized() && loaded != null && !loaded.equals(home))
            text += " - jep is already loaded from " + loaded + ": restart PRIMULA to switch";
        current.setText("<html>" + text + "</html>");
    }

    @Override
    public void actionPerformed(ActionEvent e) {
        Object source = e.getSource();
        if (source == browseButton) {
            JFileChooser fileChooser = new JFileChooser(pythonHomePath.getText().trim());
            fileChooser.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
            fileChooser.setFileHidingEnabled(false);
            if (fileChooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION)
                pythonHomePath.setText(fileChooser.getSelectedFile().getPath());
        }
        else if (source == saveButton && checkEnvironment() != null) {
            String home = JepManager.normalizePythonHome(pythonHomePath.getText().trim()).getPath();
            myprimula.setPythonHome(home);
            JepManager.savePythonHome(home);
            pythonHomePath.setText(home);
            showCurrent();
            String env = System.getenv("PYTHON_PRIMULA");
            if (env != null && !env.isEmpty() && !env.equals(home))
                JOptionPane.showMessageDialog(this, "Saved. Note: the PYTHON_PRIMULA environment variable is set ("
                        + env + "),\nso when PRIMULA starts it is used instead of the saved setting.");
        }
        else if (source == removeButton) {
            JepManager.savePythonHome(null);
            myprimula.setPythonHome(null);
            String home = JepManager.getPythonHome();
            pythonHomePath.setText(home != null ? home : "");
            showCurrent();
        }
        else if (source == closeButton)
            dispose();
    }
}
