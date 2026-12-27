package pl.fireacademy.infrastructure.storage;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** A small photo is stored as sent, so its metadata has to be removed separately. */
class ImageMetadataTest {

    private final ImageOptimizer optimizer = new ImageOptimizer();

    @Test
    void shouldStoreASmallPhotoWithoutItsGpsButWithItsOrientation() throws IOException {
        byte[] plain = jpeg();
        byte[] photo = withSegments(plain, exif(6), xmp());
        assertTrue(contains(photo, "GPSMARK") && contains(photo, "XMPMARK"), "the test photo carries the marks");

        byte[] stored = optimizer.optimize(new ByteArrayInputStream(photo), ".jpg").inputStream().readAllBytes();

        assertFalse(contains(stored, "GPSMARK"), "the GPS block was stored");
        assertFalse(contains(stored, "XMPMARK"), "the XMP block was stored");
        // The orientation segment, 36 bytes, right after the start marker: value 6 at offset 30.
        assertEquals(6, ByteBuffer.wrap(stored).getShort(2 + 28), "the photo would lie on its side");
        assertSamePixels(plain, stored);
    }

    @Test
    void shouldDropASecondImageAppendedToThePhoto() throws IOException {
        byte[] plain = jpeg();
        var both = new ByteArrayOutputStream();
        both.write(plain);
        both.write(withSegments(plain, exif(1)));

        byte[] stored = optimizer.optimize(new ByteArrayInputStream(both.toByteArray()), ".jpg")
            .inputStream().readAllBytes();

        assertFalse(contains(stored, "GPSMARK"));
        assertSamePixels(plain, stored);
    }

    @Test
    void shouldStoreASmallPngWithoutItsMetadataButWithItsOrientation() throws IOException {
        byte[] plain = png();
        byte[] photo = pngWith(plain, pngChunk("eXIf", tiff(6)), pngChunk("tEXt", ascii("Comment\0TEXTMARK")),
            pngChunk("iTXt", ascii("XML:com.adobe.xmp\0\0\0\0\0XMPMARK")));
        assertTrue(contains(photo, "GPSMARK") && contains(photo, "TEXTMARK") && contains(photo, "XMPMARK"));

        byte[] stored = optimizer.optimize(new ByteArrayInputStream(photo), ".png").inputStream().readAllBytes();

        assertFalse(contains(stored, "GPSMARK"), "the GPS block was stored");
        assertFalse(contains(stored, "TEXTMARK"), "the text note was stored");
        assertFalse(contains(stored, "XMPMARK"), "the XMP block was stored");
        assertTrue(contains(stored, "eXIf"), "the photo would lie on its side");
        assertSamePixels(plain, stored);
        assertArrayEquals(plain, ImageMetadata.strip(plain), "a clean file must not change");
    }

    @Test
    void shouldStoreAWebpWithoutItsMetadataButWithItsOrientation() throws IOException {
        byte[] flags = {0x2C, 0, 0, 0, 63, 0, 0, 47, 0, 0}; // ICC, EXIF and XMP announced
        byte[] picture = webpChunk("VP8 ", ascii("PIXELS!")); // odd length, so it is padded
        byte[] photo = webp(webpChunk("VP8X", flags), webpChunk("ICCP", ascii("COLOUR")), picture,
            webpChunk("EXIF", tiff(6)), webpChunk("XMP ", ascii("XMPMARK")));

        byte[] stored = optimizer.optimize(new ByteArrayInputStream(photo), ".webp").inputStream().readAllBytes();

        assertFalse(contains(stored, "GPSMARK"), "the GPS block was stored");
        assertFalse(contains(stored, "XMPMARK"), "the XMP block was stored");
        assertTrue(contains(stored, "PIXELS!") && contains(stored, "COLOUR"));
        byte[] announced = {0x28, 0, 0, 0, 63, 0, 0, 47, 0, 0}; // ICC and EXIF
        assertArrayEquals(webp(webpChunk("VP8X", announced), webpChunk("ICCP", ascii("COLOUR")), picture,
            webpChunk("EXIF", JpegMetadata.orientationOnly(6))), stored);
    }

    @Test
    void shouldAnnounceNoMetadataWhenNoneIsLeftInAWebp() throws IOException {
        byte[] picture = webpChunk("VP8 ", ascii("PIXELS"));
        byte[] photo = webp(webpChunk("VP8X", new byte[]{0x0C, 0, 0, 0, 63, 0, 0, 47, 0, 0}), picture,
            webpChunk("EXIF", tiff(1)), webpChunk("XMP ", ascii("XMPMARK")));

        assertArrayEquals(webp(webpChunk("VP8X", new byte[]{0, 0, 0, 0, 63, 0, 0, 47, 0, 0}), picture),
            ImageMetadata.strip(photo));
        assertArrayEquals(webp(picture), ImageMetadata.strip(webp(picture)), "a clean file must not change");
    }

