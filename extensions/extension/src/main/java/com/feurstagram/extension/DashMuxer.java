package com.feurstagram.extension;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Merges separate DASH video and audio MP4 tracks into a single interleaved MP4
 * file using only Android's built-in {@link MediaExtractor} and {@link MediaMuxer}.
 */
final class DashMuxer {

    private static final int INITIAL_BUFFER_SIZE = 256 * 1024;

    private DashMuxer() {}

    static void mux(File videoFile, File audioFile, File outputFile) throws IOException {
        MediaExtractor videoExtractor = new MediaExtractor();
        MediaExtractor audioExtractor = audioFile != null ? new MediaExtractor() : null;
        MediaMuxer muxer = null;
        boolean started = false;
        try {
            videoExtractor.setDataSource(videoFile.getAbsolutePath());
            int vSrcTrack = findTrack(videoExtractor, "video/");
            if (vSrcTrack < 0) throw new IOException("No video track in DASH stream");
            videoExtractor.selectTrack(vSrcTrack);
            MediaFormat vFormat = videoExtractor.getTrackFormat(vSrcTrack);

            int aSrcTrack = -1;
            MediaFormat aFormat = null;
            if (audioExtractor != null) {
                audioExtractor.setDataSource(audioFile.getAbsolutePath());
                aSrcTrack = findTrack(audioExtractor, "audio/");
                if (aSrcTrack >= 0) {
                    audioExtractor.selectTrack(aSrcTrack);
                    aFormat = audioExtractor.getTrackFormat(aSrcTrack);
                }
            }

            muxer = new MediaMuxer(outputFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (vFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                muxer.setOrientationHint(vFormat.getInteger(MediaFormat.KEY_ROTATION));
            }
            int vDstTrack = muxer.addTrack(vFormat);
            int aDstTrack = aFormat != null ? muxer.addTrack(aFormat) : -1;
            muxer.start();
            started = true;

            ByteBuffer buffer = ByteBuffer.allocate(INITIAL_BUFFER_SIZE);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long lastVideoPts = Long.MIN_VALUE;
            long lastAudioPts = Long.MIN_VALUE;

            while (true) {
                boolean hasVideo = videoExtractor.getSampleTrackIndex() >= 0;
                boolean hasAudio = aDstTrack >= 0 && audioExtractor != null
                        && audioExtractor.getSampleTrackIndex() >= 0;
                if (!hasVideo && !hasAudio) break;

                boolean pickVideo;
                if (hasVideo && hasAudio) {
                    pickVideo = videoExtractor.getSampleTime() <= audioExtractor.getSampleTime();
                } else {
                    pickVideo = hasVideo;
                }

                MediaExtractor src = pickVideo ? videoExtractor : audioExtractor;
                int dstTrack = pickVideo ? vDstTrack : aDstTrack;
                long sampleSize = src.getSampleSize();
                if (sampleSize > buffer.capacity()) {
                    buffer = ByteBuffer.allocate((int) Math.min(Integer.MAX_VALUE, Math.max(sampleSize, buffer.capacity() * 2L)));
                }
                buffer.clear();
                int read = src.readSampleData(buffer, 0);
                if (read < 0) {
                    src.advance();
                    continue;
                }
                long pts = Math.max(0L, src.getSampleTime());
                if (pickVideo) {
                    if (lastVideoPts != Long.MIN_VALUE && pts <= lastVideoPts) pts = lastVideoPts + 1L;
                    lastVideoPts = pts;
                } else {
                    if (lastAudioPts != Long.MIN_VALUE && pts <= lastAudioPts) pts = lastAudioPts + 1L;
                    lastAudioPts = pts;
                }
                info.offset = 0;
                info.size = read;
                info.presentationTimeUs = pts;
                info.flags = (src.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                muxer.writeSampleData(dstTrack, buffer, info);
                src.advance();
            }
        } finally {
            try { videoExtractor.release(); } catch (Throwable ignored) {}
            if (audioExtractor != null) {
                try { audioExtractor.release(); } catch (Throwable ignored) {}
            }
            if (muxer != null) {
                if (started) {
                    try { muxer.stop(); } catch (Throwable ignored) {}
                }
                try { muxer.release(); } catch (Throwable ignored) {}
            }
        }
    }

    private static int findTrack(MediaExtractor extractor, String mimePrefix) {
        int count = extractor.getTrackCount();
        for (int i = 0; i < count; i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(mimePrefix)) return i;
        }
        return -1;
    }
}
