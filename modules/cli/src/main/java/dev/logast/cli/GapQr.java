package dev.logast.cli;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.Binarizer;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.EncodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.NotFoundException;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.Result;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.multi.qrcode.QRCodeMultiReader;
import com.google.zxing.qrcode.QRCodeReader;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * #384: a gap bundle as QR codes, for a machine whose screen only a phone camera can carry away. The bundle is deflated
 * and written in Base45, which is exactly the QR alphanumeric alphabet (5.5 bits a character), then cut into parts:
 * {@code LG1 <id> <i>/<n> <data>}, one per image. Unpacking takes photos, decodes every code in them, and puts the
 * parts of one bundle back together by id and index.
 */
final class GapQr {
    static final String MAGIC = "LG1";
    /** Base45 characters a code carries: about 800 bytes of deflated text, a code a phone photographs from a screen. */
    static final int PART_CHARS = 1200;
    /** The most a code carries (QR version 40 holds 4296 alphanumerics at ECC L; the part's header takes a few). */
    static final int MAX_PART_CHARS = 4200;
    /** Above this a code drops to ECC L: version 40 holds 3391 alphanumerics at ECC M. */
    private static final int ECC_M_CHARS = 3300;
    private static final int MODULE_PX = 8;
    private static final String B45 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:";
    private static final Pattern PART = Pattern.compile("^" + MAGIC + " ([0-9A-F]{4}) (\\d+)/(\\d+) (.*)$", Pattern.DOTALL);

    static {
        // images only, no window: on macOS AWT would otherwise put an icon in the Dock
        System.setProperty("java.awt.headless", "true");
    }

    private GapQr() {
    }

    /** One QR code's text. */
    record Part(String id, int index, int count, String data) {
        String text() {
            return MAGIC + " " + id + " " + index + "/" + count + " " + data;
        }
    }

    /** The bundle's parts, in order. */
    static List<Part> parts(String bundle) {
        return parts(bundle, PART_CHARS);
    }

