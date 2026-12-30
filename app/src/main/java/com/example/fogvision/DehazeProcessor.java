package com.example.fogvision;

import java.util.Arrays;

/**
 * Single-image haze / fog removal.
 *
 * Based on the Dark Channel Prior (He, Sun, Tang, CVPR 2009) with the
 * transmission map refined by a guided filter (He, Sun, Tang, ECCV 2010).
 * An optional luminance stretch (with temporal smoothing) restores contrast
 * that fog has flattened.
 *
 * Pure Java with no Android dependencies, so it can be unit-tested on a
 * plain JVM. All buffers are reused between frames to limit GC pressure.
 */
public final class DehazeProcessor {

    public static final class Config {
        /** Fraction of haze removed, 0..1. Higher = stronger dehazing. */
        public float omega = 0.95f;
        /** Lower bound on transmission. Prevents noise blow-up in dense fog. */
        public float tMin = 0.10f;
        /** Dark-channel window radius in pixels. */
        public int patchRadius = 7;
        /** Guided-filter window radius in pixels. */
        public int guideRadius = 20;
        /** Guided-filter regularisation (edge-preserving smoothness). */
        public float guideEps = 1e-3f;
        /** Stretch luminance so the output uses the full tonal range. */
        public boolean autoContrast = true;
    }

    private final Config cfg;

    private int capacity = 0;
    private float[] r, g, b;        // channels, normalised to [0,1]
    private float[] guide;          // grayscale guide image
    private float[] dark;           // dark channel
    private float[] trans;          // transmission map t(x)
    private float[] scratch;
    private float[] tmp;
    private float[] meanI, meanP, corr, varI, ga, gb, meanA, meanB;
    private final int[] hist = new int[256];

    private boolean hasHistory = false;
    private float smoothLo = 0f;
    private float smoothHi = 1f;

    public DehazeProcessor() {
        this(new Config());
    }

    public DehazeProcessor(Config config) {
        this.cfg = config;
    }

    /**
     * Removes haze from an ARGB image.
     *
     * @param src input pixels, packed ARGB, length >= w*h
     * @param dst output pixels, packed ARGB, length >= w*h (may equal src)
     */
    public void process(int[] src, int[] dst, int w, int h) {
        final int n = w * h;
        ensureCapacity(n);

        // 1. Unpack to normalised floats.
        for (int i = 0; i < n; i++) {
            int p = src[i];
            r[i] = ((p >> 16) & 0xFF) / 255f;
            g[i] = ((p >> 8) & 0xFF) / 255f;
            b[i] = (p & 0xFF) / 255f;
            guide[i] = 0.299f * r[i] + 0.587f * g[i] + 0.114f * b[i];
        }

        // 2. Dark channel: min over colour channels, then min over a local patch.
        for (int i = 0; i < n; i++) {
            scratch[i] = Math.min(r[i], Math.min(g[i], b[i]));
        }
        minFilter(scratch, dark, tmp, w, h, cfg.patchRadius);

        // 3. Atmospheric light: colour of the brightest-looking haze pixels.
        float[] air = estimateAtmosphere(n);
        final float airR = air[0], airG = air[1], airB = air[2];

        // 4. Raw transmission: t~(x) = 1 - omega * min_patch( min_c I_c / A_c ).
        for (int i = 0; i < n; i++) {
            scratch[i] = Math.min(r[i] / airR, Math.min(g[i] / airG, b[i] / airB));
        }
        minFilter(scratch, trans, tmp, w, h, cfg.patchRadius);
        for (int i = 0; i < n; i++) {
            trans[i] = clamp01(1f - cfg.omega * trans[i]);
        }

        // 5. Refine transmission with a guided filter (guide = grayscale image).
        refineWithGuidedFilter(w, h, n);

        // 6. Recover scene radiance: J = (I - A) / max(t, tMin) + A.
        for (int i = 0; i < n; i++) {
            float t = Math.max(trans[i], cfg.tMin);
            r[i] = clamp01((r[i] - airR) / t + airR);
            g[i] = clamp01((g[i] - airG) / t + airG);
            b[i] = clamp01((b[i] - airB) / t + airB);
        }

        // 7. Optional contrast restoration.
        if (cfg.autoContrast) {
            stretchContrast(n);
        }

        // 8. Pack back to ARGB.
        for (int i = 0; i < n; i++) {
            dst[i] = 0xFF000000
                    | (toByte(r[i]) << 16)
                    | (toByte(g[i]) << 8)
                    | toByte(b[i]);
        }
    }

