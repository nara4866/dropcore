package jp.dropcore.app;

import java.nio.charset.StandardCharsets;

/**
 * Self-contained QR Code Version 3-L (29x29, up to 53 UTF-8 bytes) encoder.
 * Uses Mask 0 ((r + c) % 2 == 0) with format bits 0x77C4. Zero external dependencies.
 */
public final class QrEncoder {
    public static final int SIZE = 29;
    private static final int DATA_CODEWORDS = 55;
    private static final int EC_CODEWORDS = 15;
    private static final int FORMAT_BITS = 0x77C4;

    private QrEncoder() {}

    public static boolean[][] encode(String text) {
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        if (raw.length > 53) {
            byte[] trimmed = new byte[53];
            System.arraycopy(raw, 0, trimmed, 0, 53);
            raw = trimmed;
        }

        int[] bits = new int[DATA_CODEWORDS * 8];
        int bitPos = 0;
        bitPos = pushBits(bits, bitPos, 0b0100, 4);      // Byte mode
        bitPos = pushBits(bits, bitPos, raw.length, 8);  // Byte count
        for (byte b : raw) {
            bitPos = pushBits(bits, bitPos, b & 0xFF, 8);
        }
        int rem = DATA_CODEWORDS * 8 - bitPos;
        bitPos = pushBits(bits, bitPos, 0, Math.min(4, rem));
        while ((bitPos % 8) != 0) {
            bits[bitPos++] = 0;
        }

        int[] data = new int[DATA_CODEWORDS];
        int byteCount = bitPos / 8;
        for (int i = 0; i < byteCount; i++) {
            int v = 0;
            for (int j = 0; j < 8; j++) {
                v = (v << 1) | bits[i * 8 + j];
            }
            data[i] = v;
        }
        int[] pad = {0xEC, 0x11};
        for (int i = byteCount, p = 0; i < DATA_CODEWORDS; i++, p++) {
            data[i] = pad[p & 1];
        }

        int[] ec = rsEncode(data, EC_CODEWORDS);
        int[] codewords = new int[DATA_CODEWORDS + EC_CODEWORDS];
        System.arraycopy(data, 0, codewords, 0, DATA_CODEWORDS);
        System.arraycopy(ec, 0, codewords, DATA_CODEWORDS, EC_CODEWORDS);

        boolean[][] mat = new boolean[SIZE][SIZE];
        boolean[][] isFunc = new boolean[SIZE][SIZE];

        placeFinder(mat, isFunc, 0, 0);
        placeFinder(mat, isFunc, 0, SIZE - 7);
        placeFinder(mat, isFunc, SIZE - 7, 0);

        // Alignment pattern for Version 3 at (22, 22)
        for (int dr = -2; dr <= 2; dr++) {
            for (int dc = -2; dc <= 2; dc++) {
                int dist = Math.max(Math.abs(dr), Math.abs(dc));
                setFunc(mat, isFunc, 22 + dr, 22 + dc, dist != 1);
            }
        }

        // Timing patterns
        for (int i = 8; i < SIZE - 8; i++) {
            setFunc(mat, isFunc, 6, i, (i % 2) == 0);
            setFunc(mat, isFunc, i, 6, (i % 2) == 0);
        }

        // Dark module
        setFunc(mat, isFunc, SIZE - 8, 8, true);

        // Reserve format areas
        for (int i = 0; i < 9; i++) {
            if (!isFunc[8][i]) setFunc(mat, isFunc, 8, i, false);
            if (!isFunc[i][8]) setFunc(mat, isFunc, i, 8, false);
        }
        for (int i = 0; i < 8; i++) {
            setFunc(mat, isFunc, 8, SIZE - 1 - i, false);
            setFunc(mat, isFunc, SIZE - 1 - i, 8, false);
        }

        // Place data + EC bits + 7 remainder bits
        int totalBits = codewords.length * 8 + 7;
        int[] allBits = new int[totalBits];
        int idx = 0;
        for (int cw : codewords) {
            for (int i = 7; i >= 0; i--) {
                allBits[idx++] = (cw >> i) & 1;
            }
        }

        int bitIdx = 0;
        boolean up = true;
        for (int col = SIZE - 1; col > 0; col -= 2) {
            if (col == 6) col--;
            for (int step = 0; step < SIZE; step++) {
                int r = up ? (SIZE - 1 - step) : step;
                for (int dc = 0; dc >= -1; dc--) {
                    int c = col + dc;
                    if (!isFunc[r][c]) {
                        int b = (bitIdx < totalBits) ? allBits[bitIdx++] : 0;
                        if (((r + c) & 1) == 0) b ^= 1; // Mask 0
                        mat[r][c] = (b == 1);
                    }
                }
            }
            up = !up;
        }

        // Format info around top-left
        int[][] coords1 = {
            {8,0},{8,1},{8,2},{8,3},{8,4},{8,5},{8,7},{8,8},
            {7,8},{5,8},{4,8},{3,8},{2,8},{1,8},{0,8}
        };
        for (int i = 0; i < 15; i++) {
            mat[coords1[i][0]][coords1[i][1]] = (((FORMAT_BITS >> (14 - i)) & 1) == 1);
        }

        // Format info split bottom-left & top-right
        int[][] coords2 = {
            {SIZE-1,8},{SIZE-2,8},{SIZE-3,8},{SIZE-4,8},{SIZE-5,8},{SIZE-6,8},{SIZE-7,8},
            {8,SIZE-8},{8,SIZE-7},{8,SIZE-6},{8,SIZE-5},{8,SIZE-4},{8,SIZE-3},{8,SIZE-2},{8,SIZE-1}
        };
        for (int i = 0; i < 15; i++) {
            mat[coords2[i][0]][coords2[i][1]] = (((FORMAT_BITS >> (14 - i)) & 1) == 1);
        }

        return mat;
    }