    @Test
    void shouldLeaveADamagedPngOrWebpUntouched() throws IOException {
        byte[] png = java.util.Arrays.copyOf(png(), 60);
        assertArrayEquals(png, ImageMetadata.strip(png));
        byte[] webp = webp(webpChunk("VP8 ", ascii("PIXELS")));
        ByteBuffer.wrap(webp).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(16, Integer.MAX_VALUE);
        assertArrayEquals(webp, ImageMetadata.strip(webp));
        ByteBuffer.wrap(webp).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(4, -1);
        assertArrayEquals(webp, ImageMetadata.strip(webp));
    }

    @Test
    void shouldLeaveAnythingElseUntouched() {
        byte[] garbage = "not an image".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(garbage, JpegMetadata.strip(garbage));
        byte[] cutShort = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE1, 0x7F, 0x7F, 1};
        assertArrayEquals(cutShort, JpegMetadata.strip(cutShort));
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    /** The EXIF block of {@link #exif} without the JPEG segment around it. */
    private static byte[] tiff(int orientation) {
        byte[] segment = exif(orientation);
        return java.util.Arrays.copyOfRange(segment, 10, segment.length);
    }

    private static byte[] png() throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(ImageIO.read(new ByteArrayInputStream(jpeg())), "png", out);
        return out.toByteArray();
    }

    private static byte[] pngChunk(String type, byte[] data) {
        var crc = new java.util.zip.CRC32();
        crc.update(ascii(type));
        crc.update(data);
        return ByteBuffer.allocate(12 + data.length)
            .putInt(data.length).put(ascii(type)).put(data).putInt((int) crc.getValue()).array();
    }

    /** Puts the chunks right after the header chunk, which ends at byte 33. */
    private static byte[] pngWith(byte[] png, byte[]... chunks) throws IOException {
        var out = new ByteArrayOutputStream();
        out.write(png, 0, 33);
        for (byte[] chunk : chunks) {
            out.write(chunk);
        }
        out.write(png, 33, png.length - 33);
        return out.toByteArray();
    }

    private static byte[] webpChunk(String type, byte[] data) {
        return ByteBuffer.allocate(8 + data.length + (data.length & 1)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .put(ascii(type)).putInt(data.length).put(data).array();
    }

    private static byte[] webp(byte[]... chunks) throws IOException {
        var body = new ByteArrayOutputStream();
        body.write(ascii("WEBP"));
        for (byte[] chunk : chunks) {
            body.write(chunk);
        }
        return ByteBuffer.allocate(8 + body.size()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .put(ascii("RIFF")).putInt(body.size()).put(body.toByteArray()).array();
    }

    private static byte[] jpeg() throws IOException {
        var image = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        g.setColor(Color.ORANGE);
        g.fillRect(0, 0, 40, 30);
        g.dispose();
        var out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", out);
        return out.toByteArray();
    }

    private static byte[] withSegments(byte[] jpeg, byte[]... segments) throws IOException {
        var out = new ByteArrayOutputStream();
        out.write(jpeg, 0, 2);
        for (byte[] segment : segments) {
            out.write(segment);
        }
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }

    private static byte[] exif(int orientation) {
        byte[] gps = "GPSMARK".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer b = ByteBuffer.allocate(4 + 6 + 26 + gps.length);
        b.putShort((short) 0xFFE1).putShort((short) (b.capacity() - 2));
        b.put("Exif\0\0".getBytes(StandardCharsets.US_ASCII));
        b.put((byte) 'M').put((byte) 'M').putShort((short) 42).putInt(8).putShort((short) 1);
        b.putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) orientation).putShort((short) 0);
        b.putInt(0).put(gps);
        return b.array();
    }

    private static byte[] xmp() {
        byte[] body = "http://ns.adobe.com/xap/1.0/\0XMPMARK".getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(4 + body.length)
            .putShort((short) 0xFFE1).putShort((short) (2 + body.length)).put(body).array();
    }

    private static boolean contains(byte[] bytes, String text) {
        return new String(bytes, StandardCharsets.ISO_8859_1).contains(text);
    }

    private static void assertSamePixels(byte[] expected, byte[] actual) throws IOException {
        BufferedImage a = ImageIO.read(new ByteArrayInputStream(expected));
        BufferedImage b = ImageIO.read(new ByteArrayInputStream(actual));
        assertNotNull(b, "the stored photo no longer opens");
        for (int x = 0; x < a.getWidth(); x += 7) {
            for (int y = 0; y < a.getHeight(); y += 7) {
                assertEquals(a.getRGB(x, y), b.getRGB(x, y));
            }
        }
    }
}
