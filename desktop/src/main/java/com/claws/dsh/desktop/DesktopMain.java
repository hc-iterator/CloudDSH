package com.claws.dsh.desktop;

import javax.swing.SwingUtilities;
import javax.swing.UIManager;

public final class DesktopMain {
    private DesktopMain() {}
    public static void main(String[] args) {
        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); } catch (Throwable ignored) {}
        SwingUtilities.invokeLater(() -> new DesktopApp().setVisible(true));
    }
}
