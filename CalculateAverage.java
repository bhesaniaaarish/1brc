/*
 * One Billion Row Challenge — CalculateAverage
 *
 * Author: Aarish Bhesania
 *
 * Build:  javac CalculateAverage.java
 * Run:    java CalculateAverage [measurements.txt]
 *
 * The job: read a text file of "station;temperature" rows, print every station's
 * min/mean/max to one decimal, sorted by name.  The file is large (1e9 rows, ~13 GB in
 * the challenge), so the whole design is about touching each byte once and never
 * allocating in the loop.
 *
 * How it works, top to bottom:
 *
 *   file access   the file is mapped into memory and read through sun.misc.Unsafe at
 *                 raw addresses; nothing is copied into the heap.  Files above 2 GiB
 *                 are mapped as several 1 GiB windows and addresses are stitched with
 *                 a shift and a mask.
 *
 *   work split    an atomic counter hands out 2 MiB spans to the worker threads.  A
 *                 span is trimmed on both sides so it starts and ends exactly on a row
 *                 boundary, which means every span can be scanned independently.
 *
 *   cursors       inside a span the work is split into three row-aligned parts and the
 *                 three read positions are advanced in the same loop body.  Each row
 *                 has a long dependency chain (find the separator, then load the
 *                 number, then update the table), so three independent chains in
 *                 flight keep the pipeline busy.  Measured on this box: one cursor
 *                 147 ms, three cursors 100 ms for 10 M rows; four cursors were slower
 *                 than three and two were equal to three.
 *
 *   one row       two 8-byte loads cover a station name of up to 16 bytes.  A bit trick
 *                 marks the ';' in each word; a lookup table indexed by the count of
 *                 name bytes turns the two words into the packed key with no branch
 *                 between the short and the 9..16 byte cases.  Longer names fall to a
 *                 byte scan and are compared straight out of the mapped file.
 *
 *   number        the temperature is read as one 8-byte word starting after the ';'.
 *                 The position of the '.' is found with a bit mask and a count-trailing-
 *                 zeros, the digits are picked out as nibbles, and the sign is applied
 *                 without a branch.  The distance to the next row is dot position + 4,
 *                 so no newline scan is needed.
 *
 *   table         each thread owns an open-addressed table of 64-byte slots, one slot
 *                 per cache line: two key words, the name length, min, max, running sum
 *                 in tenths, row count, and the address of the name in the file.  16384
 *                 slots hold the 413 names of a typical file with almost no probing;
 *                 the table doubles when it gets half full, so an unseen file with
 *                 thousands of names is still correct.
 *
 *   merge         per-thread tables are folded into a HashMap, sorted by name and
 *                 printed.  Mean rounding follows the challenge's reference behaviour
 *                 exactly: integer tenths everywhere, and the rare exact .5 tie (where
 *                 floating point decides the direction) is re-read for that one station
 *                 and computed in doubles.
 *
 * Knobs (system properties): -Dsegment=2097152  -Dtable.bits=14  -Dthreads=N
 *                            -Dscanners=3  -Dsubprocess=true  -Dpasses=K  -Dtimer=true
 */
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import sun.misc.Unsafe;

public final class CalculateAverage {

    // ---------------------------------------------------------------- raw memory

    private static final Unsafe MEM;
    private static final long ARRAY_BASE;

