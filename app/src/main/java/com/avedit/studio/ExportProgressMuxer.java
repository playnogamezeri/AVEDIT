package com.avedit.studio;

import androidx.annotation.OptIn;
import androidx.media3.common.Format;
import androidx.media3.common.Metadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.muxer.BufferInfo;
import androidx.media3.muxer.Muxer;
import androidx.media3.muxer.MuxerException;
import androidx.media3.transformer.DefaultMuxer;
import androidx.media3.transformer.InAppMp4Muxer;

import com.google.common.collect.ImmutableList;

import java.nio.ByteBuffer;

@OptIn(markerClass = UnstableApi.class)
final class ExportProgressMuxer implements Muxer.Factory {
    private final Muxer.Factory factory;
    private final long durationUs;
    private final boolean includesVideo;
    private volatile long audioUs;
    private volatile long videoUs;

    ExportProgressMuxer(long durationUs, boolean includesVideo) {
        this.durationUs = durationUs;
        this.includesVideo = includesVideo;
        factory = includesVideo
                ? new InAppMp4Muxer.Factory().setVideoDurationUs(durationUs)
                : new DefaultMuxer.Factory();
    }

    int percent() {
        if (durationUs <= 0) {
            return -1;
        }
        long writtenUs = includesVideo ? Math.min(audioUs, videoUs) : audioUs;
        return (int) Math.min(99, 100.0 * writtenUs / durationUs);
    }

    @Override
    public Muxer create(String path) throws MuxerException {
        Muxer delegate = factory.create(path);
        return new Muxer() {
            private int audioTrack = -1;
            private int videoTrack = -1;

            @Override
            public int addTrack(Format format) throws MuxerException {
                int id = delegate.addTrack(format);
                if (MimeTypes.isAudio(format.sampleMimeType)) {
                    audioTrack = id;
                } else if (MimeTypes.isVideo(format.sampleMimeType)) {
                    videoTrack = id;
                }
                return id;
            }

            @Override
            public void writeSampleData(int trackId, ByteBuffer buffer, BufferInfo info)
                    throws MuxerException {
                delegate.writeSampleData(trackId, buffer, info);
                if (info.size > 0) {
                    if (trackId == audioTrack) {
                        audioUs = Math.max(audioUs, info.presentationTimeUs);
                    } else if (trackId == videoTrack) {
                        videoUs = Math.max(videoUs, info.presentationTimeUs);
                    }
                }
            }

            @Override
            public void addMetadataEntry(Metadata.Entry entry) {
                delegate.addMetadataEntry(entry);
            }

            @Override
            public void close() throws MuxerException {
                delegate.close();
            }
        };
    }

    @Override
    public ImmutableList<String> getSupportedSampleMimeTypes(int trackType) {
        return factory.getSupportedSampleMimeTypes(trackType);
    }

    @Override
    public boolean supportsWritingNegativeTimestampsInEditList() {
        return factory.supportsWritingNegativeTimestampsInEditList();
    }
}
