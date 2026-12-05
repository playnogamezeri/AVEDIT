package com.avedit.studio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.util.Log;

import androidx.annotation.OptIn;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.transformer.AudioEncoderSettings;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.VideoEncoderSettings;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

@OptIn(markerClass = UnstableApi.class)
public final class ExportService extends Service {
    static final String START = "com.avedit.studio.START_EXPORT";
    static final String CANCEL = "com.avedit.studio.CANCEL_EXPORT";
    static final String COVER = "cover";
    static final String TRACKS = "tracks";
    private static final int NOTIFICATION_ID = 1;
    private static final String CHANNEL = "video_exports";

    record Status(boolean active, int progress, String message) {}
    static Status status = new Status(false, -1, "");
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ProgressHolder transformerProgress = new ProgressHolder();
    private final Runnable progressPoll = this::pollProgress;
    private ExportProgressMuxer stageProgress;
    private String stageMessage;
    private Transformer transformer;
    private PowerManager.WakeLock wakeLock;
    private volatile boolean cancelled;
    private boolean working;
    private boolean destroyed;
    private File exportDirectory;
    private File coverFile;
    private File videoFile;
    private File playlistFile;
    private long playlistDurationUs;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (CANCEL.equals(intent.getAction())) {
            if (status.active()) {
                cancelExport();
            } else {
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        if (status.active() && (working || transformer != null)) {
            return START_NOT_STICKY;
        }

        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Video exports",
                NotificationManager.IMPORTANCE_LOW));
        status = new Status(true, -1, "Preparing export…");
        int type = Build.VERSION.SDK_INT >= 35
                ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
        startForeground(NOTIFICATION_ID, notification(), type);
        wakeLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AVEDIT:VideoExport");
        wakeLock.acquire(6 * 60 * 60 * 1000L);

        String image = intent.getStringExtra(COVER);
        ArrayList<String> files = intent.getStringArrayListExtra(TRACKS);
        if (image == null || files == null || files.isEmpty()) {
            finish("Choose a cover and at least one audio track.");
            return START_NOT_STICKY;
        }
        List<Uri> tracks = new ArrayList<>(files.size());
        for (String file : files) {
            tracks.add(Uri.parse(file));
        }

