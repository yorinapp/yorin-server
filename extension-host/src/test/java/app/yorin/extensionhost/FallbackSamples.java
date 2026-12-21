package app.yorin.extensionhost;

/**
 * Methods the register-by-register translator ([DexFallback]) is tested with: the shapes dex has and the JVM is
 * strict about. No lambdas, no inner classes and nothing beyond the JDK, so the converted class loads alone.
 */
public final class FallbackSamples {
    public interface Shape { int area(); }

    public static final class Sq implements Shape {
        final int s;
        public Sq(int s) { this.s = s; }
        public int area() { return s * s; }
    }

    public static final class Rect implements Shape {
        final int w, h;
        public Rect(int w, int h) { this.w = w; this.h = h; }
        public int area() { return w * h; }
    }

    static int counter;
    long total;

    /** A register that is a String on one path and an Integer or a StringBuilder on others. */
    public static String typeConflict(int k) {
        Object o;
        if (k > 10) {
            o = "big" + k;
        } else if (k > 0) {
            o = Integer.valueOf(k);
        } else {
            o = new StringBuilder("neg").append(k);
        }
        String r = o.toString();
        if (o instanceof String) {
            r += ":" + ((String) o).length();
        } else if (o instanceof Integer) {
            r += ":" + (((Integer) o) + 1);
        }
        return r;
    }

    /** An interface-typed value that two classes share, and a null that becomes an object. */
    public static int interfaces(int k) {
        Shape s = k % 2 == 0 ? new Sq(k) : new Rect(k, 2);
        Shape t = null;
        for (int i = 0; i < 3; i++) {
            if (t == null) {
                t = s;
            } else {
                t = new Sq(i + k);
            }
        }
        return s.area() * 100 + t.area();
    }

    /** long and double in pairs, in loops, with ints between and conversions. */
    public static long wide(long a, double d, int n) {
        long sum = a;
        double acc = d;
        for (int i = 0; i < n; i++) {
            sum += (long) i * a;
            sum ^= (sum >>> 3) + i;
            acc = acc * 1.5 + i;
            if (acc > 1e6) {
                acc = acc / 1000.0;
            }
            sum -= (long) acc;
        }
        float f = (float) acc;
        int small = (int) sum;
        short sh = (short) small;
        byte by = (byte) (small >> 4);
        char ch = (char) (small >> 2);
        return sum + Double.doubleToLongBits(acc) + (long) f + sh + by + ch + Math.max(a, sum) + Long.compare(a, sum);
    }

    /** A packed switch, a sparse switch and a switch on a string-free path with fallthrough. */
    public static int switches(int k) {
        int r = 0;
        switch (k) {
            case 0: r += 3;
            case 1: r += 5; break;
            case 2: r = 7; break;
            case 3: r = 11; break;
            case 4: r = 13; break;
            default: r = -1;
        }
        switch (k * 1000) {
            case 0: r += 1; break;
            case 1000: r += 20; break;
            case 4000: r += 300; break;
            case 100000: r += 4000; break;
            default: r += 50000;
        }
        return r;
    }

    /** Several catch types, a finally that runs on every path, a handler that rethrows, nesting. */
    public static String tryCatch(String text, int[] data, int index) {
        StringBuilder sb = new StringBuilder();
        int number = -1;
        try {
            try {
                number = Integer.parseInt(text);
                sb.append("n").append(number);
                sb.append("d").append(data[index]);
                if (number == 0) {
                    throw new IllegalStateException("zero");
                }
                sb.append("q").append(100 / number);
            } catch (NumberFormatException e) {
                sb.append("nfe");
            } catch (ArrayIndexOutOfBoundsException e) {
                sb.append("oob");
            } finally {
                sb.append("f");
                counter++;
            }
        } catch (IllegalStateException e) {
            sb.append("ise:").append(e.getMessage());
        } catch (ArithmeticException e) {
            sb.append("arith");
        }
        return sb.append(number).toString();
    }

    /** Arrays: fill-array-data, a filled string array, a multi-dimensional array, every element width. */
    public static String arrays(int k) {
        int[] ints = {1, 2, 3, 40000, -5, 6};
        byte[] bytes = {1, -2, 3, 4, 5};
        long[] longs = {1L, 1L << 40, -7L};
        char[] chars = {'a', 'b', 'c'};
        short[] shorts = {1, 2, -3};
        double[] doubles = {0.5, 2.25};
        boolean[] flags = new boolean[3];
        flags[k % 3] = true;
        String[] names = new String[]{"x", "y" + k, "z"};
        int[][] grid = new int[2][3];
        grid[1][2] = k;
        long s = ints[k % 6] + bytes[k % 5] + longs[k % 3] + chars[k % 3] + shorts[k % 3] + (long) doubles[k % 2];
        return s + names[k % 3] + grid[1][2] + flags.length + (flags[0] ? "t" : "f") + grid.length;
    }

    /** Instance fields, statics, synchronization and exceptions thrown from calls. */
    public static long fields(int k) {
        FallbackSamples o = new FallbackSamples();
        synchronized (FallbackSamples.class) {
            o.total += k;
            counter += 2;
        }
        long r = o.total * 3;
        try {
            Object[] a = new Object[1];
            Object x = a;
            String[] bad = (String[]) x;
            r += bad.length;
        } catch (ClassCastException e) {
            r += 1000;
        }
        return r + counter - counter;
    }

    /** Division and remainder, comparisons, shifts, negative numbers and the constants dex has special forms for. */
    public static String arithmetic(int a, int b) {
        long big = 0x7fffffffffL + a;
        float f = a / 3f;
        double d = b / 7.0;
        int q;
        try {
            q = a / b + a % b;
        } catch (ArithmeticException e) {
            q = -999;
        }
        return q + "," + (a << 3) + "," + (a >> 1) + "," + (a >>> 28) + "," + (big * b) + "," + (f > d) + "," + (-a) + "," + (~b)
            + "," + (a & b) + "," + (a | 0x10000) + "," + (a ^ 0xFFFFF) + "," + 123456789 + "," + (long) 4_000_000_000L
            + "," + Float.compare(f, 2.5f) + "," + (d < 0.1 ? 1 : 2);
    }

    /** A loop that keeps a value in a register while others come and go (a long method's shape). */
    public static int loops(int n) {
        int total = 0;
        String carry = "";
        for (int i = 0; i < n; i++) {
            String part = i % 2 == 0 ? "e" : "o";
            for (int j = 0; j < 3; j++) {
                if ((i + j) % 3 == 0) {
                    continue;
                }
                total += j * i;
                carry = part + j;
            }
            if (total > 1000) {
                break;
            }
        }
        return total + carry.length();
    }
}