    /** Clears temporal smoothing state, e.g. after a camera restart. */
    public void reset() {
        hasHistory = false;
    }

    // ---------------------------------------------------------------- internals

    private float[] estimateAtmosphere(int n) {
        // Histogram of the dark channel; take the brightest 0.1% of pixels.
        Arrays.fill(hist, 0);
        for (int i = 0; i < n; i++) {
            hist[binOf(dark[i])]++;
        }
        int want = Math.max(1, n / 1000);
        int acc = 0;
        int threshold = 0;
        for (int v = 255; v >= 0; v--) {
            acc += hist[v];
            if (acc >= want) {
                threshold = v;
                break;
            }
        }
        // Among those candidates, pick the pixel with the highest total intensity.
        float best = -1f;
        float ar = 1f, ag = 1f, ab = 1f;
        for (int i = 0; i < n; i++) {
            if (binOf(dark[i]) >= threshold) {
                float s = r[i] + g[i] + b[i];
                if (s > best) {
                    best = s;
                    ar = r[i];
                    ag = g[i];
                    ab = b[i];
                }
            }
        }
        // Avoid division by ~0 later on.
        return new float[] {
                Math.max(ar, 0.05f), Math.max(ag, 0.05f), Math.max(ab, 0.05f)
        };
    }

    private void refineWithGuidedFilter(int w, int h, int n) {
        final int rad = cfg.guideRadius;
        final float eps = cfg.guideEps;

        boxFilter(guide, meanI, tmp, w, h, rad);
        boxFilter(trans, meanP, tmp, w, h, rad);

        for (int i = 0; i < n; i++) scratch[i] = guide[i] * trans[i];
        boxFilter(scratch, corr, tmp, w, h, rad);

        for (int i = 0; i < n; i++) scratch[i] = guide[i] * guide[i];
        boxFilter(scratch, varI, tmp, w, h, rad);

        for (int i = 0; i < n; i++) {
            float mI = meanI[i];
            float mP = meanP[i];
            float var = varI[i] - mI * mI;
            float cov = corr[i] - mI * mP;
            ga[i] = cov / (var + eps);
            gb[i] = mP - ga[i] * mI;
        }

        boxFilter(ga, meanA, tmp, w, h, rad);
        boxFilter(gb, meanB, tmp, w, h, rad);

        for (int i = 0; i < n; i++) {
            trans[i] = meanA[i] * guide[i] + meanB[i];
        }
    }

    private void stretchContrast(int n) {
        Arrays.fill(hist, 0);
        for (int i = 0; i < n; i++) {
            float lum = 0.299f * r[i] + 0.587f * g[i] + 0.114f * b[i];
            hist[binOf(lum)]++;
        }
        int lowCount = Math.max(1, n / 100);     // 1st percentile
        int highCount = n - n / 100;             // 99th percentile
        int acc = 0;
        int lowBin = 0;
        for (int v = 0; v < 256; v++) {
            acc += hist[v];
            if (acc >= lowCount) {
                lowBin = v;
                break;
            }
        }
        acc = 0;
        int highBin = 255;
        for (int v = 0; v < 256; v++) {
            acc += hist[v];
            if (acc >= highCount) {
                highBin = v;
                break;
            }
        }
        float newLo = lowBin / 255f;
        float newHi = highBin / 255f;

        if (!hasHistory) {
            smoothLo = newLo;
            smoothHi = newHi;
            hasHistory = true;
        } else {
            // Exponential smoothing keeps the stretch from flickering frame to frame.
            smoothLo += 0.2f * (newLo - smoothLo);
            smoothHi += 0.2f * (newHi - smoothHi);
        }

        float span = Math.max(smoothHi - smoothLo, 0.05f);
        float lo = smoothLo;
        for (int i = 0; i < n; i++) {
            r[i] = clamp01((r[i] - lo) / span);
            g[i] = clamp01((g[i] - lo) / span);
            b[i] = clamp01((b[i] - lo) / span);
        }
    }