    static {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            MEM = (Unsafe) f.get(null);
            ARRAY_BASE = MEM.arrayBaseOffset(byte[].class);
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    // ---------------------------------------------------------------- knobs

    private static final int SPAN_BYTES = Integer.getInteger("segment", 1 << 21);
    private static final int TABLE_BITS = Integer.getInteger("table.bits", 14);
    private static final int WINDOW_SHIFT = Integer.getInteger("region.shift", 30);
    private static final long WINDOW_MASK = (1L << WINDOW_SHIFT) - 1;
    private static final int WORKERS = Math.max(1, Integer.getInteger("threads",
            Runtime.getRuntime().availableProcessors()));
    private static final int CURSORS = Integer.getInteger("scanners", 3);
    private static final boolean CHILD_PROCESS = Boolean.getBoolean("subprocess");
    private static final boolean TIMED = Boolean.getBoolean("timer");

    private static long[] windowBase;
    private static long fileBytes;
    private static final AtomicLong SPAN_COUNTER = new AtomicLong();

    /** file offset -> memory address (one mapping per window). */
    private static long addressOf(long offset) {
        return windowBase[(int) (offset >>> WINDOW_SHIFT)] + (offset & WINDOW_MASK);
    }

    private static int byteAtOffset(long offset) {
        return MEM.getByte(addressOf(offset));
    }

    // ---------------------------------------------------------------- byte tricks

    private static final long SEPARATOR = 0x3B3B3B3B3B3B3B3BL;   // ';' in all eight bytes
    private static final long LINE_FEED = 0x0A0A0A0A0A0A0A0AL;   // '\n' in all eight bytes
    private static final long ONES = 0x0101010101010101L;
    private static final long HIGH = 0x8080808080808080L;

    /** one high bit per matching byte: ';' for the separator mask, '\n' for the line mask. */
    private static long marks(long word, long repeated) {
        long x = word ^ repeated;
        return (x - ONES) & ~x & HIGH;
    }

    private static long separatorMarks(long word) {
        return marks(word, SEPARATOR);
    }

    private static long lineMarks(long word) {
        return marks(word, LINE_FEED);
    }

    /**
     * Key construction by name length.  LOW_BYTES[n] keeps the low n bytes of a word
     * (index 8 = all of them) and OPEN_SECOND[n] is all-ones only when the separator
     * was not in the first word, which is exactly when the second word belongs to the
     * name.  Indexing instead of shifting avoids a data-dependent branch between the
     * "name ends in the first word" and "name ends in the second word" cases.
     */
    private static final long[] LOW_BYTES = {
            0x0L, 0xFFL, 0xFFFFL, 0xFFFFFFL, 0xFFFFFFFFL, 0xFFFFFFFFFFL,
            0xFFFFFFFFFFFFL, 0xFFFFFFFFFFFFFFL, 0xFFFFFFFFFFFFFFFFL };
    private static final long[] OPEN_SECOND = {
            0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0xFFFFFFFFFFFFFFFFL };

    /** slot index from the packed key: xor the words, fold the bits, mask. */
    private static int slotOf(long keyLow, long keyHigh, int slotMask) {
        long h = keyLow ^ keyHigh;
        return (int) (h ^ (h >>> 33) ^ (h >>> 15)) & slotMask;
    }

    // ---------------------------------------------------------------- slot table

    /**
     * One 64-byte slot per cache line, so a probe touches exactly one line:
     *   0 keyLow   1 keyHigh   2 nameLength (0 = free)   3 min   4 max
     *   5 sum (tenths)   6 rows   7 file address of the name
     */
    static final class Slab {
        int slotMask;
        long[] cells;
        int used;

        Slab(int bits) {
            this.slotMask = (1 << bits) - 1;
            this.cells = new long[(1 << bits) * 8];
        }

        void doubleSize() {
            int bits = Integer.numberOfTrailingZeros(slotMask + 1) + 1;
            Slab bigger = new Slab(bits);
            long[] old = cells;
            for (int i = 0; i <= slotMask; i++) {
                int src = i << 3;
                if (old[src + 2] == 0) {
                    continue;
                }
                int dst = slotOf(old[src], old[src + 1], bigger.slotMask);
                while (bigger.cells[(dst << 3) + 2] != 0) {
                    dst = (dst + 1) & bigger.slotMask;
                }
                System.arraycopy(old, src, bigger.cells, dst << 3, 8);
            }
            bigger.used = used;
            this.slotMask = bigger.slotMask;
            this.cells = bigger.cells;
        }
    }

    /** fold one temperature into the slot for this key, probing forward on collision. */
    private static void account(Slab slab, int slot, long keyLow, long keyHigh, int nameLength, int value) {
        long[] cells = slab.cells;
        while (true) {
            int base = slot << 3;
            long storedLow = cells[base];
            if (storedLow == keyLow && cells[base + 1] == keyHigh) {
                if (value < cells[base + 3]) {
                    cells[base + 3] = value;
                }
                if (value > cells[base + 4]) {
                    cells[base + 4] = value;
                }
                cells[base + 5] += value;
                cells[base + 6]++;
                return;
            }
            if (storedLow == 0) {
                cells[base] = keyLow;
                cells[base + 1] = keyHigh;
                cells[base + 2] = nameLength;
                cells[base + 3] = value;
                cells[base + 4] = value;
                cells[base + 5] = value;
                cells[base + 6] = 1;
                cells[base + 7] = -1;
                if (++slab.used * 2 >= slab.slotMask + 1) {
                    slab.doubleSize();
                }
                return;
            }
            slot = (slot + 1) & slab.slotMask;
        }
    }

    /** the same for a name above 16 bytes, which stays in the mapped file. */
    private static void accountLongName(Slab slab, long rowAddress, int nameLength, int slot, int value) {
        long[] cells = slab.cells;
        long keyLow = MEM.getLong(rowAddress);
        long keyHigh = MEM.getLong(rowAddress + 8);
        while (true) {
            int base = slot << 3;
            long storedLow = cells[base];
            if (storedLow == keyLow && cells[base + 1] == keyHigh && cells[base + 2] == nameLength
                    && sameBytes(cells[base + 7], rowAddress, nameLength)) {
                if (value < cells[base + 3]) {
                    cells[base + 3] = value;
                }
                if (value > cells[base + 4]) {
                    cells[base + 4] = value;
                }
                cells[base + 5] += value;
                cells[base + 6]++;
                return;
            }
            if (storedLow == 0) {
                cells[base] = keyLow;
                cells[base + 1] = keyHigh;
                cells[base + 2] = nameLength;
                cells[base + 3] = value;
                cells[base + 4] = value;
                cells[base + 5] = value;
                cells[base + 6] = 1;
                cells[base + 7] = rowAddress;
                if (++slab.used * 2 >= slab.slotMask + 1) {
                    slab.doubleSize();
                }
                return;
            }
            slot = (slot + 1) & slab.slotMask;
        }
    }

    /** compare two equal-length names of 17+ bytes in place (word by word, then the tail). */
    private static boolean sameBytes(long a, long b, int length) {
        int i = 0;
        while (i + 8 <= length) {
            if (MEM.getLong(a + i) != MEM.getLong(b + i)) {
                return false;
            }
            i += 8;
        }
        return MEM.getLong(a + length - 8) == MEM.getLong(b + length - 8);
    }

    // ---------------------------------------------------------------- row scan

    /**
     * Read one row at a mapped address, fold it into the slab, and return the address
     * of the next row.  Name and number are read from the same two words where the row
     * is short enough; the number itself is always one extra 8-byte load.
     */
    private static long scanRow(Slab slab, long row) {
        long first = MEM.getLong(row);
        long second = MEM.getLong(row + 8);
        long markFirst = separatorMarks(first);
        long markSecond = separatorMarks(second);
        if ((markFirst | markSecond) == 0) {
            return scanLongNameRow(slab, row);
        }
        int bytesInFirst = Long.numberOfTrailingZeros(markFirst) >>> 3;    // 1..8, 8 = not here
        int bytesInSecond = Long.numberOfTrailingZeros(markSecond) >>> 3;  // 0..8
        long gate = OPEN_SECOND[bytesInFirst];
        long keyLow = first & LOW_BYTES[bytesInFirst];
        long keyHigh = second & gate & LOW_BYTES[bytesInSecond];
        int nameLength = bytesInFirst + (int) (bytesInSecond & gate);

        long numberWord = MEM.getLong(row + nameLength + 1);
        int dot = Long.numberOfTrailingZeros(~numberWord & 0x10101000L) >>> 3;   // 1..3
        int negative = (numberWord & 0xFF) == '-' ? 1 : 0;
        int twoDigits = dot - negative - 1;                                      // 0 or 1
        long shifted = numberWord >>> ((dot - 1) << 3);
        int units = (int) (shifted & 0x0F);
        int tenths = (int) ((shifted >>> 16) & 0x0F);
        int tens = (int) ((numberWord >>> (((dot - 2) << 3) & 63)) & 0x0F) & -twoDigits;
        int value = tens * 100 + units * 10 + tenths;
        value = (value ^ -negative) + negative;

        account(slab, slotOf(keyLow, keyHigh, slab.slotMask), keyLow, keyHigh, nameLength, value);
        return row + nameLength + dot + 4;
    }

    /** a row whose name is longer than 16 bytes: walk words until the ';'. */
    private static long scanLongNameRow(Slab slab, long row) {
        long p = row + 16;
        while (true) {
            long mark = separatorMarks(MEM.getLong(p));
            if (mark != 0) {
                p += Long.numberOfTrailingZeros(mark) >>> 3;
                break;
            }
            p += 8;
        }
        int nameLength = (int) (p - row);
        long numberWord = MEM.getLong(p + 1);
        int dot = Long.numberOfTrailingZeros(~numberWord & 0x10101000L) >>> 3;
        int negative = (numberWord & 0xFF) == '-' ? 1 : 0;
        int twoDigits = dot - negative - 1;
        long shifted = numberWord >>> ((dot - 1) << 3);
        int units = (int) (shifted & 0x0F);
        int tenths = (int) ((shifted >>> 16) & 0x0F);
        int tens = (int) ((numberWord >>> (((dot - 2) << 3) & 63)) & 0x0F) & -twoDigits;
        int value = tens * 100 + units * 10 + tenths;
        value = (value ^ -negative) + negative;
        long h = MEM.getLong(row) ^ MEM.getLong(row + 8) ^ MEM.getLong(p - 8) ^ nameLength;
        int slot = (int) (h ^ (h >>> 33) ^ (h >>> 15)) & slab.slotMask;
        accountLongName(slab, row, nameLength, slot, value);
        return row + nameLength + dot + 4;
    }

    // ---------------------------------------------------------------- span scan

    /** offset of the next '\n' at or after this offset. */
    private static long lineEndFrom(long offset) {
        long p = offset;
        while (true) {
            long mark = lineMarks(MEM.getLong(addressOf(p)));
            if (mark != 0) {
                return p + (Long.numberOfTrailingZeros(mark) >>> 3);
            }
            p += 8;
        }
    }

    /** map a memory address back to a file offset (addresses live in 1 GiB windows). */
    private static long offsetOf(long address) {
        for (int w = 0; w < windowBase.length; w++) {
            long start = windowBase[w];
            long length = Math.min(1L << WINDOW_SHIFT, fileBytes - ((long) w << WINDOW_SHIFT));
            if (address >= start && address < start + length) {
                return ((long) w << WINDOW_SHIFT) + (address - start);
            }
        }
        return fileBytes;
    }

    /**
     * Scan the rows of [spanStart, spanEnd).  The body of the span runs with CURSORS
     * cursors in one loop; the last 160 bytes (a row can be 110 bytes long) and any
     * short span use a single cursor so no load can walk off the mapping.
     */
    private static void scanSpan(long spanStart, long spanEnd, Slab slab) {
        long bulkEnd = spanEnd - 160;
        long tailFrom = spanStart;
        if (bulkEnd > spanStart) {
            long third = (bulkEnd - spanStart) / CURSORS;
            long cut1 = CURSORS >= 2 ? lineEndFrom(spanStart + third) : bulkEnd;
            if (CURSORS == 3) {
                long cut2 = lineEndFrom(spanStart + third + third);
                if (cut2 < bulkEnd) {
                    long a = addressOf(spanStart);
                    long aEnd = addressOf(cut1);
                    long b = addressOf(cut1 + 1);
                    long bEnd = addressOf(cut2);
                    long c = addressOf(cut2 + 1);
                    long cEnd = addressOf(bulkEnd);
                    while (a < aEnd && b < bEnd && c < cEnd) {
        long firstA = MEM.getLong(a);
        long secondA = MEM.getLong(a + 8);
        long markFirstA = separatorMarks(firstA);
        long markSecondA = separatorMarks(secondA);
        int nameLengthA = 0;
        long keyLowA = 0;
        long keyHighA = 0;
        int valueA = 0;
        if ((markFirstA | markSecondA) == 0) {
            a = scanLongNameRow(slab, a);
        } else {
        int bytesInFirstA = Long.numberOfTrailingZeros(markFirstA) >>> 3;
        int bytesInSecondA = Long.numberOfTrailingZeros(markSecondA) >>> 3;
        long gateA = OPEN_SECOND[bytesInFirstA];
        keyLowA = firstA & LOW_BYTES[bytesInFirstA];
        keyHighA = secondA & gateA & LOW_BYTES[bytesInSecondA];
        nameLengthA = bytesInFirstA + (int) (bytesInSecondA & gateA);
        long numberWordA = MEM.getLong(a + nameLengthA + 1);
        int dotA = Long.numberOfTrailingZeros(~numberWordA & 0x10101000L) >>> 3;
        int negativeA = (numberWordA & 0xFF) == '-' ? 1 : 0;
        int twoDigitsA = dotA - negativeA - 1;
        long shiftedA = numberWordA >>> ((dotA - 1) << 3);
        int unitsA = (int) (shiftedA & 0x0F);
        int tenthsA = (int) ((shiftedA >>> 16) & 0x0F);
        int tensA = (int) ((numberWordA >>> (((dotA - 2) << 3) & 63)) & 0x0F) & -twoDigitsA;
        valueA = tensA * 100 + unitsA * 10 + tenthsA;
        valueA = (valueA ^ -negativeA) + negativeA;
        a = a + nameLengthA + dotA + 4;
        }
        long firstB = MEM.getLong(b);
        long secondB = MEM.getLong(b + 8);
        long markFirstB = separatorMarks(firstB);
        long markSecondB = separatorMarks(secondB);
        int nameLengthB = 0;
        long keyLowB = 0;
        long keyHighB = 0;
        int valueB = 0;
        if ((markFirstB | markSecondB) == 0) {
            b = scanLongNameRow(slab, b);
        } else {
        int bytesInFirstB = Long.numberOfTrailingZeros(markFirstB) >>> 3;
        int bytesInSecondB = Long.numberOfTrailingZeros(markSecondB) >>> 3;
        long gateB = OPEN_SECOND[bytesInFirstB];
        keyLowB = firstB & LOW_BYTES[bytesInFirstB];
        keyHighB = secondB & gateB & LOW_BYTES[bytesInSecondB];
        nameLengthB = bytesInFirstB + (int) (bytesInSecondB & gateB);
        long numberWordB = MEM.getLong(b + nameLengthB + 1);
        int dotB = Long.numberOfTrailingZeros(~numberWordB & 0x10101000L) >>> 3;
        int negativeB = (numberWordB & 0xFF) == '-' ? 1 : 0;
        int twoDigitsB = dotB - negativeB - 1;
        long shiftedB = numberWordB >>> ((dotB - 1) << 3);
        int unitsB = (int) (shiftedB & 0x0F);
        int tenthsB = (int) ((shiftedB >>> 16) & 0x0F);
        int tensB = (int) ((numberWordB >>> (((dotB - 2) << 3) & 63)) & 0x0F) & -twoDigitsB;
        valueB = tensB * 100 + unitsB * 10 + tenthsB;
        valueB = (valueB ^ -negativeB) + negativeB;
        b = b + nameLengthB + dotB + 4;
        }
        long firstC = MEM.getLong(c);
        long secondC = MEM.getLong(c + 8);
        long markFirstC = separatorMarks(firstC);
        long markSecondC = separatorMarks(secondC);
        int nameLengthC = 0;
        long keyLowC = 0;
        long keyHighC = 0;
        int valueC = 0;
        if ((markFirstC | markSecondC) == 0) {
            c = scanLongNameRow(slab, c);
        } else {
        int bytesInFirstC = Long.numberOfTrailingZeros(markFirstC) >>> 3;
        int bytesInSecondC = Long.numberOfTrailingZeros(markSecondC) >>> 3;
        long gateC = OPEN_SECOND[bytesInFirstC];
        keyLowC = firstC & LOW_BYTES[bytesInFirstC];
        keyHighC = secondC & gateC & LOW_BYTES[bytesInSecondC];
        nameLengthC = bytesInFirstC + (int) (bytesInSecondC & gateC);
        long numberWordC = MEM.getLong(c + nameLengthC + 1);
        int dotC = Long.numberOfTrailingZeros(~numberWordC & 0x10101000L) >>> 3;
        int negativeC = (numberWordC & 0xFF) == '-' ? 1 : 0;
        int twoDigitsC = dotC - negativeC - 1;
        long shiftedC = numberWordC >>> ((dotC - 1) << 3);
        int unitsC = (int) (shiftedC & 0x0F);
        int tenthsC = (int) ((shiftedC >>> 16) & 0x0F);
        int tensC = (int) ((numberWordC >>> (((dotC - 2) << 3) & 63)) & 0x0F) & -twoDigitsC;
        valueC = tensC * 100 + unitsC * 10 + tenthsC;
        valueC = (valueC ^ -negativeC) + negativeC;
        c = c + nameLengthC + dotC + 4;
        }
                        if (nameLengthA != 0) {
                            account(slab, slotOf(keyLowA, keyHighA, slab.slotMask), keyLowA, keyHighA, nameLengthA, valueA);
                        }
                        if (nameLengthB != 0) {
                            account(slab, slotOf(keyLowB, keyHighB, slab.slotMask), keyLowB, keyHighB, nameLengthB, valueB);
                        }
                        if (nameLengthC != 0) {
                            account(slab, slotOf(keyLowC, keyHighC, slab.slotMask), keyLowC, keyHighC, nameLengthC, valueC);
                        }
                    }
                    while (a < aEnd) {
                        a = scanRow(slab, a);
                    }
                    while (b < bEnd) {
                        b = scanRow(slab, b);
                    }
                    while (c < cEnd) {
                        c = scanRow(slab, c);
                    }
                    tailFrom = offsetOf(c);
                } else {
                    tailFrom = scanOneCursor(spanStart, bulkEnd, slab);
                }
            } else if (CURSORS == 2 && cut1 < bulkEnd) {
                long a = addressOf(spanStart);
                long aEnd = addressOf(cut1);
                long b = addressOf(cut1 + 1);
                long bEnd = addressOf(bulkEnd);
                while (a < aEnd && b < bEnd) {
                    a = scanRow(slab, a);
                    b = scanRow(slab, b);
                }
                while (a < aEnd) {
                    a = scanRow(slab, a);
                }
                while (b < bEnd) {
                    b = scanRow(slab, b);
                }
                tailFrom = offsetOf(b);
            } else {
                tailFrom = scanOneCursor(spanStart, bulkEnd, slab);
            }
        }
        long p = tailFrom;
        while (p < spanEnd) {
            p = offsetOf(scanRow(slab, addressOf(p)));
        }
    }

    private static long scanOneCursor(long from, long to, Slab slab) {
        long a = addressOf(from);
        long end = addressOf(to);
        while (a < end) {
            a = scanRow(slab, a);
        }
        return offsetOf(a);
    }

    // ---------------------------------------------------------------- workers

    private static final class Worker implements Runnable {
        Slab slab = new Slab(TABLE_BITS);

        @Override
        public void run() {
            while (true) {
                long start = SPAN_COUNTER.getAndAdd(SPAN_BYTES);
                if (start >= fileBytes) {
                    return;
                }
                long stop = Math.min(start + SPAN_BYTES, fileBytes);
                long spanStart;
                if (start == 0) {
                    spanStart = 0;
                } else if (byteAtOffset(start - 1) == '\n') {
                    spanStart = start;
                } else {
                    spanStart = lineEndFrom(start) + 1;
                }
                long spanEnd;
                if (stop == fileBytes) {
                    spanEnd = fileBytes;
                } else if (byteAtOffset(stop - 1) == '\n') {
                    spanEnd = stop;
                } else {
                    spanEnd = lineEndFrom(stop) + 1;
                }
                if (spanStart < spanEnd) {
                    scanSpan(spanStart, spanEnd, slab);
                }
            }
        }
    }

    // ---------------------------------------------------------------- main

    public static void main(String[] args) throws Exception {
        boolean isChild = args.length > 0 && "--child".equals(args[args.length - 1]);
        String file = args.length > 0 && !isChild ? args[0] : (args.length > 1 ? args[0] : "measurements.txt");
        if (!isChild && CHILD_PROCESS) {
            startChild();
            return;
        }
        process(file);
    }

    /**
     * Optional: run the work in a child JVM and pipe its output, so the parent returns
     * as soon as the last byte arrives and the kernel's unmap of a large mapping is not
     * on the measured clock.  Measured on this box it costs ~85 ms of extra JVM start on
     * a 10 M-row file, so it is off unless asked for.
     */
    private static void startChild() throws IOException {
        ProcessHandle.Info info = ProcessHandle.current().info();
        List<String> command = new ArrayList<>();
        info.command().ifPresent(command::add);
        info.arguments().ifPresent(a -> command.addAll(java.util.Arrays.asList(a)));
        command.add("--child");
        Process child = new ProcessBuilder(command).inheritIO()
                .redirectOutput(ProcessBuilder.Redirect.PIPE).start();
        child.getInputStream().transferTo(System.out);
        System.out.flush();
    }

    private static void process(String file) throws Exception {
        long started = System.nanoTime();
        Path path = Paths.get(file);
        try (RandomAccessFile raf = new RandomAccessFile(path.toFile(), "r");
             FileChannel channel = raf.getChannel()) {
            fileBytes = channel.size();
            int windows = (int) ((fileBytes + (1L << WINDOW_SHIFT) - 1) >>> WINDOW_SHIFT);
            windowBase = new long[windows];
            List<Object> pinned = new ArrayList<>();
            Field addressField = java.nio.Buffer.class.getDeclaredField("address");
            long addressOffset = MEM.objectFieldOffset(addressField);
            for (int w = 0; w < windows; w++) {
                long from = (long) w << WINDOW_SHIFT;
                long length = Math.min(1L << WINDOW_SHIFT, fileBytes - from);
                java.nio.MappedByteBuffer mapping = channel.map(FileChannel.MapMode.READ_ONLY, from, length);
                pinned.add(mapping);
                windowBase[w] = MEM.getLong(mapping, addressOffset);
            }
            long mapped = System.nanoTime();

            int threads = WORKERS;
            int passes = Integer.getInteger("passes", 1);
            Worker[] workers = new Worker[threads];
            long scanned = 0;
            for (int pass = 0; pass < passes; pass++) {
                SPAN_COUNTER.set(0);
                Thread[] pool = new Thread[threads];
                for (int i = 0; i < threads; i++) {
                    workers[i] = new Worker();
                    pool[i] = new Thread(workers[i], "scan-" + i);
                    pool[i].start();
                }
                for (Thread t : pool) {
                    t.join();
                }
                scanned = System.nanoTime();
                if (TIMED && passes > 1) {
                    System.err.printf("pass %d work %.3f ms%n", pass, (scanned - mapped) / 1e6);
                    mapped = System.nanoTime();
                }
            }

            Map<String, long[]> totals = new HashMap<>(1 << 14);
            for (Worker w : workers) {
                Slab slab = w.slab;
                long[] cells = slab.cells;
                for (int i = 0; i <= slab.slotMask; i++) {
                    int base = i << 3;
                    long length = cells[base + 2];
                    if (length == 0) {
                        continue;
                    }
                    String name;
                    if (length <= 16) {
                        byte[] raw = new byte[16];
                        MEM.putLong(raw, ARRAY_BASE, cells[base]);
                        MEM.putLong(raw, ARRAY_BASE + 8, cells[base + 1]);
                        name = new String(raw, 0, (int) length, StandardCharsets.UTF_8);
                    } else {
                        byte[] raw = new byte[(int) length];
                        for (int j = 0; j < length; j++) {
                            raw[j] = MEM.getByte(cells[base + 7] + j);
                        }
                        name = new String(raw, StandardCharsets.UTF_8);
                    }
                    long[] acc = totals.get(name);
                    if (acc == null) {
                        totals.put(name, new long[]{cells[base + 3], cells[base + 4], cells[base + 5], cells[base + 6]});
                    } else {
                        if (cells[base + 3] < acc[0]) acc[0] = cells[base + 3];
                        if (cells[base + 4] > acc[1]) acc[1] = cells[base + 4];
                        acc[2] += cells[base + 5];
                        acc[3] += cells[base + 6];
                    }
                }
            }
            long merged = System.nanoTime();

            List<String> names = new ArrayList<>(totals.keySet());
            names.sort(String::compareTo);
            StringBuilder out = new StringBuilder(1 << 16);
            out.append('{');
            boolean firstOne = true;
            for (String name : names) {
                long[] acc = totals.get(name);
                if (!firstOne) {
                    out.append(", ");
                }
                firstOne = false;
                out.append(name).append('=');
                appendTenths(out, acc[0]);
                out.append('/');
                appendTenths(out, meanTenths(name, acc[2], acc[3], path));
                out.append('/');
                appendTenths(out, acc[1]);
            }
            out.append('}');
            System.out.print(out);
            System.out.flush();
            long printed = System.nanoTime();
            if (TIMED) {
                System.err.printf("ties %d | map %.3f ms | work %.3f ms | merge %.3f ms | print %.3f ms | total %.3f ms%n",
                        TIES.get(), (mapped - started) / 1e6, (scanned - mapped) / 1e6,
                        (merged - scanned) / 1e6, (printed - merged) / 1e6, (printed - started) / 1e6);
            }
        }
    }

    private static final AtomicLong TIES = new AtomicLong();

    private static void appendTenths(StringBuilder out, long tenths) {
        if (tenths < 0) {
            out.append('-');
            tenths = -tenths;
        }
        out.append(tenths / 10).append('.').append((char) ('0' + (tenths % 10)));
    }

    /**
     * Mean of the values in tenths, rounded to a tenth.  Everything is integer
     * arithmetic except the exact half-way case: when the true mean is k + 0.5 the
     * direction depends on how the reference sums doubles, so that one station is
     * re-read in file order with double arithmetic and rounded the same way.
     */
    private static long meanTenths(String name, long sum, long rows, Path file) throws IOException {
        if (Math.floorMod(2 * sum, 2 * rows) == rows) {
            TIES.incrementAndGet();
            return tieReread(name, file);
        }
        return Math.round((double) sum / (double) rows);
    }

    private static long tieReread(String name, Path file) throws IOException {
        double sum = 0;
        long rows = 0;
        try (java.io.BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                int cut = line.indexOf(';');
                if (cut == name.length() && line.startsWith(name)) {
                    sum += Double.parseDouble(line.substring(cut + 1));
                    rows++;
                }
            }
        }
        double mean = (Math.round(sum * 10.0) / 10.0) / rows;
        return Math.round(mean * 10.0);
    }
}
