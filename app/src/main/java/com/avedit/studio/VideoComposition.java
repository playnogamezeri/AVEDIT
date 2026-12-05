package com.avedit.studio;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Paint;
import android.net.Uri;

import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.audio.ChannelMixingAudioProcessor;
import androidx.media3.common.audio.ChannelMixingMatrix;
import androidx.media3.common.audio.SonicAudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.EditedMediaItemSequence;
import androidx.media3.transformer.Effects;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

@OptIn(markerClass = UnstableApi.class)
final class VideoComposition {
    static final int WIDTH = 1280;
    static final int HEIGHT = 720;

    static Bitmap decodeFit(ContentResolver resolver, Uri uri, int width, int height)
            throws IOException {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri),
                (decoder, info, source) -> {
                    int sourceWidth = info.getSize().getWidth();
                    int sourceHeight = info.getSize().getHeight();
                    double scale = Math.min(width / (double) sourceWidth,
                            height / (double) sourceHeight);
                    decoder.setTargetSize(Math.max(1, (int) Math.round(sourceWidth * scale)),
                            Math.max(1, (int) Math.round(sourceHeight * scale)));
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                });
    }

    static void prepareCover(ContentResolver resolver, Uri uri, File destination)
            throws IOException {
        Bitmap cover = decodeFit(resolver, uri, WIDTH, HEIGHT);
        try {
            Bitmap frame = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
            try (FileOutputStream stream = new FileOutputStream(destination)) {
                Canvas canvas = new Canvas(frame);
                canvas.drawColor(Color.BLACK);
                canvas.drawBitmap(cover, (WIDTH - cover.getWidth()) / 2f,
                        (HEIGHT - cover.getHeight()) / 2f, new Paint(Paint.FILTER_BITMAP_FLAG));
                if (!frame.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    throw new IOException("Could not prepare the cover image.");
                }
            } finally {
                frame.recycle();
            }
        } finally {
            cover.recycle();
        }
    }

    static Composition joinAudio(List<Uri> tracks, boolean copyAudio) {
        List<EditedMediaItem> music = new ArrayList<>();
        for (Uri track : tracks) {
            EditedMediaItem.Builder item = new EditedMediaItem.Builder(MediaItem.fromUri(track))
                    .setRemoveVideo(true);
            if (copyAudio) {
                music.add(item.build());
                continue;
            }
            SonicAudioProcessor sampleRate = new SonicAudioProcessor();
            sampleRate.setOutputSampleRateHz(48_000);
            ChannelMixingAudioProcessor channels = new ChannelMixingAudioProcessor();
            channels.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(1, 2));
            channels.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(2, 2));
            music.add(item
                    .setEffects(new Effects(List.of(sampleRate, channels), List.of()))
                    .build());
        }
        return new Composition.Builder(new EditedMediaItemSequence.Builder(music).build())
                .setTransmuxAudio(copyAudio)
                .build();
    }

    static Composition create(File cover, File playlist, long durationUs) {
        MediaItem stillImage = new MediaItem.Builder()
                .setUri(Uri.fromFile(cover))
                .setMimeType(MimeTypes.IMAGE_PNG)
                .setImageDurationMs((durationUs + 999) / 1000)
                .build();
        EditedMediaItem video = new EditedMediaItem.Builder(stillImage).setFrameRate(24).build();
        EditedMediaItem audio = new EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(playlist)))
                .build();
        return new Composition.Builder(new EditedMediaItemSequence.Builder(video).build(),
                new EditedMediaItemSequence.Builder(audio).build())
                .setTransmuxAudio(true)
                .build();
    }
}