    /** Separable minimum filter with a (2r+1) x (2r+1) window, clamped at borders. */
    private static void minFilter(float[] in, float[] out, float[] tmp, int w, int h, int rad) {
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                float m = Float.MAX_VALUE;
                int from = Math.max(0, x - rad);
                int to = Math.min(w - 1, x + rad);
                for (int k = from; k <= to; k++) {
                    float v = in[row + k];
                    if (v < m) m = v;
                }
                tmp[row + x] = m;
            }
        }
        for (int x = 0; x < w; x++) {
            for (int y = 0; y < h; y++) {
                float m = Float.MAX_VALUE;
                int from = Math.max(0, y - rad);
                int to = Math.min(h - 1, y + rad);
                for (int k = from; k <= to; k++) {
                    float v = tmp[k * w + x];
                    if (v < m) m = v;
                }
                out[y * w + x] = m;
            }
        }
    }

    /** Mean filter with a (2r+1) x (2r+1) window using sliding sums. */
    private static void boxFilter(float[] in, float[] out, float[] tmp, int w, int h, int rad) {
        for (int y = 0; y < h; y++) {
            int row = y * w;
            float sum = 0f;
            int cnt = 0;
            int last = Math.min(rad, w - 1);
            for (int i = 0; i <= last; i++) {
                sum += in[row + i];
                cnt++;
            }
            for (int x = 0; x < w; x++) {
                tmp[row + x] = sum / cnt;
                int add = x + rad + 1;
                if (add < w) {
                    sum += in[row + add];
                    cnt++;
                }
                int rem = x - rad;
                if (rem >= 0) {
                    sum -= in[row + rem];
                    cnt--;
                }
            }
        }
        for (int x = 0; x < w; x++) {
            float sum = 0f;
            int cnt = 0;
            int last = Math.min(rad, h - 1);
            for (int j = 0; j <= last; j++) {
                sum += tmp[j * w + x];
                cnt++;
            }
            for (int y = 0; y < h; y++) {
                out[y * w + x] = sum / cnt;
                int add = y + rad + 1;
                if (add < h) {
                    sum += tmp[add * w + x];
                    cnt++;
                }
                int rem = y - rad;
                if (rem >= 0) {
                    sum -= tmp[rem * w + x];
                    cnt--;
                }
            }
        }
    }

    private void ensureCapacity(int n) {
        if (n <= capacity) return;
        r = new float[n];
        g = new float[n];
        b = new float[n];
        guide = new float[n];
        dark = new float[n];
        trans = new float[n];
        scratch = new float[n];
        tmp = new float[n];
        meanI = new float[n];
        meanP = new float[n];
        corr = new float[n];
        varI = new float[n];
        ga = new float[n];
        gb = new float[n];
        meanA = new float[n];
        meanB = new float[n];
        capacity = n;
    }

    private static int binOf(float v) {
        int bin = (int) (v * 255f + 0.5f);
        return bin < 0 ? 0 : (bin > 255 ? 255 : bin);
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static int toByte(float v) {
        int bin = (int) (v * 255f + 0.5f);
        return bin < 0 ? 0 : (bin > 255 ? 255 : bin);
    }
}