        working = true;
        worker.execute(() -> prepareExport(Uri.parse(image), tracks));
        return START_NOT_STICKY;
    }

    private void prepareExport(Uri image, List<Uri> tracks) {
        String failure = "Couldn’t prepare storage for the export. Check available space.";
        try {
            File location = getNoBackupFilesDir();
            File[] stale = location.listFiles(file -> file.getName().startsWith("avedit-export-")
                    && System.currentTimeMillis() - file.lastModified() > 24 * 60 * 60 * 1000L);
            if (stale != null) {
                for (File directory : stale) {
                    deleteExportFiles(directory);
                }
            }
            exportDirectory = Files.createTempDirectory(location.toPath(), "avedit-export-").toFile();
            coverFile = new File(exportDirectory, "cover.png");
            videoFile = new File(exportDirectory, "video.mp4");
            playlistFile = new File(exportDirectory, "playlist.m4a");
            failure = "Couldn’t read the cover image. Choose it again and check available space.";
            VideoComposition.prepareCover(getContentResolver(), image, coverFile);

            byte[] buffer = new byte[256 * 1024];
            List<File> localTracks = new ArrayList<>(tracks.size());
            for (int index = 0; index < tracks.size() && !cancelled; index++) {
                int number = index + 1;
                main.post(() -> {
                    if (!destroyed && !cancelled) {
                        publishStatus(new Status(true, -1, "Preparing audio " + number + " of "
                                + tracks.size() + "…"));
                    }
                });
                failure = "Couldn’t read or copy track " + number
                        + ". Tap that track’s name and choose a local copy from Downloads or Music."
                        + " Check available space.";
                File localTrack = new File(exportDirectory, "track-" + number);
                copyTrack(tracks.get(index), localTrack, buffer);
                if (!cancelled) {
                    localTracks.add(localTrack);
                }
            }

            AudioJoinPlan plan = cancelled ? null : AudioJoinPlan.inspect(localTracks);
            main.post(() -> {
                if (destroyed) {
                    return;
                }
                working = false;
                if (cancelled) {
                    finish("Export cancelled.");
                } else {
                    joinAudio(plan, plan.canCopyAac());
                }
            });
        } catch (IOException | RuntimeException error) {
            String message = failure;
            main.post(() -> {
                if (!destroyed) {
                    working = false;
                    reportFailure(message, error);
                }
            });
        }
    }

    private void copyTrack(Uri source, File destination, byte[] buffer) throws IOException {
        try (InputStream input = getContentResolver().openInputStream(source)) {
            if (input == null) {
                throw new IOException("File provider did not open the track.");
            }
            try (OutputStream stream = new FileOutputStream(destination)) {
                int count;
                while (!cancelled && (count = input.read(buffer)) != -1) {
                    stream.write(buffer, 0, count);
                }
            }
        }
        if (!cancelled && destination.length() == 0) {
            throw new IOException("The track is empty.");
        }
    }

    private void joinAudio(AudioJoinPlan plan, boolean copyAudio) {
        ExportProgressMuxer muxer = new ExportProgressMuxer(plan.estimatedDurationUs(), false);
        String message = copyAudio ? "Joining matching AAC tracks…" : "Joining playlist audio…";
        try {
            DefaultEncoderFactory encoders = new DefaultEncoderFactory.Builder(this)
                    .setRequestedAudioEncoderSettings(new AudioEncoderSettings.Builder()
                            .setBitrate(192_000).build())
                    .build();
            transformer = new Transformer.Builder(this)
                    .setEncoderFactory(encoders)
                    .setMuxerFactory(muxer)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .addListener(new Transformer.Listener() {
                        @Override
                        public void onCompleted(Composition composition, ExportResult result) {
                            transformer = null;
                            inspectJoinedAudio(plan, copyAudio);
                        }

                        @Override
                        public void onError(Composition composition, ExportResult result,
                                            ExportException error) {
                            transformer = null;
                            if (copyAudio && !cancelled) {
                                retryAudioJoin(plan, error);
                            } else if (error.errorCode == ExportException.ERROR_CODE_MUXING_TIMEOUT) {
                                reportFailure("Audio joining stopped because the encoder stopped producing output.",
                                        error);
                            } else {
                                reportFailure("Couldn’t join the audio tracks (" + error.getErrorCodeName()
                                        + "). Check the selected files and available space.", error);
                            }
                        }
                    })
                    .build();
            transformer.start(VideoComposition.joinAudio(plan.tracks(), copyAudio),
                    playlistFile.getAbsolutePath());
            showProgress(muxer, message);
        } catch (RuntimeException error) {
            reportFailure("Couldn’t start joining the selected tracks.", error);
        }
    }

    private void retryAudioJoin(AudioJoinPlan plan, Exception error) {
        Log.w("AVEDIT", "AAC copy failed; retrying with audio encoding", error);
        joinAudio(plan, false);
    }

    private void inspectJoinedAudio(AudioJoinPlan plan, boolean copyAudio) {
        working = true;
        worker.execute(() -> {
            try {
                long durationUs = AudioDuration.readUs(playlistFile);
                if (copyAudio && Math.abs(durationUs - plan.estimatedDurationUs())
                        > 100_000L + 40_000L * plan.tracks().size()) {
                    throw new IOException("Copied tracks do not match the playlist duration.");
                }
                main.post(() -> {
                    if (destroyed) {
                        return;
                    }
                    working = false;
                    if (cancelled) {
                        finish("Export cancelled.");
                    } else {
                        playlistDurationUs = durationUs;
                        startEncoding();
                    }
                });
            } catch (IOException | RuntimeException error) {
                main.post(() -> {
                    if (!destroyed) {
                        working = false;
                        if (copyAudio && !cancelled) {
                            retryAudioJoin(plan, error);
                        } else {
                            reportFailure("Couldn’t read the joined audio duration.", error);
                        }
                    }
                });
            }
        });
    }

    private void startEncoding() {
        try {
            DefaultEncoderFactory encoders = new DefaultEncoderFactory.Builder(this)
                    .setRequestedVideoEncoderSettings(new VideoEncoderSettings.Builder()
                            .setBitrate(1_000_000).build())
                    .build();
            ExportProgressMuxer muxer = new ExportProgressMuxer(playlistDurationUs, true);
            transformer = new Transformer.Builder(this)
                    .setEncoderFactory(encoders)
                    .setMuxerFactory(muxer)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .addListener(new Transformer.Listener() {
                        @Override
                        public void onCompleted(Composition composition, ExportResult result) {
                            transformer = null;
                            if (cancelled) {
                                finish("Export cancelled.");
                            } else {
                                saveVideo();
                            }
                        }

                        @Override
                        public void onError(Composition composition, ExportResult result,
                                            ExportException error) {
                            transformer = null;
                            reportFailure("Couldn’t encode the video (" + error.getErrorCodeName()
                                    + "). Check the audio files and available space.", error);
                        }
                    })
                    .build();
            transformer.start(VideoComposition.create(coverFile, playlistFile, playlistDurationUs), videoFile.getAbsolutePath());
            showProgress(muxer, "Rendering MP4…");
        } catch (RuntimeException error) {
            reportFailure("Couldn’t start encoding. Check the selected files and free space.", error);
        }
    }

    private void showProgress(ExportProgressMuxer muxer, String message) {
        stageProgress = muxer;
        stageMessage = message;
        main.removeCallbacks(progressPoll);
        pollProgress();
    }

    private void pollProgress() {
        if (transformer == null) {
            return;
        }
        int percent = stageProgress.percent();
        if (percent < 0 && transformer.getProgress(transformerProgress)
                == Transformer.PROGRESS_STATE_AVAILABLE) {
            percent = Math.min(99, transformerProgress.progress);
        }
        publishStatus(new Status(true, percent, stageMessage));
        main.postDelayed(progressPoll, 1000);
    }

    private void saveVideo() {
        publishStatus(new Status(true, -1, "Saving to Movies/AVEDIT…"));
        working = true;
        worker.execute(() -> {
            try {
                verifyOutput();
            } catch (IOException | RuntimeException error) {
                main.post(() -> {
                    if (!destroyed) {
                        working = false;
                        reportFailure("The rendered file is missing part of its audio or video. "
                                + "Check the selected tracks and try again.", error);
                    }
                });
                return;
            }
            Uri output = null;
            boolean saved = false;
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Video.Media.DISPLAY_NAME,
                        "AVEDIT-" + System.currentTimeMillis() + ".mp4");
                values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/AVEDIT");
                values.put(MediaStore.Video.Media.IS_PENDING, 1);
                output = getContentResolver().insert(
                        MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
                if (output == null) {
                    throw new IOException("Could not create output video.");
                }
                try (FileInputStream input = new FileInputStream(videoFile);
                     OutputStream stream = getContentResolver().openOutputStream(output, "w")) {
                    if (stream == null) {
                        throw new IOException("Could not write output video.");
                    }
                    byte[] buffer = new byte[256 * 1024];
                    int count;
                    while (!cancelled && (count = input.read(buffer)) != -1) {
                        stream.write(buffer, 0, count);
                    }
                }
                if (!cancelled) {
                    values.clear();
                    values.put(MediaStore.Video.Media.IS_PENDING, 0);
                    if (getContentResolver().update(output, values, null, null) != 1) {
                        throw new IOException("Could not publish output video.");
                    }
                    saved = true;
                    getSharedPreferences("project", MODE_PRIVATE).edit()
                            .putString("last_video", output.toString()).apply();
                }
            } catch (IOException | RuntimeException error) {
                Log.e("AVEDIT", "Saving export failed", error);
            } finally {
                if (!saved && output != null) {
                    try {
                        getContentResolver().delete(output, null, null);
                    } catch (RuntimeException error) {
                        Log.w("AVEDIT", "Could not remove the incomplete video", error);
                    }
                }
                boolean completed = saved;
                main.post(() -> {
                    if (destroyed) {
                        return;
                    }
                    working = false;
                    if (completed) {
                        finish("Saved to Movies/AVEDIT · " + AudioDuration.format(playlistDurationUs));
                    } else if (cancelled) {
                        finish("Export cancelled.");
                    } else {
                        finish("Couldn’t save the MP4. Check available storage and try again.");
                    }
                });
            }
        });
    }

    private void verifyOutput() throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        boolean video = false;
        boolean audio = false;
        try {
            extractor.setDataSource(videoFile.getAbsolutePath());
            for (int index = 0; index < extractor.getTrackCount(); index++) {
                MediaFormat format = extractor.getTrackFormat(index);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (MimeTypes.VIDEO_H264.equals(mime) || MimeTypes.AUDIO_AAC.equals(mime)) {
                    long durationUs = format.getLong(MediaFormat.KEY_DURATION, 0);
                    if (durationUs > 0 && Math.abs(durationUs - playlistDurationUs) <= 100_000L) {
                        video |= MimeTypes.VIDEO_H264.equals(mime);
                        audio |= MimeTypes.AUDIO_AAC.equals(mime);
                    }
                }
            }
            if (!video || !audio) {
                throw new IOException("The output audio or video length does not match the joined playlist.");
            }
        } finally {
            extractor.release();
        }
    }

    private void cancelExport() {
        cancelled = true;
        if (working) {
            publishStatus(new Status(true, -1, "Cancelling export…"));
        } else {
            finish("Export cancelled.");
        }
    }

    @Override
    public void onTimeout(int startId, int foregroundServiceType) {
        cancelled = true;
        finish("Android stopped the export after the background processing time limit.");
    }

    private void reportFailure(String message, Exception error) {
        Log.e("AVEDIT", message, error);
        finish(cancelled ? "Export cancelled." : message);
    }

    private void finish(String message) {
        if (transformer != null) {
            transformer.cancel();
            transformer = null;
        }
        status = new Status(false, -1, message);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void publishStatus(Status next) {
        status = next;
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification());
    }

    private Notification notification() {
        int immutable = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), immutable);
        PendingIntent cancel = PendingIntent.getService(this, 1,
                new Intent(this, ExportService.class).setAction(CANCEL), immutable);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("AVEDIT export")
                .setContentText(status.message())
                .setProgress(100, Math.max(status.progress(), 0), status.progress() < 0)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Cancel", cancel).build())
                .build();
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        cancelled = true;
        main.removeCallbacksAndMessages(null);
        if (transformer != null) {
            transformer.cancel();
            transformer = null;
        }
        if (status.active()) {
            status = new Status(false, -1, "Export interrupted.");
        }
        worker.execute(() -> deleteExportFiles(exportDirectory));
        worker.shutdown();
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        super.onDestroy();
    }

    private static void deleteExportFiles(File directory) {
        if (directory == null) {
            return;
        }
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
        directory.delete();
    }
}
