// SPDX-License-Identifier: GPL-3.0-or-later
package com.rekorder.app.audio;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Ultra-fast Peak + RMS waveform extractor for WAV (16/24/32f) and RAW (.pcm) recordings.
 * Uses direct FileChannel multi-window random-access sampling for large files (sub-50 ms even on
 * multi-gigabyte recordings) and hoisted byte-array loops for sequential streams.
 */
public final class WaveformAnalyzer {

    public static final class WaveformData {
        public final float[] peaks;
        public final float[] rms;
        public final WavWriter.AudioFileMeta meta;
        public final float maxPeak;

        public WaveformData(float[] peaks, float[] rms, WavWriter.AudioFileMeta meta, float maxPeak) {
            this.peaks = peaks;
            this.rms = rms;
            this.meta = meta;
            this.maxPeak = maxPeak;
        }
    }

    private WaveformAnalyzer() {}

    /**
     * Fastest entry point for Android URIs: uses seekable FileChannel random-access sampling
     * for large WAV/RAW files and falls back to streaming InputStream if non-seekable.
     */
    public static WaveformData analyzeUri(Context ctx, Uri uri, long totalFileSize, String fileName,
                                          int targetBins, ProgressListener progress) throws IOException {
        try (ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "r")) {
            if (pfd != null) {
                try (FileInputStream fis = new FileInputStream(pfd.getFileDescriptor())) {
                    FileChannel fc = fis.getChannel();
                    long sz = totalFileSize > 0 ? totalFileSize : fc.size();
                    return analyzeChannel(fc, sz, fileName, targetBins, progress);
                }
            }
        } catch (IOException ignored) {
            // Fall through to sequential stream fallback
        }
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("Cannot open audio stream");
            return analyze(in, totalFileSize, fileName, targetBins, progress);
        }
    }

    public static WaveformData analyzeChannel(FileChannel fc, long totalFileSize, String fileName,
                                              int targetBins, ProgressListener progress) throws IOException {
        long fileSize = totalFileSize > 0 ? totalFileSize : fc.size();
        int hdrLen = (int) Math.min(4096L, Math.max(0L, fileSize));
        byte[] hdrBytes = new byte[hdrLen];
        ByteBuffer hdrBuf = ByteBuffer.wrap(hdrBytes);
        readFullyAt(fc, hdrBuf, 0L);
        WavWriter.AudioFileMeta meta = WavWriter.parseMeta(
                new ByteArrayInputStream(hdrBytes, 0, hdrBuf.position()), fileSize, fileName);

        int bpf = meta.bytesPerFrame();
        long totalFrames = (bpf > 0) ? (meta.dataBytes / bpf) : 0L;
        int bins = Math.max(16, Math.min(targetBins, (int) Math.max(16L, Math.min(totalFrames, targetBins))));
        float[] peaks = new float[bins];
        float[] rms = new float[bins];
        if (totalFrames <= 0L || bpf <= 0) {
            if (progress != null) progress.onProgress(0L, 1L, 100);
            return new WaveformData(peaks, rms, meta, 0f);
        }

        // For short/medium files (<= ~3 MB), fast sequential scan reads every single sample in a few ms
        if (totalFrames <= (long) bins * 1536L) {
            fc.position(meta.dataOffset);
            return scanChannelSequential(fc, meta, totalFrames, bins, peaks, rms, progress);
        }

        // For large files, sample 4 evenly distributed 192-frame windows per bin directly via FileChannel
        final int windowsPerBin = 4;
        final int winFrames = 192;
        final int winBytes = winFrames * bpf;
        byte[] raw = new byte[winBytes];
        ByteBuffer bb = ByteBuffer.wrap(raw);
        int ch = meta.channels;
        int pcmFmt = meta.pcmFormat;
        float globalMaxPeak = 0f;
        long lastNotify = 0L;

        if (progress != null) progress.onProgress(0L, meta.dataBytes, 0);

        for (int b = 0; b < bins; b++) {
            long binStart = (b * totalFrames) / bins;
            long binEnd = ((b + 1L) * totalFrames) / bins;
            long binSpan = Math.max(1L, binEnd - binStart);

            float binPeak = 0f;
            double binSumSq = 0.0;
            long binSamples = 0L;

            for (int w = 0; w < windowsPerBin; w++) {
                long maxOffset = Math.max(0L, binSpan - winFrames);
                long frameOff = binStart + (maxOffset * w) / Math.max(1, windowsPerBin - 1);
                int wantFrames = (int) Math.min(winFrames, totalFrames - frameOff);
                if (wantFrames <= 0) continue;
                int wantBytes = wantFrames * bpf;
                bb.clear();
                bb.limit(wantBytes);
                int got = readFullyAt(fc, bb, meta.dataOffset + frameOff * bpf);
                int gotFrames = got / bpf;
                if (gotFrames <= 0) continue;

                AccumStats st = scanBlock(raw, 0, gotFrames, bpf, ch, pcmFmt, 1);
                if (st.peak > binPeak) binPeak = st.peak;
                binSumSq += st.sumSq;
                binSamples += st.samples;
            }

            peaks[b] = binPeak;
            rms[b] = binSamples > 0 ? (float) Math.sqrt(binSumSq / binSamples) : 0f;
            if (binPeak > globalMaxPeak) globalMaxPeak = binPeak;

            if (progress != null) {
                long now = System.currentTimeMillis();
                if (now - lastNotify >= 40L || b == bins - 1) {
                    lastNotify = now;
                    int pct = Math.min(99, ((b + 1) * 100) / bins);
                    progress.onProgress((long) (b + 1) * meta.dataBytes / bins, meta.dataBytes, pct);
                }
            }
        }
        if (progress != null) progress.onProgress(meta.dataBytes, meta.dataBytes, 100);
        return new WaveformData(peaks, rms, meta, globalMaxPeak);
    }

    private static WaveformData scanChannelSequential(FileChannel fc, WavWriter.AudioFileMeta meta,
                                                      long totalFrames, int bins,
                                                      float[] peaks, float[] rms,
                                                      ProgressListener progress) throws IOException {
        int bpf = meta.bytesPerFrame();
        int ch = meta.channels;
        int pcmFmt = meta.pcmFormat;
        int chunkFrames = Math.max(512, 262144 / bpf);
        byte[] raw = new byte[chunkFrames * bpf];
        ByteBuffer bb = ByteBuffer.wrap(raw);

        long framesRead = 0L;
        long lastNotify = 0L;
        int curBin = 0;
        long nextBoundary = ((curBin + 1L) * totalFrames) / bins;
        float binPeak = 0f;
        double binSumSq = 0.0;
        long binSamples = 0L;
        float globalMaxPeak = 0f;

        if (progress != null) progress.onProgress(0L, meta.dataBytes, 0);

        while (framesRead < totalFrames) {
            int toRead = (int) Math.min(raw.length, (totalFrames - framesRead) * bpf);
            toRead -= (toRead % bpf);
            if (toRead <= 0) break;
            bb.clear();
            bb.limit(toRead);
            int got = 0;
            while (got < toRead) {
                int n = fc.read(bb);
                if (n < 0) break;
                got += n;
            }
            int usableFrames = got / bpf;
            if (usableFrames <= 0) break;

            int f = 0;
            while (f < usableFrames) {
                long absFrame = framesRead + f;
                while (curBin < bins - 1 && absFrame >= nextBoundary) {
                    peaks[curBin] = binPeak;
                    rms[curBin] = binSamples > 0 ? (float) Math.sqrt(binSumSq / binSamples) : 0f;
                    if (binPeak > globalMaxPeak) globalMaxPeak = binPeak;
                    curBin++;
                    nextBoundary = ((curBin + 1L) * totalFrames) / bins;
                    binPeak = 0f;
                    binSumSq = 0.0;
                    binSamples = 0L;
                }
                int run = (curBin < bins - 1)
                        ? (int) Math.min(usableFrames - f, Math.max(1L, nextBoundary - absFrame))
                        : (usableFrames - f);
                AccumStats st = scanBlock(raw, f * bpf, run, bpf, ch, pcmFmt, 1);
                if (st.peak > binPeak) binPeak = st.peak;
                binSumSq += st.sumSq;
                binSamples += st.samples;
                f += run;
            }
            framesRead += usableFrames;

            if (progress != null) {
                long now = System.currentTimeMillis();
                if (now - lastNotify >= 60L || framesRead >= totalFrames) {
                    lastNotify = now;
                    int pct = (int) Math.min(99L, (framesRead * 100L) / totalFrames);
                    progress.onProgress(framesRead * bpf, meta.dataBytes, pct);
                }
            }
        }
        if (curBin < bins) {
            peaks[curBin] = binPeak;
            rms[curBin] = binSamples > 0 ? (float) Math.sqrt(binSumSq / binSamples) : 0f;
            if (binPeak > globalMaxPeak) globalMaxPeak = binPeak;
        }
        if (progress != null) progress.onProgress(meta.dataBytes, meta.dataBytes, 100);
        return new WaveformData(peaks, rms, meta, globalMaxPeak);
    }

    public static WaveformData analyze(InputStream in, long totalFileSize, String fileName, int targetBins)
            throws IOException {
        return analyze(in, totalFileSize, fileName, targetBins, null);
    }

    public static WaveformData analyze(InputStream in, long totalFileSize, String fileName,
                                       int targetBins, ProgressListener progress) throws IOException {
        WavWriter.AudioFileMeta meta = WavWriter.parseMeta(in, totalFileSize, fileName);
        int bpf = meta.bytesPerFrame();
        long totalFrames = (bpf > 0) ? (meta.dataBytes / bpf) : 0L;
        int bins = Math.max(16, Math.min(targetBins, (int) Math.max(16L, Math.min(totalFrames, targetBins))));

        float[] peaks = new float[bins];
        float[] rms = new float[bins];
        if (totalFrames <= 0 || bpf <= 0) {
            if (progress != null) progress.onProgress(0L, 1L, 100);
            return new WaveformData(peaks, rms, meta, 0f);
        }

        int ch = meta.channels;
        int pcmFmt = meta.pcmFormat;
        int chunkFrames = Math.max(512, 262144 / bpf); // 256 KB blocks
        byte[] raw = new byte[chunkFrames * bpf];

        // Adaptive frame stride for huge sequential streams (keeps ~2048 samples/bin -> 5-8x faster)
        long framesPerBin = Math.max(1L, totalFrames / bins);
        int stride = (framesPerBin > 4096L) ? (int) Math.min(32L, framesPerBin / 2048L) : 1;

        long framesRead = 0L;
        long lastNotify = 0L;
        int curBin = 0;
        long nextBoundary = ((curBin + 1L) * totalFrames) / bins;
        float binPeak = 0f;
        double binSumSq = 0.0;
        long binSamples = 0L;
        float globalMaxPeak = 0f;

        if (progress != null) progress.onProgress(0L, meta.dataBytes, 0);

        while (framesRead < totalFrames) {
            long remBytes = (totalFrames - framesRead) * bpf;
            int toRead = (int) Math.min(raw.length, remBytes);
            toRead -= (toRead % bpf);
            if (toRead <= 0) break;

            int got = readAtMost(in, raw, toRead);
            if (got <= 0) break;
            int usableFrames = got / bpf;

            int f = 0;
            while (f < usableFrames) {
                long absFrame = framesRead + f;
                while (curBin < bins - 1 && absFrame >= nextBoundary) {
                    peaks[curBin] = binPeak;
                    rms[curBin] = binSamples > 0 ? (float) Math.sqrt(binSumSq / binSamples) : 0f;
                    if (binPeak > globalMaxPeak) globalMaxPeak = binPeak;
                    curBin++;
                    nextBoundary = ((curBin + 1L) * totalFrames) / bins;
                    binPeak = 0f;
                    binSumSq = 0.0;
                    binSamples = 0L;
                }
                int run = (curBin < bins - 1)
                        ? (int) Math.min(usableFrames - f, Math.max(1L, nextBoundary - absFrame))
                        : (usableFrames - f);
                AccumStats st = scanBlock(raw, f * bpf, run, bpf, ch, pcmFmt, stride);
                if (st.peak > binPeak) binPeak = st.peak;
                binSumSq += st.sumSq;
                binSamples += st.samples;
                f += run;
            }
            framesRead += usableFrames;

            if (progress != null) {
                long now = System.currentTimeMillis();
                if (now - lastNotify >= 60L || framesRead >= totalFrames) {
                    lastNotify = now;
                    int pct = (int) Math.min(99L, (framesRead * 100L) / totalFrames);
                    progress.onProgress(framesRead * bpf, meta.dataBytes, pct);
                }
            }
        }

        if (curBin < bins) {
            peaks[curBin] = binPeak;
            rms[curBin] = binSamples > 0 ? (float) Math.sqrt(binSumSq / binSamples) : 0f;
            if (binPeak > globalMaxPeak) globalMaxPeak = binPeak;
        }
        if (progress != null) progress.onProgress(meta.dataBytes, meta.dataBytes, 100);

        return new WaveformData(peaks, rms, meta, globalMaxPeak);
    }

    private static final class AccumStats {
        final float peak;
        final double sumSq;
        final long samples;
        AccumStats(float peak, double sumSq, long samples) {
            this.peak = peak;
            this.sumSq = sumSq;
            this.samples = samples;
        }
    }

    /** Hoisted format-specialized inner loops operating directly on raw byte[] (zero ByteBuffer overhead). */
    private static AccumStats scanBlock(byte[] raw, int startOff, int frames, int bpf,
                                        int ch, int pcmFmt, int stride) {
        float peak = 0f;
        double sumSq = 0.0;
        long samples = 0L;
        int stepBytes = bpf * stride;
        int endOff = startOff + frames * bpf;

        switch (pcmFmt) {
            case PcmConverter.FMT_PCM_I16: {
                final float inv = 1.0f / 32768.0f;
                for (int off = startOff; off < endOff; off += stepBytes) {
                    for (int c = 0; c < ch; c++) {
                        int o = off + (c << 1);
                        int v = (raw[o] & 0xFF) | (raw[o + 1] << 8);
                        float s = v * inv;
                        float a = Math.abs(s);
                        if (a > peak) peak = a;
                        sumSq += (double) s * s;
                        samples++;
                    }
                }
                break;
            }
            case PcmConverter.FMT_PCM_I24_PACKED: {
                final float inv = 1.0f / 8388608.0f;
                for (int off = startOff; off < endOff; off += stepBytes) {
                    for (int c = 0; c < ch; c++) {
                        int o = off + c * 3;
                        int v = (raw[o] & 0xFF) | ((raw[o + 1] & 0xFF) << 8) | (raw[o + 2] << 16);
                        float s = v * inv;
                        float a = Math.abs(s);
                        if (a > peak) peak = a;
                        sumSq += (double) s * s;
                        samples++;
                    }
                }
                break;
            }
            case PcmConverter.FMT_PCM_FLOAT: {
                for (int off = startOff; off < endOff; off += stepBytes) {
                    for (int c = 0; c < ch; c++) {
                        int o = off + (c << 2);
                        int bits = (raw[o] & 0xFF)
                                | ((raw[o + 1] & 0xFF) << 8)
                                | ((raw[o + 2] & 0xFF) << 16)
                                | (raw[o + 3] << 24);
                        float s = Float.intBitsToFloat(bits);
                        if (!Float.isFinite(s)) s = 0f;
                        float a = Math.abs(s);
                        if (a > peak) peak = a;
                        sumSq += (double) s * s;
                        samples++;
                    }
                }
                break;
            }
            case PcmConverter.FMT_PCM_I32: {
                final double inv = 1.0 / 2147483648.0;
                for (int off = startOff; off < endOff; off += stepBytes) {
                    for (int c = 0; c < ch; c++) {
                        int o = off + (c << 2);
                        int v = (raw[o] & 0xFF)
                                | ((raw[o + 1] & 0xFF) << 8)
                                | ((raw[o + 2] & 0xFF) << 16)
                                | (raw[o + 3] << 24);
                        float s = (float) (v * inv);
                        float a = Math.abs(s);
                        if (a > peak) peak = a;
                        sumSq += (double) s * s;
                        samples++;
                    }
                }
                break;
            }
            default:
                break;
        }
        return new AccumStats(peak, sumSq, samples);
    }

    private static int readFullyAt(FileChannel fc, ByteBuffer dst, long position) throws IOException {
        int total = 0;
        while (dst.hasRemaining()) {
            int n = fc.read(dst, position + total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    private static int readAtMost(InputStream in, byte[] buf, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, total, len - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }
}
