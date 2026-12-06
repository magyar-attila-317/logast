package dev.logast.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** #384: a gap bundle as QR codes, read back from photos of them. */
class GapQrTest {
    @TempDir
    Path tmp;

    /** A code as a phone sees it: smaller, slightly turned, on a grey screen, JPEG. */
    static Path photo(Path code, Path out) throws IOException {
        BufferedImage img = ImageIO.read(code.toFile());
        int size = (int) (img.getWidth() * 1.6);
        BufferedImage p = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = p.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setColor(new Color(90, 90, 95));
        g.fillRect(0, 0, size, size);
        g.rotate(Math.toRadians(4), size / 2.0, size / 2.0);
        int w = (int) (img.getWidth() * 0.9);
        g.drawImage(img, (size - w) / 2, (size - w) / 2, w, w, null);
        g.dispose();
        ImageIO.write(p, "jpg", out.toFile());
        return out;
    }

    /**
     * Real phone photos of a screen showing the sample app's two codes (cropped to the codes). The first decodes only at
     * some smaller sizes (moiré, a slight turn), not at its own size: the decoder tries a ladder of sizes.
     */
    @Test
    void realPhonePhotosOfAScreenDecode() throws IOException, java.net.URISyntaxException {
        List<String> texts = new ArrayList<>();
        for (String name : List.of("phone-qr-01.jpg", "phone-qr-02.jpg")) {
            Path photo = Path.of(GapQrTest.class.getResource("/gap/" + name).toURI());
            List<String> found = GapQr.decode(photo);
            assertThat(found).as(name).hasSize(1);
            texts.addAll(found);
        }
        GapQr.Assembled a = GapQr.assemble(texts);
        assertThat(a.problem()).isNull();
        assertThat(dev.logast.gap.GapBundle.parse(a.bundle()).field("kind")).isEqualTo("kafka");
    }

