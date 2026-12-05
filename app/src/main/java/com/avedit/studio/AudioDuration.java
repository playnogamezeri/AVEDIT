package com.avedit.studio;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.File;
import java.io.IOException;
import java.util.Locale;

final class AudioDuration {
    private AudioDuration() {}

    static long readUs(Context context, Uri uri) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, uri, null);
            return positiveDurationUs(findAudioFormat(extractor));
        } finally {
            extractor.release();
        }
    }

    static long readUs(File file) throws IOException {
        return positiveDurationUs(readFormat(file));
    }

    static MediaFormat readFormat(File file) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            return findAudioFormat(extractor);
        } finally {
            extractor.release();
        }
    }

    private static MediaFormat findAudioFormat(MediaExtractor extractor) throws IOException {
        for (int index = 0; index < extractor.getTrackCount(); index++) {
            MediaFormat format = extractor.getTrackFormat(index);
            String type = format.getString(MediaFormat.KEY_MIME);
            if (type != null && type.startsWith("audio/")) {
                return format;
            }
        }
        throw new IOException("The file has no audio track.");
    }

    private static long positiveDurationUs(MediaFormat format) throws IOException {
        long durationUs = format.getLong(MediaFormat.KEY_DURATION, 0);
        if (durationUs > 0) {
            return durationUs;
        }
        throw new IOException("The audio duration could not be read.");
    }

    static String format(long durationUs) {
        long seconds = Math.round(durationUs / 1_000_000d);
        long minutes = seconds / 60;
        if (minutes >= 60) {
            return String.format(Locale.getDefault(), "%d:%02d:%02d", minutes / 60,
                    minutes % 60, seconds % 60);
        }
        return String.format(Locale.getDefault(), "%d:%02d", minutes, seconds % 60);
    }
}
