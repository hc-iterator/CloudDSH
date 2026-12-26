package com.claws.dsh.desktop;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;

/** 自绘圆角卡片（Swing）。 */
final class RoundedPanel extends JPanel {
    private final Color fill, stroke;
    private final int arc;
    RoundedPanel(Color fill, Color stroke, int arc) {
        this.fill = fill; this.stroke = stroke; this.arc = arc;
        setOpaque(false);
    }
    @Override protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(fill);
            g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - 1, arc, arc);
            if (stroke != null) {
                g2.setColor(stroke);
                g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, arc, arc);
            }
        } finally { g2.dispose(); }
        super.paintComponent(g);
    }
}

/** 扁平胶囊按钮（自绘背景 + 文字）。 */
final class PillButton extends JButton {
    private Color fill, textColor;
    PillButton(String text, boolean primary) {
        super(text);
        setFont(DesktopApp.uiFont(15, Font.BOLD));
        setBorder(new EmptyBorder(11, 16, 11, 16));
        setContentAreaFilled(false);
        setFocusPainted(false);
        setBorderPainted(false);
        setOpaque(false);
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        setColors(primary ? DesktopApp.C_PRIMARY : DesktopApp.C_PILL,
                primary ? Color.WHITE : DesktopApp.C_PILL_TEXT);
    }
    void setColors(Color fill, Color textColor) {
        this.fill = fill; this.textColor = textColor;
        setForeground(textColor);
        repaint();
    }
    @Override public Dimension getMaximumSize() {
        return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
    }
    @Override protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            Color c = isEnabled() ? fill : new Color(fill.getRed(), fill.getGreen(), fill.getBlue(), 150);
            g2.setColor(c);
            g2.fillRoundRect(0, 0, getWidth(), getHeight(), getHeight(), getHeight());
        } finally { g2.dispose(); }
        setForeground(isEnabled() ? textColor : new Color(textColor.getRed(), textColor.getGreen(), textColor.getBlue(), 160));
        super.paintComponent(g);
    }
}
