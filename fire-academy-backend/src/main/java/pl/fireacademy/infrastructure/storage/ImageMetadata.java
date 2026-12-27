package pl.fireacademy.infrastructure.storage;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.zip.CRC32;

/**
 * Removes private metadata (EXIF with the GPS position, XMP, text notes) from an image that is stored
 * as sent, without touching a pixel. The orientation stays, as in {@link JpegMetadata}.
 *
 * <p>Anything that is not a well-formed image comes back unchanged.
 */
final class ImageMetadata {

    private static final int PNG_SIGNATURE_BYTES = 8;
    private static final Set<String> PRIVATE_PNG_CHUNKS = Set.of("eXIf", "tEXt", "zTXt", "iTXt", "tIME");
    private static final int WEBP_HEADER_BYTES = 12;
    private static final int WEBP_EXIF_FLAG = 0x08;
    private static final int WEBP_XMP_FLAG = 0x04;

    private ImageMetadata() {
    }

    static byte[] strip(byte[] image) {
        ImageFormat format = ImageFormat.sniff(image);
        if (format == null) {
            return image;
        }
        return switch (format) {
            case JPEG -> JpegMetadata.strip(image);
            case PNG -> stripPng(image);
            case WEBP -> stripWebp(image);
        };
    }

    private static byte[] stripPng(byte[] png) {
        ByteBuffer in = ByteBuffer.wrap(png);
        var out = new ByteArrayOutputStream(png.length);
        out.write(png, 0, PNG_SIGNATURE_BYTES);
        int pos = PNG_SIGNATURE_BYTES;
        while (pos + 8 <= png.length) {
            int length = in.getInt(pos);
            String type = name(png, pos + 4);
            if (type.equals("IEND")) {
                writePngChunk(out, type, new byte[0]);
                return out.toByteArray();
            }
            long end = pos + 12L + length;
            if (length < 0 || end > png.length) {
                return png;
            }
            if (!PRIVATE_PNG_CHUNKS.contains(type)) {
                out.write(png, pos, length + 12);
            } else if (type.equals("eXIf")) {
                int orientation = JpegMetadata.orientation(png, pos + 8, pos + 8 + length);
                if (orientation > 1) {
                    writePngChunk(out, type, JpegMetadata.orientationOnly(orientation));
                }
            }
            pos = (int) end;
        }
        return png;
    }

    private static void writePngChunk(ByteArrayOutputStream out, String type, byte[] data) {
        byte[] name = type.getBytes(StandardCharsets.US_ASCII);
        var crc = new CRC32();
        crc.update(name);
        crc.update(data);
        byte[] chunk = ByteBuffer.allocate(12 + data.length)
            .putInt(data.length).put(name).put(data).putInt((int) crc.getValue()).array();
        out.write(chunk, 0, chunk.length);
    }

    private static byte[] stripWebp(byte[] webp) {
        ByteBuffer in = ByteBuffer.wrap(webp).order(ByteOrder.LITTLE_ENDIAN);
        long declared = 8 + Integer.toUnsignedLong(in.getInt(4));
        if (declared > webp.length) {
            return webp;
        }
        int end = (int) declared;
        var out = new ByteArrayOutputStream(webp.length);
        out.write(webp, 0, WEBP_HEADER_BYTES);
        int flags = -1; // where the feature flags of an extended file ended up in the output
        int orientation = 1;
        int pos = WEBP_HEADER_BYTES;
        while (pos < end) {
            if (pos + 8 > end) {
                return webp;
            }
            String type = name(webp, pos);
            long size = Integer.toUnsignedLong(in.getInt(pos + 4));
            if (pos + 8 + size > end) {
                return webp;
            }
            int data = pos + 8;
            int next = (int) Math.min(end, data + size + (size & 1)); // chunks are padded to an even size
            if (type.equals("EXIF")) {
                orientation = webpOrientation(webp, data, data + (int) size);
            } else if (!type.equals("XMP ")) {
                if (type.equals("VP8X") && size > 0) {
                    flags = out.size() + 8;
                }
                out.write(webp, pos, next - pos);
            }
            pos = next;
        }
        boolean keepOrientation = orientation > 1 && flags >= 0;
        if (keepOrientation) {
            byte[] exif = JpegMetadata.orientationOnly(orientation);
            byte[] chunk = ByteBuffer.allocate(8 + exif.length).order(ByteOrder.LITTLE_ENDIAN)
                .put("EXIF".getBytes(StandardCharsets.US_ASCII)).putInt(exif.length).put(exif).array();
            out.write(chunk, 0, chunk.length);
        }
        byte[] stripped = out.toByteArray();
        ByteBuffer.wrap(stripped).order(ByteOrder.LITTLE_ENDIAN).putInt(4, stripped.length - 8);
        if (flags >= 0) {
            int kept = stripped[flags] & ~(WEBP_EXIF_FLAG | WEBP_XMP_FLAG);
            stripped[flags] = (byte) (keepOrientation ? kept | WEBP_EXIF_FLAG : kept);
        }
        return stripped;
    }

    /** Some encoders put the JPEG prefix in front of the EXIF block. */
    private static int webpOrientation(byte[] webp, int from, int end) {
        int start = end - from >= 6 && name(webp, from).equals("Exif") ? from + 6 : from;
        return JpegMetadata.orientation(webp, start, end);
    }

    private static String name(byte[] bytes, int at) {
        return new String(bytes, at, 4, StandardCharsets.US_ASCII);
    }
}
