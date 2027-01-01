/*
 * Dataset generator for the 1BRC harness.
 * Author: Aarish Bhesania
 *
 * Usage: java Generator <rows> <out> <seed> [stationCount] [mode] [stationCsv]
 *   mode: default | long | utf8
 *   stationCsv: stations.txt (name;value lines, '#' comments)
 *
 * Row format: StationName;temperature\n with one fractional digit, temperature -99.9..99.9.
 */
import java.io.BufferedOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

public final class Generator {

    public static void main(String[] args) throws IOException {
        long rows = Long.parseLong(args[0]);
        String out = args[1];
        long seed = Long.parseLong(args[2]);
        int stationCount = args.length > 3 ? Integer.parseInt(args[3]) : 413;
        String mode = args.length > 4 ? args[4] : "default";
        String csv = args.length > 5 ? args[5] : "data/stations.txt";

        List<String> all = new ArrayList<>();
        for (String line : Files.readAllLines(Paths.get(csv), StandardCharsets.UTF_8)) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            all.add(line.substring(0, line.indexOf(';')));
        }
        Random rnd = new Random(seed);
        Collections.shuffle(all, rnd);
        List<String> names = new ArrayList<>(all.subList(0, Math.min(stationCount, all.size())));

        if (mode.equals("long")) {
            // names from 17 to 100 bytes, mixed with normal ones
            for (int i = 0; i < names.size() / 2; i++) {
                StringBuilder sb = new StringBuilder(names.get(i));
                while (sb.length() < 60 + (i % 40)) sb.append(" Extended District");
                names.set(i, sb.substring(0, Math.min(100, sb.length())));
            }
        } else if (mode.equals("utf8")) {
            String[] utf = {"M\u00fcnchen", "Z\u00fcrich", "S\u00e3o Paulo", "\u00c5rhus", "\u0130stanbul",
                    "\u041c\u043e\u0441\u043a\u0432\u0430", "\u6771\u4eac", "\u0926\u093f\u0932\u094d\u0932\u0940",
                    "K\u00f8benhavn", "Bogot\u00e1", "M\u00e1laga", "\u00d6rebro"};
            for (int i = 0; i < utf.length && i < names.size(); i++) {
                names.set(i, utf[i]);
            }
        }

        byte[][] bytes = new byte[names.size()][];
        for (int i = 0; i < names.size(); i++) {
            bytes[i] = names.get(i).getBytes(StandardCharsets.UTF_8);
        }

        int n = names.size();
        byte[] buf = new byte[1 << 20];
        int bp = 0;
        try (BufferedOutputStream os = new BufferedOutputStream(new FileOutputStream(out), 1 << 20)) {
            for (long i = 0; i < rows; i++) {
                byte[] nb = bytes[rnd.nextInt(n)];
                if (bp + nb.length + 8 > buf.length) {
                    os.write(buf, 0, bp);
                    bp = 0;
                }
                System.arraycopy(nb, 0, buf, bp, nb.length);
                bp += nb.length;
                buf[bp++] = ';';
                int t = rnd.nextInt(1999) - 999;
                if (t < 0) {
                    buf[bp++] = '-';
                    t = -t;
                }
                int whole = t / 10;
                if (whole >= 10) {
                    buf[bp++] = (byte) ('0' + whole / 10);
                }
                buf[bp++] = (byte) ('0' + whole % 10);
                buf[bp++] = '.';
                buf[bp++] = (byte) ('0' + t % 10);
                buf[bp++] = '\n';
            }
            os.write(buf, 0, bp);
        }
    }
}
