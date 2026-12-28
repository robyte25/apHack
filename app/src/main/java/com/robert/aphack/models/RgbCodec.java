package com.robert.aphack;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.zip.CRC32;

public class RgbCodec {

    private static final String MAGIC = "APHACK_RGB2";
    private static final int DEFAULT_WIDTH = 2048;
    private static final int DEFAULT_HEIGHT = 2048;
    private static final int HEADER_ROWS = 4;

    public interface ProgressCallback {
        void onChunkEncoded(int current, int total, String fileName);
    }

    public static class EncodedChunk {
        public final int index;
        public final int total;
        public final String fileName;
        public final File pngFile;

        public EncodedChunk(int index, int total, String fileName, File pngFile) {
            this.index = index;
            this.total = total;
            this.fileName = fileName;
            this.pngFile = pngFile;
        }
    }

    public static class HeaderInfo {
        public final String originalName;
        public final long originalSize;
        public final long sourceDateMs;
        public final int totalChunks;
        public final long crc32;

        public HeaderInfo(String originalName, long originalSize, long sourceDateMs, int totalChunks, long crc32) {
            this.originalName = originalName;
            this.originalSize = originalSize;
            this.sourceDateMs = sourceDateMs;
            this.totalChunks = totalChunks;
            this.crc32 = crc32;
        }
    }

    public static String sanitizeNameWithUnderscoreExt(String originalName) {
        String safe = (originalName == null || originalName.isBlank()) ? "file.bin" : originalName.trim();
        int dot = safe.lastIndexOf('.');
        if (dot > 0 && dot < safe.length() - 1) {
            String base = safe.substring(0, dot).replaceAll("[^a-zA-Z0-9_-]", "_");
            String ext = safe.substring(dot + 1).replaceAll("[^a-zA-Z0-9]", "_");
            return base + "_" + ext;
        }
        return safe.replaceAll("[^a-zA-Z0-9_-]", "_");
    }

    public static String buildAlbumTag(String originalName) {
        return "apHack," + sanitizeNameWithUnderscoreExt(originalName);
    }