    /** #384: a code a phone's camera read, pasted as text, joins the codes read from photos. */
    @Test
    void codesPastedAsTextJoinThePhotos() throws IOException {
        List<GapQr.Part> parts = GapQr.parts("x".repeat(100) + new Random(1).ints(3000, 'a', 'z' + 1)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append));
        assertThat(parts).hasSizeGreaterThan(1);
        List<String> texts = new ArrayList<>(GapQr.partLines("  " + parts.getFirst().text() + "\r\nsome chat text\n"));
        assertThat(texts).containsExactly(parts.getFirst().text());
        parts.stream().skip(1).forEach(p -> texts.add(p.text()));
        assertThat(GapQr.assemble(texts).problem()).isNull();
    }

    @Test
    void base45IsRfc9285() {
        assertThat(GapQr.base45("AB".getBytes(StandardCharsets.US_ASCII))).isEqualTo("BB8");
        assertThat(GapQr.base45("Hello!!".getBytes(StandardCharsets.US_ASCII))).isEqualTo("%69 VD92EX0");
        assertThat(GapQr.base45("base-45".getBytes(StandardCharsets.US_ASCII))).isEqualTo("UJCLQE7W581");
        assertThat(new String(GapQr.unbase45("QED8WEX0"), StandardCharsets.US_ASCII)).isEqualTo("ietf!");
    }

    @Test
    void aLargeBundleTravelsAsSeveralPhotosInAnyOrder() throws IOException {
        // text that compresses badly, so it needs several codes
        Random r = new Random(383);
        StringBuilder sb = new StringBuilder("# a bundle\n");
        while (sb.length() < 6000) {
            sb.append(Long.toString(r.nextLong(), 36)).append(r.nextInt(7) == 0 ? "\n" : " ");
        }
        String bundle = sb.toString();
        List<Path> codes = GapQr.write(bundle, Files.createDirectories(tmp.resolve("codes")));
        assertThat(codes).hasSizeGreaterThan(2);

        List<String> texts = new ArrayList<>();
        for (int i = codes.size() - 1; i >= 0; i--) {
            texts.addAll(GapQr.decode(photo(codes.get(i), tmp.resolve("photo-" + i + ".jpg"))));
        }
        texts.add(texts.getFirst());   // one photographed twice
        assertThat(GapQr.assemble(texts).bundle()).isEqualTo(bundle);

        GapQr.Assembled partial = GapQr.assemble(texts.subList(1, texts.size() - 1));
        assertThat(partial.bundle()).isNull();
        assertThat(partial.problem()).contains("missing: qr-" + String.format("%02d", codes.size()));
        assertThat(GapQr.assemble(List.of("something else")).problem()).contains("no logast QR code");
    }

    @Test
    void largerCodesMakeFewer() throws IOException {
        Random r = new Random(384);
        StringBuilder sb = new StringBuilder("# a bundle\n");
        while (sb.length() < 12000) {
            sb.append(Long.toString(r.nextLong(), 36)).append(r.nextInt(7) == 0 ? "\n" : " ");
        }
        String bundle = sb.toString();
        int small = GapQr.parts(bundle).size();
        List<Path> codes = GapQr.write(bundle, Files.createDirectories(tmp.resolve("large")), GapQr.MAX_PART_CHARS);
        assertThat(codes).hasSizeLessThan(small / 3 + 1);
        List<String> texts = new ArrayList<>();
        for (Path c : codes) {
            texts.addAll(GapQr.decode(c));
        }
        assertThat(GapQr.assemble(texts).bundle()).as("the largest codes (ECC L) decode").isEqualTo(bundle);
    }

    @Test
    void spacesAPasteMergedArePutBack() {
        Random r = new Random(385);
        StringBuilder sb = new StringBuilder("# a bundle\n");
        while (sb.length() < 30000) {
            sb.append(Long.toString(r.nextLong(), 36)).append(r.nextInt(7) == 0 ? "\n" : " ");
        }
        String bundle = sb.toString();
        List<GapQr.Part> parts = GapQr.parts(bundle);
        List<String> pasted = new ArrayList<>();
        int merged = 0;
        for (GapQr.Part p : parts) {
            String t = p.text();
            int at = t.indexOf("  ", 15);
            if (at > 0 && merged < 2) {
                t = t.substring(0, at) + t.substring(at + 1);   // what a chat does to two spaces
                merged++;
            }
            pasted.add(t);
        }
        assertThat(merged).as("the test data has double spaces to merge").isEqualTo(2);
        assertThat(GapQr.assemble(pasted).bundle()).isEqualTo(bundle);

        String large = null;   // a bundle whose every full code has a double space: each lost one, so the longest is short too
        for (int seed = 0; large == null && seed < 200; seed++) {
            Random rs = new Random(seed);
            StringBuilder b = new StringBuilder("# a bundle\n");
            while (b.length() < 12000) {
                b.append(Long.toString(rs.nextLong(), 36)).append(rs.nextInt(7) == 0 ? "\n" : " ");
            }
            List<GapQr.Part> ps = GapQr.parts(b.toString(), GapQr.MAX_PART_CHARS);
            if (ps.size() > 2 && ps.subList(0, ps.size() - 1).stream().allMatch(p -> p.data().contains("  "))) {
                large = b.toString();
            }
        }
        assertThat(large).isNotNull();
        List<String> everyOne = new ArrayList<>();
        for (GapQr.Part p : GapQr.parts(large, GapQr.MAX_PART_CHARS)) {
            String data = p.data();
            if (p.index() < p.count()) {
                int at = data.indexOf("  ");
                data = data.substring(0, at) + data.substring(at + 1);
            }
            everyOne.add("LG1 " + p.id() + " " + p.index() + "/" + p.count() + " " + data);
        }
        assertThat(GapQr.assemble(everyOne).bundle()).isEqualTo(large);

        List<String> changed = new ArrayList<>(parts.stream().map(GapQr.Part::text).toList());
        String first = changed.getFirst();
        changed.set(0, first.substring(0, 20) + (first.charAt(20) == 'A' ? 'B' : 'A') + first.substring(21));
        assertThat(GapQr.assemble(changed).problem()).contains("do not match");
    }
}