    /** The bundle's parts of at most {@code chars} characters each: larger codes, fewer of them. */
    static List<Part> parts(String bundle, int chars) {
        if (chars < 100 || chars > MAX_PART_CHARS) {
            throw new IllegalArgumentException("a QR code carries 100 to " + MAX_PART_CHARS + " characters, not " + chars);
        }
        String data = base45(deflate(bundle.getBytes(StandardCharsets.UTF_8)));
        String id = id(data);
        chars -= chars % 3;   // whole Base45 triplets per code: a code's text checks on its own (see repaired)
        int n = Math.max(1, (data.length() + chars - 1) / chars);
        List<Part> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(new Part(id, i + 1, n, data.substring(i * chars, Math.min(data.length(), (i + 1) * chars))));
        }
        return out;
    }

    /** Writes {@code qr-01.png …} into the folder (removing older ones); returns the files. */
    static List<Path> write(String bundle, Path dir) throws IOException {
        return write(bundle, dir, PART_CHARS);
    }

    static List<Path> write(String bundle, Path dir, int chars) throws IOException {
        List<Part> parts = parts(bundle, chars);
        try (var old = Files.list(dir)) {
            for (Path p : old.filter(p -> p.getFileName().toString().matches("qr-\\d+\\.png")).toList()) {
                Files.delete(p);
            }
        }
        List<Path> out = new ArrayList<>();
        for (Part p : parts) {
            Path file = dir.resolve(String.format("qr-%02d.png", p.index()));
            ImageIO.write(image(p.text()), "png", file.toFile());
            out.add(file);
        }
        return out;
    }

    static BufferedImage image(String text) {
        BitMatrix m;
        try {
            m = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0,
                    Map.of(EncodeHintType.ERROR_CORRECTION, text.length() > ECC_M_CHARS ? ErrorCorrectionLevel.L : ErrorCorrectionLevel.M,
                            EncodeHintType.MARGIN, 4));
        } catch (WriterException e) {
            throw new IllegalStateException("gap: cannot encode a QR code: " + e.getMessage(), e);
        }
        int w = m.getWidth() * MODULE_PX;
        int h = m.getHeight() * MODULE_PX;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_BINARY);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                img.setRGB(x, y, m.get(x / MODULE_PX, y / MODULE_PX) ? 0xFF000000 : 0xFFFFFFFF);
            }
        }
        return img;
    }

    /** The codes' texts found in an image (none: an empty list). */
    static List<String> decode(Path image) throws IOException {
        BufferedImage img = ImageIO.read(image.toFile());
        if (img == null) {
            throw new IOException("not an image this Java reads (PNG, JPEG, GIF, BMP): " + image);
        }
        List<String> out = new ArrayList<>();
        // a phone photo of a screen decodes at some sizes and not others (moiré, perspective): try a ladder of sizes,
        // each with both binarizers, until one gives codes. Real photos (#384) each read only at a few sizes between
        // 800 and 1900 pixels, not at their own 2016.
        Map<DecodeHintType, Object> hints = Map.of(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        for (int max : new int[]{Integer.MAX_VALUE, 1200, 1000, 1400, 1100, 1300, 1600, 900, 1700, 800, 1900, 2400, 700, 600}) {
            BufferedImage candidate = scaled(img, max);
            if (max != Integer.MAX_VALUE && candidate == img) {
                continue;
            }
            LuminanceSource source = luminance(candidate);
            for (Binarizer binarizer : List.of(new HybridBinarizer(source), new GlobalHistogramBinarizer(source))) {
                BinaryBitmap bitmap = new BinaryBitmap(binarizer);
                try {
                    for (Result r : new QRCodeMultiReader().decodeMultiple(bitmap, hints)) {
                        out.add(r.getText());
                    }
                } catch (NotFoundException e) {
                    // none found as several: the single reader below
                }
                if (out.isEmpty()) {
                    try {
                        out.add(new QRCodeReader().decode(bitmap, hints).getText());
                    } catch (ReaderException ignored) {
                        // not at this size
                    }
                }
                if (!out.isEmpty()) {
                    return out;
                }
            }
        }
        return out;
    }

    /** What decoding the images gave: the bundle, or why not. */
    record Assembled(String bundle, String problem) {
    }

    /** The bundle from the codes' texts: one bundle's parts, all of them, in any order and repeated. */
    static Assembled assemble(List<String> texts) {
        Map<String, Map<Integer, Part>> byId = new LinkedHashMap<>();
        for (String t : texts) {
            Matcher m = PART.matcher(t);
            if (m.matches()) {
                Part p = new Part(m.group(1), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)), m.group(4));
                byId.computeIfAbsent(p.id(), k -> new TreeMap<>()).put(p.index(), p);
            }
        }
        if (byId.isEmpty()) {
            return new Assembled(null, "no logast QR code found in the images");
        }
        if (byId.size() > 1) {
            return new Assembled(null, "the images hold parts of " + byId.size() + " bundles (" + String.join(", ", byId.keySet())
                    + "): unpack one at a time");
        }
        Map<Integer, Part> parts = byId.values().iterator().next();
        int n = parts.values().iterator().next().count();
        List<Integer> missing = new ArrayList<>();
        StringBuilder data = new StringBuilder();
        for (int i = 1; i <= n; i++) {
            Part p = parts.get(i);
            if (p == null) {
                missing.add(i);
            } else {
                data.append(p.data());
            }
        }
        if (!missing.isEmpty()) {
            return new Assembled(null, "found " + (n - missing.size()) + " of " + n + " codes; missing: "
                    + String.join(", ", missing.stream().map(i -> String.format("qr-%02d", i)).toList()));
        }
        String joined = data.toString();
        String id = parts.values().iterator().next().id();
        if (!id(joined).equals(id)) {
            joined = repaired(parts, n, id);
            if (joined == null) {
                return new Assembled(null, "the codes' texts do not match the bundle they came from (a character lost or "
                        + "changed on the way: read the codes again)");
            }
        }
        try {
            return new Assembled(new String(inflate(unbase45(joined)), StandardCharsets.UTF_8), null);
        } catch (IllegalArgumentException | DataFormatException e) {
            return new Assembled(null, "the codes do not decode to a bundle: " + e.getMessage());
        }
    }

    /**
     * The codes' data with the spaces a paste lost put back: chat and mail turn two spaces into one, and a space is a
     * Base45 digit. Every code but the last holds the same number of characters (whole triplets), so a shorter one
     * lost some; each place next to a space (or at an end) is tried, a candidate kept when its triplets are valid
     * Base45, and the result taken only when the bundle's id (a hash of all data) matches. Null when nothing does.
     */
    private static String repaired(Map<Integer, Part> parts, int n, String id) {
        int size = 0;
        for (int i = 1; i < n; i++) {
            size = Math.max(size, parts.get(i).data().length());
        }
        size += (3 - size % 3) % 3;   // a code holds whole triplets: when every code lost a space, the longest is short too
        List<List<String>> options = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            String d = parts.get(i).data();
            int lost = i < n ? size - d.length() : 0;
            List<String> ways = lost == 0 ? List.of(d) : spaced(d, lost).stream().filter(GapQr::wholeTriplets).toList();
            if (i == n && lost == 0) {
                List<String> more = new ArrayList<>(List.of(d));
                more.addAll(spaced(d, 1));
                more.addAll(spaced(d, 2));
                ways = more;
            }
            if (ways.isEmpty() || lost > 3) {
                return null;
            }
            options.add(ways);
        }
        long combinations = options.stream().mapToLong(List::size).reduce(1, (a, b) -> a * b);
        if (combinations > 100_000) {
            return null;
        }
        return search(options, 0, new StringBuilder(), id);
    }

    private static String search(List<List<String>> options, int i, StringBuilder prefix, String id) {
        if (i == options.size()) {
            return id(prefix.toString()).equals(id) ? prefix.toString() : null;
        }
        for (String way : options.get(i)) {
            int len = prefix.length();
            prefix.append(way);
            String found = search(options, i + 1, prefix, id);
            prefix.setLength(len);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** The text with {@code count} spaces added, each next to a space or at an end: where a paste merges spaces. */
    private static java.util.Set<String> spaced(String text, int count) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>(List.of(text));
        for (int k = 0; k < count; k++) {
            java.util.Set<String> next = new java.util.LinkedHashSet<>();
            for (String t : out) {
                for (int i = 0; i <= t.length(); i++) {
                    if (i == 0 || i == t.length() || t.charAt(i - 1) == ' ' || t.charAt(i) == ' ') {
                        next.add(t.substring(0, i) + " " + t.substring(i));
                    }
                }
            }
            out = next;
        }
        return out;
    }

    private static boolean wholeTriplets(String s) {
        if (s.length() % 3 != 0) {
            return false;
        }
        try {
            unbase45(s);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * The codes' texts in pasted text: each line that starts with the magic (a phone's QR reader gives one code's text;
     * several pasted one per line). Base45 has no line breaks, so a line is a whole code; a trailing line break or
     * carriage return a paste adds is dropped, a trailing space is data and stays.
     */
    static List<String> partLines(String text) {
        List<String> out = new ArrayList<>();
        for (String line : text.split("\\r?\\n")) {
            String l = line.stripLeading();
            if (PART.matcher(l).matches()) {
                out.add(l);
            }
        }
        return out;
    }

    static boolean isImage(String name) {
        return name.toLowerCase().matches(".*\\.(png|jpe?g|gif|bmp)$");
    }

    private static BufferedImage scaled(BufferedImage img, int max) {
        int big = Math.max(img.getWidth(), img.getHeight());
        if (big <= max) {
            return img;
        }
        double f = (double) max / big;
        int w = (int) (img.getWidth() * f);
        int h = (int) (img.getHeight() * f);
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        var g = out.createGraphics();
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(img, 0, 0, w, h, null);
        g.dispose();
        return out;
    }

    private static LuminanceSource luminance(BufferedImage img) {
        int[] px = img.getRGB(0, 0, img.getWidth(), img.getHeight(), null, 0, img.getWidth());
        return new RGBLuminanceSource(img.getWidth(), img.getHeight(), px);
    }

    private static String id(String data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().withUpperCase().formatHex(d, 0, 2);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] deflate(byte[] in) {
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION);
        d.setInput(in);
        d.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        while (!d.finished()) {
            out.write(buf, 0, d.deflate(buf));
        }
        d.end();
        return out.toByteArray();
    }

    static byte[] inflate(byte[] in) throws DataFormatException {
        Inflater i = new Inflater();
        i.setInput(in);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        while (!i.finished()) {
            int n = i.inflate(buf);
            if (n == 0 && (i.needsInput() || i.needsDictionary())) {
                throw new DataFormatException("the data ends early");
            }
            out.write(buf, 0, n);
        }
        i.end();
        return out.toByteArray();
    }

    /** RFC 9285: two bytes as three characters, a last single byte as two. */
    static String base45(byte[] in) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < in.length; i += 2) {
            int v = (in[i] & 0xFF) * 256 + (in[i + 1] & 0xFF);
            sb.append(B45.charAt(v % 45)).append(B45.charAt(v / 45 % 45)).append(B45.charAt(v / 2025));
        }
        if (in.length % 2 == 1) {
            int v = in[in.length - 1] & 0xFF;
            sb.append(B45.charAt(v % 45)).append(B45.charAt(v / 45));
        }
        return sb.toString();
    }

    static byte[] unbase45(String s) {
        if (s.length() % 3 == 1) {
            throw new IllegalArgumentException("Base45 of a length no encoding gives");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i += 3) {
            int a = digit(s.charAt(i));
            int b = digit(s.charAt(i + 1));
            if (i + 2 < s.length()) {
                int v = a + b * 45 + digit(s.charAt(i + 2)) * 2025;
                if (v > 0xFFFF) {
                    throw new IllegalArgumentException("Base45 out of range");
                }
                out.write(v >> 8);
                out.write(v & 0xFF);
            } else {
                int v = a + b * 45;
                if (v > 0xFF) {
                    throw new IllegalArgumentException("Base45 out of range");
                }
                out.write(v);
            }
        }
        return out.toByteArray();
    }

    private static int digit(char c) {
        int d = B45.indexOf(c);
        if (d < 0) {
            throw new IllegalArgumentException("not a Base45 character: '" + c + "'");
        }
        return d;
    }
}
