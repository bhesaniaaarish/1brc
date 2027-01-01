/*
 * Reference implementation for the 1BRC harness.
 * Author: Aarish Bhesania
 *
 * Slow on purpose: it is the correctness oracle, never a speed candidate.  It reads
 * the file line by line, keeps a TreeMap of running values, and prints the result
 * with the challenge's rounding: mean = (Math.round(sum * 10.0) / 10.0) / count, then
 * every figure rounded with Math.round(value * 10.0) / 10.0 and printed the way
 * Double.toString prints it.
 *
 * Run: java Reference measurements.txt > expected.txt
 */
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.TreeMap;

public final class Reference {

    public static void main(String[] args) throws IOException {
        Path file = Paths.get(args.length > 0 ? args[0] : "measurements.txt");
        Map<String, double[]> agg = new TreeMap<>();
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                int semi = line.indexOf(';');
                String name = line.substring(0, semi);
                double v = Double.parseDouble(line.substring(semi + 1));
                double[] e = agg.get(name);
                if (e == null) {
                    agg.put(name, new double[]{v, v, v, 1});
                } else {
                    if (v < e[0]) e[0] = v;
                    if (v > e[1]) e[1] = v;
                    e[2] += v;
                    e[3]++;
                }
            }
        }
        StringBuilder sb = new StringBuilder(1 << 16);
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, double[]> en : agg.entrySet()) {
            double[] e = en.getValue();
            double mean = (Math.round(e[2] * 10.0) / 10.0) / e[3];
            if (!first) sb.append(", ");
            first = false;
            sb.append(en.getKey()).append('=')
              .append(Double.toString(round(e[0]))).append('/')
              .append(Double.toString(round(mean))).append('/')
              .append(Double.toString(round(e[1])));
        }
        sb.append('}');
        System.out.println(sb);
    }

    private static double round(double value) {
        return Math.round(value * 10.0) / 10.0;
    }
}
