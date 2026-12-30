import com.example.fogvision.DehazeProcessor;
import java.util.Random;

/**
 * Synthetic fog test: render a known clear scene J, apply the standard
 * fog model I = J*t + A*(1-t) with depth-dependent transmission t,
 * then check that dehazing moves the result closer to J.
 */
public class DehazeTest {

    static final int W = 320, H = 240;

    public static void main(String[] args) {
        int n = W * H;
        float[][] clear = makeScene(42);          // [0]=R [1]=G [2]=B in [0,1]
        float[] A = {0.92f, 0.93f, 0.95f};        // airlight: bright, slightly blue fog

        // Depth grows from near (left) to far (right); beta controls fog density.
        float beta = 0.9f;
        float[][] foggy = new float[3][n];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                int i = y * W + x;
                float depth = 0.5f + 3.0f * (x / (float) (W - 1)) + 0.3f * (y / (float) H);
                float t = (float) Math.exp(-beta * depth);
                for (int c = 0; c < 3; c++) {
                    foggy[c][i] = clear[c][i] * t + A[c] * (1f - t);
                }
            }
        }

        System.out.printf("Input fog:       PSNR %.2f dB, contrast(std) %.4f%n",
                psnr(foggy, clear), contrast(foggy));
        System.out.printf("Clear reference: contrast(std) %.4f%n", contrast(clear));

        // Run with physics-only recovery (no contrast stretch) for a fair metric.
        DehazeProcessor.Config noStretch = new DehazeProcessor.Config();
        noStretch.autoContrast = false;
        float[][] out1 = run(foggy, W, H, noStretch);
        System.out.printf("Dehazed (no stretch): PSNR %.2f dB, contrast(std) %.4f%n",
                psnr(out1, clear), contrast(out1));

        // Full default pipeline (with contrast stretch).
        float[][] out2 = run(foggy, W, H, new DehazeProcessor.Config());
        System.out.printf("Dehazed (default):    PSNR %.2f dB, contrast(std) %.4f%n",
                psnr(out2, clear), contrast(out2));

        // Stronger fog: the case the app most needs to handle.
        float[][] veryFoggy = new float[3][n];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                int i = y * W + x;
                float depth = 0.5f + 3.0f * (x / (float) (W - 1));
                float t = (float) Math.exp(-1.6f * depth);
                for (int c = 0; c < 3; c++) {
                    veryFoggy[c][i] = clear[c][i] * t + A[c] * (1f - t);
                }
            }
        }
        System.out.printf("Very dense fog input: PSNR %.2f dB%n", psnr(veryFoggy, clear));
        float[][] out3 = run(veryFoggy, W, H, noStretch);
        System.out.printf("Very dense fog dehazed: PSNR %.2f dB%n", psnr(out3, clear));

        // Hard checks: dehazing must improve fidelity and contrast in both cases.
        boolean ok = psnr(out1, clear) > psnr(foggy, clear) + 3.0
                && contrast(out1) > contrast(foggy)
                && psnr(out3, clear) > psnr(veryFoggy, clear) + 3.0;
        System.out.println(ok ? "PASS" : "FAIL");

        // Speed check at the app's preview size, after warm-up.
        benchmark(foggy);
        if (!ok) System.exit(1);
    }

    static float[][] run(float[][] img, int w, int h, DehazeProcessor.Config cfg) {
        int n = w * h;
        int[] src = new int[n];
        int[] dst = new int[n];
        for (int i = 0; i < n; i++) {
            src[i] = pack(img[0][i], img[1][i], img[2][i]);
        }
        new DehazeProcessor(cfg).process(src, dst, w, h);
        float[][] out = new float[3][n];
        for (int i = 0; i < n; i++) {
            out[0][i] = ((dst[i] >> 16) & 0xFF) / 255f;
            out[1][i] = ((dst[i] >> 8) & 0xFF) / 255f;
            out[2][i] = (dst[i] & 0xFF) / 255f;
        }
        return out;
    }

    static int pack(float r, float g, float b) {
        int R = Math.round(clamp(r) * 255), G = Math.round(clamp(g) * 255), B = Math.round(clamp(b) * 255);
        return 0xFF000000 | (R << 16) | (G << 8) | B;
    }

    static float clamp(float v) { return Math.max(0f, Math.min(1f, v)); }

    static float[][] makeScene(long seed) {
        Random rnd = new Random(seed);
        int n = W * H;
        float[][] s = new float[3][n];
        // Random-coloured blocks give plenty of edges and texture.
        int block = 24;
        int bw = (W + block - 1) / block, bh = (H + block - 1) / block;
        float[][] colors = new float[bw * bh][3];
        for (float[] c : colors) {
            c[0] = 0.15f + 0.7f * rnd.nextFloat();
            c[1] = 0.15f + 0.7f * rnd.nextFloat();
            c[2] = 0.15f + 0.7f * rnd.nextFloat();
        }
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                int i = y * W + x;
                float[] c = colors[(y / block) * bw + (x / block)];
                float grad = 0.85f + 0.15f * (x / (float) W);
                for (int k = 0; k < 3; k++) {
                    s[k][i] = clamp(c[k] * grad + 0.02f * (rnd.nextFloat() - 0.5f));
                }
            }
        }
        return s;
    }

    static double psnr(float[][] a, float[][] b) {
        double mse = 0;
        int n = a[0].length;
        for (int c = 0; c < 3; c++) {
            for (int i = 0; i < n; i++) {
                double d = a[c][i] - b[c][i];
                mse += d * d;
            }
        }
        mse /= (3.0 * n);
        return mse == 0 ? 99 : 10 * Math.log10(1.0 / mse);
    }

    static double contrast(float[][] img) {
        int n = img[0].length;
        double mean = 0;
        double[] lum = new double[n];
        for (int i = 0; i < n; i++) {
            lum[i] = 0.299 * img[0][i] + 0.587 * img[1][i] + 0.114 * img[2][i];
            mean += lum[i];
        }
        mean /= n;
        double var = 0;
        for (double l : lum) var += (l - mean) * (l - mean);
        return Math.sqrt(var / n);
    }

    static void benchmark(float[][] img) {
        int n = W * H;
        int[] src = new int[n];
        int[] dst = new int[n];
        for (int i = 0; i < n; i++) src[i] = pack(img[0][i], img[1][i], img[2][i]);
        DehazeProcessor p = new DehazeProcessor();
        for (int k = 0; k < 20; k++) p.process(src, dst, W, H);
        int runs = 60;
        long t0 = System.nanoTime();
        for (int k = 0; k < runs; k++) p.process(src, dst, W, H);
        double ms = (System.nanoTime() - t0) / 1e6 / runs;
        System.out.printf("Speed (320x240, desktop JVM): %.2f ms/frame%n", ms);
    }
}