    public static List<EncodedChunk> encodeFileToRgbPngs(
            File inputFile,
            String originalName,
            long sourceDateMs,
            File workDir,
            ProgressCallback callback
    ) throws IOException {
        if (inputFile == null || !inputFile.isFile()) {
            throw new IOException("Quelldatei fehlt: " + inputFile);
        }
        if (!workDir.exists() && !workDir.mkdirs()) {
            throw new IOException("Arbeitsordner konnte nicht erstellt werden: " + workDir);
        }

        long fileSize = inputFile.length();
        long crcValue = computeFileCrc32(inputFile);
        long effectiveDate = sourceDateMs > 0L ? sourceDateMs : System.currentTimeMillis();

        int pixelsPerImage = DEFAULT_WIDTH * DEFAULT_HEIGHT;
        int headerPixels = DEFAULT_WIDTH * HEADER_ROWS;
        int firstImagePayloadPixels = Math.max(1, pixelsPerImage - headerPixels);
        long firstImagePayloadBytes = (long) firstImagePayloadPixels * 3L;
        long nextImagePayloadBytes = (long) pixelsPerImage * 3L;

        int totalChunks = 1;
        if (fileSize > firstImagePayloadBytes) {
            long remaining = fileSize - firstImagePayloadBytes;
            totalChunks += (int) ((remaining + nextImagePayloadBytes - 1L) / nextImagePayloadBytes);
        }

        String tagBase = buildAlbumTag(originalName);
        String headerPayload = MAGIC + "|" + originalName + "|" + fileSize + "|" + effectiveDate + "|" + totalChunks + "|" + crcValue;
        byte[] headerBytes = headerPayload.getBytes(StandardCharsets.UTF_8);

        List<EncodedChunk> chunks = new ArrayList<>(totalChunks);
        int[] pixels = new int[pixelsPerImage];
        byte[] tagBlock = new byte[headerPixels * 3];

        try (RandomAccessFile raf = new RandomAccessFile(inputFile, "r")) {
            long fileOffset = 0L;

            for (int chunkIndex = 1; chunkIndex <= totalChunks; chunkIndex++) {
                int p = 0;

                if (chunkIndex == 1) {
                    for (int i = 0; i < tagBlock.length; i++) {
                        tagBlock[i] = 0;
                    }
                    int lenByteCount = Math.min(headerBytes.length, tagBlock.length - 4);
                    tagBlock[0] = (byte) ((lenByteCount >>> 24) & 0xFF);
                    tagBlock[1] = (byte) ((lenByteCount >>> 16) & 0xFF);
                    tagBlock[2] = (byte) ((lenByteCount >>> 8) & 0xFF);
                    tagBlock[3] = (byte) (lenByteCount & 0xFF);
                    System.arraycopy(headerBytes, 0, tagBlock, 4, lenByteCount);

                    for (int i = 0; i < headerPixels; i++) {
                        int r = tagBlock[i * 3] & 0xFF;
                        int g = tagBlock[i * 3 + 1] & 0xFF;
                        int b = tagBlock[i * 3 + 2] & 0xFF;
                        pixels[p++] = Color.rgb(r, g, b);
                    }
                }

                int payloadPixels = pixels.length - p;
                int payloadBytesCap = payloadPixels * 3;
                byte[] chunkPayload = new byte[payloadBytesCap];

                int readTotal = 0;
                if (fileOffset < fileSize) {
                    raf.seek(fileOffset);
                    while (readTotal < payloadBytesCap) {
                        int n = raf.read(chunkPayload, readTotal, payloadBytesCap - readTotal);
                        if (n < 0) break;
                        readTotal += n;
                    }
                    fileOffset += readTotal;
                }

                for (int i = 0; i < payloadPixels; i++) {
                    int bIdx = i * 3;
                    int r = bIdx < readTotal ? (chunkPayload[bIdx] & 0xFF) : 0;
                    int g = (bIdx + 1) < readTotal ? (chunkPayload[bIdx + 1] & 0xFF) : 0;
                    int b = (bIdx + 2) < readTotal ? (chunkPayload[bIdx + 2] & 0xFF) : 0;
                    pixels[p++] = Color.rgb(r, g, b);
                }

                Bitmap bmp = Bitmap.createBitmap(DEFAULT_WIDTH, DEFAULT_HEIGHT, Bitmap.Config.ARGB_8888);
                try {
                    bmp.setPixels(pixels, 0, DEFAULT_WIDTH, 0, 0, DEFAULT_WIDTH, DEFAULT_HEIGHT);

                    String outName = tagBase + "," + chunkIndex + "," + totalChunks + ".png";
                    File outFile = new File(workDir, outName);
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                            throw new IOException("PNG-Komprimierung fehlgeschlagen für " + outName);
                        }
                    }

                    chunks.add(new EncodedChunk(chunkIndex, totalChunks, originalName, outFile));
                    if (callback != null) {
                        callback.onChunkEncoded(chunkIndex, totalChunks, outName);
                    }
                } finally {
                    bmp.recycle();
                }
            }
        }

        return chunks;
    }

    public static HeaderInfo parseHeaderFromFirstPng(File firstPng) throws IOException {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp = BitmapFactory.decodeFile(firstPng.getAbsolutePath(), opts);
        if (bmp == null) {
            throw new IOException("Konnte erstes PNG nicht dekodieren: " + firstPng);
        }
        try {
            int width = bmp.getWidth();
            int headerRows = Math.min(bmp.getHeight(), HEADER_ROWS);
            int headerPixels = headerRows * width;
            int[] pixels = new int[headerPixels];
            bmp.getPixels(pixels, 0, width, 0, 0, width, headerRows);

            byte[] tagBlock = new byte[headerPixels * 3];
            for (int i = 0; i < headerPixels; i++) {
                int c = pixels[i];
                tagBlock[i * 3] = (byte) Color.red(c);
                tagBlock[i * 3 + 1] = (byte) Color.green(c);
                tagBlock[i * 3 + 2] = (byte) Color.blue(c);
            }

            int len = ((tagBlock[0] & 0xFF) << 24)
                    | ((tagBlock[1] & 0xFF) << 16)
                    | ((tagBlock[2] & 0xFF) << 8)
                    | (tagBlock[3] & 0xFF);
            if (len <= 0 || len > tagBlock.length - 4) {
                throw new IOException("Ungültiger Header-Tag im ersten Bild");
            }

            String raw = new String(tagBlock, 4, len, StandardCharsets.UTF_8);
            String[] parts = raw.split("\\|", 6);
            if (parts.length < 6 || !MAGIC.equals(parts[0])) {
                throw new IOException("Unbekanntes Header-Format: " + raw);
            }

            String name = parts[1];
            long size = Long.parseLong(parts[2]);
            long dateMs = Long.parseLong(parts[3]);
            int totalChunks = Integer.parseInt(parts[4]);
            long crc = Long.parseLong(parts[5]);
            return new HeaderInfo(name, size, dateMs, totalChunks, crc);
        } finally {
            bmp.recycle();
        }
    }

    public static File decodeRgbPngsToFile(List<File> pngFiles, File outputDir) throws IOException {
        if (pngFiles == null || pngFiles.isEmpty()) {
            throw new IOException("Keine PNG-Dateien zum Dekodieren übergeben");
        }
        if (!outputDir.exists() && !outputDir.mkdirs()) {
            throw new IOException("Ausgabeordner konnte nicht erstellt werden: " + outputDir);
        }

        List<File> sorted = new ArrayList<>(pngFiles);
        sorted.sort(Comparator.comparingInt(RgbCodec::extractChunkIndex));

        HeaderInfo header = parseHeaderFromFirstPng(sorted.get(0));
        File outFile = new File(outputDir, header.originalName);
        long remaining = header.originalSize;

        CRC32 check = new CRC32();
        byte[] writeBuf = new byte[256 * 1024];
        int writePos = 0;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;

        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            for (int i = 0; i < sorted.size() && remaining > 0L; i++) {
                File f = sorted.get(i);
                Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
                if (bmp == null) {
                    throw new IOException("Konnte PNG nicht laden: " + f);
                }
                try {
                    int w = bmp.getWidth();
                    int h = bmp.getHeight();
                    int[] pixels = new int[w * h];
                    bmp.getPixels(pixels, 0, w, 0, 0, w, h);

                    int startPixel = (i == 0) ? (w * Math.min(h, HEADER_ROWS)) : 0;
                    for (int p = startPixel; p < pixels.length && remaining > 0L; p++) {
                        int c = pixels[p];
                        int[] rgb = {Color.red(c), Color.green(c), Color.blue(c)};
                        for (int ch = 0; ch < 3 && remaining > 0L; ch++) {
                            writeBuf[writePos++] = (byte) rgb[ch];
                            remaining--;
                            if (writePos == writeBuf.length) {
                                fos.write(writeBuf, 0, writePos);
                                check.update(writeBuf, 0, writePos);
                                writePos = 0;
                            }
                        }
                    }
                } finally {
                    bmp.recycle();
                }
            }
            if (writePos > 0) {
                fos.write(writeBuf, 0, writePos);
                check.update(writeBuf, 0, writePos);
            }
            fos.flush();
        }

        if (header.originalSize > 0L && check.getValue() != header.crc32) {
            throw new IOException("CRC32-Prüfung fehlgeschlagen (erwartet=" + header.crc32 + ", erhalten=" + check.getValue() + ")");
        }
        return outFile;
    }

    public static int extractChunkIndex(File f) {
        String name = f.getName();
        String noExt = name.endsWith(".png") ? name.substring(0, name.length() - 4) : name;
        String[] parts = noExt.split(",");
        if (parts.length >= 3) {
            try {
                return Integer.parseInt(parts[parts.length - 2]);
            } catch (NumberFormatException ignored) {
            }
        }
        return Integer.MAX_VALUE;
    }

    private static long computeFileCrc32(File file) throws IOException {
        CRC32 crc = new CRC32();
        byte[] buf = new byte[256 * 1024];
        try (FileInputStream fis = new FileInputStream(file)) {
            int n;
            while ((n = fis.read(buf)) != -1) {
                crc.update(buf, 0, n);
            }
        }
        return crc.getValue();
    }
}
