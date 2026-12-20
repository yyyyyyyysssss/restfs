package io.restfs.access;

import java.util.ArrayList;
import java.util.List;

/** Inclusive offsets. Only satisfiable intervals reach the storage layer. */
record ByteRange(long start, long end) {
    private static final int MAX_RANGES = 100;

    long length() {
        return end - start + 1;
    }

    String contentRange(long size) {
        return "bytes " + start + "-" + end + "/" + size;
    }

    /** Parses the range set after "bytes=". An empty result means no satisfiable ranges. */
    static List<ByteRange> parse(String set, long size) {
        var ranges = new ArrayList<ByteRange>();
        int count = 0;
        for (String element : set.split(",")) {
            String spec = element.trim();
            if (spec.isEmpty()) continue;
            if (++count > MAX_RANGES) throw new IllegalArgumentException("Too many ranges");
            int dash = spec.indexOf('-');
            if (dash < 0 || spec.length() == 1) throw new IllegalArgumentException("Invalid range");
            long start;
            long end = size - 1;
            if (dash == 0) {
                long suffix = decimal(spec.substring(1));
                start = Math.max(0, size - suffix);
            } else {
                start = decimal(spec.substring(0, dash));
                if (dash + 1 < spec.length()) {
                    long last = decimal(spec.substring(dash + 1));
                    if (last < start) throw new IllegalArgumentException("Reversed range");
                    end = Math.min(end, last);
                }
            }
            if (start < size) mergeOverlaps(ranges, start, end);
        }
        return ranges;
    }

    // Saturate unbounded HTTP decimal numerals instead of overflowing a signed long.
    private static long decimal(String text) {
        long value = 0;
        for (int i = 0; i < text.length(); i++) {
            int digit = text.charAt(i) - '0';
            if (digit < 0 || digit > 9) throw new IllegalArgumentException("Invalid byte offset");
            value = value > (Long.MAX_VALUE - digit) / 10 ? Long.MAX_VALUE : value * 10 + digit;
        }
        return value;
    }

    // Preserve the first requested position of each group, including out-of-order requests.
    private static void mergeOverlaps(List<ByteRange> ranges, long start, long end) {
        int position = ranges.size();
        for (int i = ranges.size() - 1; i >= 0; i--) {
            ByteRange other = ranges.get(i);
            if (other.start > end || other.end < start) continue;
            start = Math.min(start, other.start);
            end = Math.max(end, other.end);
            position = i;
            ranges.remove(i);
        }
        ranges.add(position, new ByteRange(start, end));
    }
}
