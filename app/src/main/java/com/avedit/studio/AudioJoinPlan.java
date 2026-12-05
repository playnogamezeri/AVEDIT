package com.avedit.studio;

import android.media.MediaFormat;
import android.net.Uri;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

record AudioJoinPlan(List<Uri> tracks, long estimatedDurationUs, boolean canCopyAac) {
    static AudioJoinPlan inspect(List<File> files) {
        List<Uri> tracks = new ArrayList<>(files.size());
        long totalUs = 0;
        boolean allDurationsKnown = true;
        boolean matchingAac = true;
        AacConfig reference = null;
        for (File file : files) {
            tracks.add(Uri.fromFile(file));
            try {
                MediaFormat format = AudioDuration.readFormat(file);
                long durationUs = format.getLong(MediaFormat.KEY_DURATION, 0);
                totalUs += durationUs;
                allDurationsKnown &= durationUs > 0;
                AacConfig config = AacConfig.read(format);
                if (reference == null) {
                    reference = config;
                }
                matchingAac &= config != null && config.equals(reference);
            } catch (IOException | RuntimeException error) {
                allDurationsKnown = false;
                matchingAac = false;
            }
        }
        return new AudioJoinPlan(List.copyOf(tracks), allDurationsKnown ? totalUs : 0,
                allDurationsKnown && matchingAac && !tracks.isEmpty());
    }

    private record AacConfig(int sampleRate, ByteBuffer initializationData) {
        static AacConfig read(MediaFormat format) {
            if (!MediaFormat.MIMETYPE_AUDIO_AAC.equals(format.getString(MediaFormat.KEY_MIME))
                    || format.getInteger(MediaFormat.KEY_CHANNEL_COUNT, 0) != 2
                    || format.getInteger(MediaFormat.KEY_ENCODER_DELAY, 0) != 0
                    || format.getInteger(MediaFormat.KEY_ENCODER_PADDING, 0) != 0) {
                return null;
            }
            int sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE, 0);
            ByteBuffer initialization = format.getByteBuffer("csd-0");
            if (sampleRate <= 0 || initialization == null || initialization.remaining() < 2) {
                return null;
            }
            return new AacConfig(sampleRate, initialization.asReadOnlyBuffer());
        }
    }
}
