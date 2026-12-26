package com.claws.dsh.desktop;

/**
 * 四档长宽比版式。元素顺序/层叠关系恒定，只按桶翻译位置、内边距、可用宽度——
 * 不改变组件排列次序，不把按钮换行重排。
 */
public final class ResponsiveLayout {
    private ResponsiveLayout() {}
    public enum Bucket { WIDE, STANDARD, SQUARE, TALL }
    public static final class Metrics {
        public final Bucket bucket;
        public final int maxWidth;
        public final int top;
        public final int sidePad;
        public final int gap;
        Metrics(Bucket b, int w, int t, int s, int g) { bucket=b; maxWidth=w; top=t; sidePad=s; gap=g; }
    }
    public static Metrics metrics(int width, int height) {
        double r = height <= 0 ? 1.0 : (double) width / (double) height;
        Bucket b;
        if (r >= 1.55) b = Bucket.WIDE;
        else if (r >= 1.20) b = Bucket.STANDARD;
        else if (r >= 0.85) b = Bucket.SQUARE;
        else b = Bucket.TALL;
        switch (b) {
            case WIDE: return new Metrics(b, 820, 38, 44, 14);
            case STANDARD: return new Metrics(b, 720, 28, 34, 12);
            case SQUARE: return new Metrics(b, 660, 22, 26, 10);
            default: return new Metrics(b, Math.max(420, Math.min(620, width - 44)), 16, 18, 8);
        }
    }
}