    private static int pushBits(int[] bits, int pos, int val, int n) {
        for (int i = n - 1; i >= 0; i--) {
            bits[pos++] = (val >> i) & 1;
        }
        return pos;
    }

    private static void setFunc(boolean[][] mat, boolean[][] isFunc, int r, int c, boolean v) {
        if (r >= 0 && r < SIZE && c >= 0 && c < SIZE) {
            mat[r][c] = v;
            isFunc[r][c] = true;
        }
    }

    private static void placeFinder(boolean[][] mat, boolean[][] isFunc, int r0, int c0) {
        for (int dr = -1; dr <= 7; dr++) {
            for (int dc = -1; dc <= 7; dc++) {
                int r = r0 + dr;
                int c = c0 + dc;
                if (r >= 0 && r < SIZE && c >= 0 && c < SIZE) {
                    int dist = Math.max(Math.abs(dr - 3), Math.abs(dc - 3));
                    setFunc(mat, isFunc, r, c, dist != 2 && dist != 4);
                }
            }
        }
    }

    private static int gfMul(int a, int b) {
        int res = 0;
        for (int i = 0; i < 8; i++) {
            if ((b & 1) != 0) res ^= a;
            int hi = a & 0x80;
            a = (a << 1) & 0xFF;
            if (hi != 0) a ^= 0x1D;
            b >>= 1;
        }
        return res;
    }

    private static int[] rsGenerator(int degree) {
        int[] poly = new int[]{1};
        int root = 1;
        for (int d = 0; d < degree; d++) {
            int[] next = new int[poly.length + 1];
            for (int i = 0; i < poly.length; i++) {
                next[i] ^= poly[i];
                next[i + 1] ^= gfMul(poly[i], root);
            }
            poly = next;
            root = gfMul(root, 2);
        }
        return poly;
    }

    private static int[] rsEncode(int[] data, int ecLen) {
        int[] gen = rsGenerator(ecLen);
        int[] rem = new int[ecLen];
        for (int b : data) {
            int factor = b ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, ecLen - 1);
            rem[ecLen - 1] = 0;
            for (int i = 0; i < ecLen; i++) {
                rem[i] ^= gfMul(gen[i + 1], factor);
            }
        }
        return rem;
    }
}
