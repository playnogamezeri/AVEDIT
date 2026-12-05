package com.avedit.studio;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class MainActivity extends Activity {
    private static final int BACKGROUND = 0xff111319;
    private static final int PANEL = 0xff1c2029;
    private static final int TEXT = 0xfff3f5f8;
    private static final int MUTED = 0xffb5bdcc;
    private static final int ACCENT = 0xffcefa85;
    private static final int PICK_COVER = 1;
    private static final int PICK_TRACKS = 2;
    private static final int NOTIFY = 3;
    private static final int REPLACE_TRACK = 4;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService thumbnails = Executors.newSingleThreadExecutor();
    private final ExecutorService durationReader = Executors.newSingleThreadExecutor();
    private final List<Uri> tracks = new ArrayList<>();
    private final Map<Uri, String> trackNames = new HashMap<>();
    private final Map<Uri, Long> trackDurations = new HashMap<>();
    private Future<?> durationJob;
    private int durationRequest;
    private int replacingTrack = -1;
    private SharedPreferences project;
    private Uri cover;
    private ImageView preview;
    private TextView coverPlaceholder;
    private LinearLayout playlist;
    private TextView playlistLength;
    private TextView status;
    private ProgressBar progress;
    private Button export;
    private Button share;
    private Button coverPicker;
    private Button audioPicker;
    private boolean exportQueued;
    private Boolean lastActive;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        exportQueued = savedInstanceState != null && savedInstanceState.getBoolean("export_queued");
        if (savedInstanceState != null) {
            replacingTrack = savedInstanceState.getInt("replacing_track", -1);
        }
        project = getSharedPreferences("project", MODE_PRIVATE);
        restoreProject();
        buildScreen();
        refreshCover();
        renderPlaylist();
        refreshPlaylistLength();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("export_queued", exportQueued);
        state.putInt("replacing_track", replacingTrack);
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onStart() {
        super.onStart();
        handler.post(this::refreshExport);
    }

    @Override
    protected void onStop() {
        handler.removeCallbacksAndMessages(null);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        thumbnails.shutdownNow();
        durationReader.shutdownNow();
        super.onDestroy();
    }

    private void buildScreen() {
        LinearLayout root = column();
        root.setBackgroundColor(BACKGROUND);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets edge = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(edge.left, edge.top, edge.right, edge.bottom);
                return insets;
            });
        }

        LinearLayout screen = column();
        screen.setPadding(dp(20), dp(20), dp(20), dp(24));
        scroll.addView(screen);
        setContentView(root);

        TextView title = text("AVEDIT", 34, TEXT, true);
        screen.addView(title);
        screen.addView(text("YouTube music video maker", 16, MUTED, false));
        TextView spec = text("720p  ·  MP4", 15, ACCENT, true);
        add(screen, spec, 12);
        add(screen, text("Cover image", 20, TEXT, true), 24);

        FrameLayout image = new FrameLayout(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int width = MeasureSpec.getSize(widthSpec);
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(width * 9 / 16, MeasureSpec.EXACTLY));
            }
        };
        image.setBackground(shape(PANEL, 16));
        image.setClipToOutline(true);
        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setContentDescription("Cover image preview");
        image.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        coverPlaceholder = text("Add a still image for your video", 15, MUTED, false);
        coverPlaceholder.setGravity(Gravity.CENTER);
        image.addView(coverPlaceholder, new FrameLayout.LayoutParams(-1, -1));
        add(screen, image, 9);
        coverPicker = button("Choose cover", false, () -> pick(PICK_COVER, "image/*", false));
        add(screen, coverPicker, 8);

        add(screen, text("Track list", 20, TEXT, true), 22);
        add(screen, text("Tracks play once in order. Tap a track name to replace its file.",
                14, MUTED, false), 4);
        playlist = column();
        add(screen, playlist, 8);
        audioPicker = button("Add audio files", false, () -> pick(PICK_TRACKS, "audio/*", true));
        add(screen, audioPicker, 8);

        LinearLayout exportControls = column();
        exportControls.setBackgroundColor(PANEL);
        exportControls.setPadding(dp(20), dp(10), dp(20), dp(10));
        root.addView(exportControls, new LinearLayout.LayoutParams(-1, -2));
        playlistLength = text("", 14, TEXT, true);
        playlistLength.setGravity(Gravity.CENTER);
        add(exportControls, playlistLength, 0);
        export = button("Export video", true, this::exportPressed);
        add(exportControls, export, 6);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setVisibility(View.GONE);
        add(exportControls, progress, 6);
        status = text("", 14, MUTED, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setVisibility(View.GONE);
        add(exportControls, status, 4);
        share = button("Share latest MP4", false, this::shareVideo);
        add(exportControls, share, 6);
    }

    private void refreshCover() {
        Uri requested = cover;
        preview.setImageDrawable(null);
        coverPlaceholder.setVisibility(View.VISIBLE);
        coverPlaceholder.setText(requested == null ? "Add a still image for your video" : "Loading cover…");
        if (requested == null) {
            return;
        }
        thumbnails.execute(() -> {
            Bitmap bitmap = null;
            try {
                bitmap = VideoComposition.decodeFit(getContentResolver(), requested, 960, 540);
            } catch (IOException | RuntimeException ignored) {
                // A moved or deleted document can be replaced using the picker.
            }
            Bitmap decoded = bitmap;
            runOnUiThread(() -> {
                if (isDestroyed() || !requested.equals(cover)) {
                    if (decoded != null) {
                        decoded.recycle();
                    }
                } else if (decoded == null) {
                    coverPlaceholder.setText("Cover unavailable. Choose it again.");
                } else {
                    preview.setImageBitmap(decoded);
                    coverPlaceholder.setVisibility(View.GONE);
                }
            });
        });
    }

    private void renderPlaylist() {
        playlist.removeAllViews();
        if (tracks.isEmpty()) {
            playlist.addView(text("Choose MP3, M4A, or WAV files from your device.", 14, MUTED, false));
            return;
        }
        boolean editing = !ExportService.status.active();
        for (int index = 0; index < tracks.size(); index++) {
            int position = index;
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(4), dp(4), dp(4));
            row.setBackground(shape(PANEL, 10));
            Uri uri = tracks.get(index);
            String label = trackNames.computeIfAbsent(uri, this::displayName);
            TextView name = text((index + 1) + ". " + label, 14, TEXT, false);
            name.setPadding(0, 0, dp(5), 0);
            name.setMinHeight(dp(48));
            name.setGravity(Gravity.CENTER_VERTICAL);
            if (editing) {
                name.setContentDescription("Replace track " + (index + 1) + ", " + label);
                name.setOnClickListener(clicked -> {
                    replacingTrack = position;
                    pick(REPLACE_TRACK, "audio/*", false);
                });
            }
            row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            addTrackAction(row, "↑", "Move track " + (index + 1) + " up", editing && index > 0,
                    () -> moveTrack(position, position - 1));
            addTrackAction(row, "↓", "Move track " + (index + 1) + " down",
                    editing && index + 1 < tracks.size(), () -> moveTrack(position, position + 1));
            addTrackAction(row, "×", "Remove track " + (index + 1), editing, () -> {
                Uri removed = tracks.remove(position);
                trackNames.remove(removed);
                saveProject();
                releaseIfUnused(removed);
                renderPlaylist();
                refreshPlaylistLength();
            });
            add(playlist, row, index == 0 ? 0 : 5);
        }
    }

    private void refreshPlaylistLength() {
        int request = ++durationRequest;
        if (durationJob != null) {
            durationJob.cancel(true);
        }
        trackDurations.keySet().retainAll(tracks);
        List<Uri> unread = new ArrayList<>(tracks);
        unread.removeAll(trackDurations.keySet());
        if (unread.isEmpty()) {
            showPlaylistLength();
            return;
        }
        playlistLength.setText("Calculating playlist length…");
        durationJob = durationReader.submit(() -> {
            Map<Uri, Long> durations = new HashMap<>();
            for (Uri uri : unread) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                try {
                    durations.put(uri, AudioDuration.readUs(this, uri));
                } catch (IOException | RuntimeException error) {
                    durations.put(uri, -1L);
                }
            }
            runOnUiThread(() -> {
                if (!isDestroyed() && request == durationRequest) {
                    trackDurations.putAll(durations);
                    showPlaylistLength();
                }
            });
        });
    }

    private void showPlaylistLength() {
        long totalUs = 0;
        for (Uri uri : tracks) {
            long durationUs = trackDurations.get(uri);
            if (durationUs < 0) {
                playlistLength.setText("Playlist length will be calculated during export");
                return;
            }
            totalUs += durationUs;
        }
        playlistLength.setText(getString(R.string.playlist_length, AudioDuration.format(totalUs)));
    }

    private void addTrackAction(LinearLayout row, String label, String description, boolean enabled,
                                Runnable action) {
        Button control = button(label, false, action);
        control.setContentDescription(description);
        control.setTextSize(18);
        control.setPadding(0, 0, 0, 0);
        control.setEnabled(enabled);
        control.setAlpha(enabled ? 1 : 0.30f);
        row.addView(control, new LinearLayout.LayoutParams(dp(48), dp(48)));
    }

    private void moveTrack(int from, int to) {
        Collections.swap(tracks, from, to);
        saveProject();
        renderPlaylist();
    }

    private void pick(int request, String type, boolean multiple) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(type).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, request);
        } catch (RuntimeException error) {
            toast("No file picker is available.");
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null) {
            return;
        }
        if (request == PICK_COVER && keepAccess(data.getData())) {
            Uri oldCover = cover;
            cover = data.getData();
            saveProject();
            releaseIfUnused(oldCover);
            refreshCover();
        } else if (request == PICK_TRACKS) {
            ClipData selected = data.getClipData();
            if (selected != null) {
                for (int index = 0; index < selected.getItemCount(); index++) {
                    addTrack(selected.getItemAt(index).getUri());
                }
            } else {
                addTrack(data.getData());
            }
            saveProject();
            renderPlaylist();
            refreshPlaylistLength();
        } else if (request == REPLACE_TRACK && replacingTrack >= 0 && replacingTrack < tracks.size()) {
            Uri uri = data.getData();
            int position = replacingTrack;
            replacingTrack = -1;
            int existing = tracks.indexOf(uri);
            if (existing >= 0 && existing != position) {
                toast("That file is already in the track list.");
            } else if (keepAccess(uri)) {
                Uri previous = tracks.set(position, uri);
                trackDurations.remove(previous);
                trackNames.remove(previous);
                trackNames.put(uri, displayName(uri));
                saveProject();
                releaseIfUnused(previous);
                renderPlaylist();
                refreshPlaylistLength();
            }
        }
    }

    private void addTrack(Uri uri) {
        if (!tracks.contains(uri) && keepAccess(uri)) {
            tracks.add(uri);
            trackNames.put(uri, displayName(uri));
        }
    }

    private boolean keepAccess(Uri uri) {
        if (uri == null) {
            return false;
        }
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return true;
        } catch (SecurityException error) {
            toast("Choose a file that AVEDIT can keep access to.");
            return false;
        }
    }

    private void releaseIfUnused(Uri uri) {
        if (uri != null && !uri.equals(cover) && !tracks.contains(uri)) {
            try {
                getContentResolver().releasePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // The provider may already have removed this grant.
            }
        }
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                return cursor.getString(0);
            }
        } catch (RuntimeException ignored) {
            // Preserve the row so a missing track can be removed.
        }
        return "Audio file";
    }

    private void restoreProject() {
        String image = project.getString("cover", null);
        cover = image == null ? null : Uri.parse(image);
        try {
            JSONArray saved = new JSONArray(project.getString("tracks", "[]"));
            for (int index = 0; index < saved.length(); index++) {
                JSONObject track = saved.optJSONObject(index);
                if (track == null) {
                    tracks.add(Uri.parse(saved.getString(index)));
                } else {
                    Uri uri = Uri.parse(track.getString("uri"));
                    tracks.add(uri);
                    if (track.has("name")) {
                        trackNames.put(uri, track.getString("name"));
                    }
                }
            }
        } catch (JSONException error) {
            tracks.clear();
            trackNames.clear();
        }
    }

    private void saveProject() {
        JSONArray saved = new JSONArray();
        for (Uri track : tracks) {
            saved.put(new JSONObject(Map.of("uri", track.toString(),
                    "name", trackNames.computeIfAbsent(track, this::displayName))));
        }
        project.edit().putString("cover", cover == null ? null : cover.toString())
                .putString("tracks", saved.toString()).apply();
    }

    private void exportPressed() {
        if (ExportService.status.active()) {
            startService(new Intent(this, ExportService.class).setAction(ExportService.CANCEL));
            return;
        }
        if (cover == null || tracks.isEmpty() || exportQueued) {
            return;
        }
        exportQueued = true;
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !project.getBoolean("notification_asked", false)) {
            project.edit().putBoolean("notification_asked", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFY);
        } else {
            launchExport();
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == NOTIFY && exportQueued) {
            launchExport();
        }
    }

    private void launchExport() {
        ArrayList<String> files = new ArrayList<>(tracks.size());
        for (Uri track : tracks) {
            files.add(track.toString());
        }
        try {
            startForegroundService(new Intent(this, ExportService.class).setAction(ExportService.START)
                    .putExtra(ExportService.COVER, cover.toString())
                    .putStringArrayListExtra(ExportService.TRACKS, files));
        } catch (RuntimeException error) {
            toast("Couldn’t start the export. Try again.");
        } finally {
            exportQueued = false;
        }
    }

    private void refreshExport() {
        ExportService.Status current = ExportService.status;
        boolean active = current.active();
        if (lastActive == null || lastActive != active) {
            lastActive = active;
            renderPlaylist();
        }
        coverPicker.setEnabled(!active);
        audioPicker.setEnabled(!active);
        export.setEnabled(active || (cover != null && !tracks.isEmpty()));
        export.setAlpha(export.isEnabled() ? 1 : 0.45f);
        export.setText(active ? "Cancel export" : "Export video");
        progress.setVisibility(active ? View.VISIBLE : View.GONE);
        boolean unknown = current.progress() < 0;
        progress.setIndeterminate(unknown);
        if (!unknown) {
            progress.setProgress(current.progress());
        }
        String message = current.message();
        if (active && !unknown) {
            message += " " + current.progress() + "%";
        }
        if (!message.contentEquals(status.getText())) {
            status.setText(message);
        }
        status.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
        share.setVisibility(project.contains("last_video") && !active ? View.VISIBLE : View.GONE);
        handler.postDelayed(this::refreshExport, 500);
    }

    private void shareVideo() {
        String saved = project.getString("last_video", null);
        if (saved == null) {
            return;
        }
        Uri uri = Uri.parse(saved);
        try (android.content.res.AssetFileDescriptor file =
                     getContentResolver().openAssetFileDescriptor(uri, "r")) {
            if (file == null) {
                throw new IOException("Export file unavailable.");
            }
            Intent send = new Intent(Intent.ACTION_SEND).setType("video/mp4")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newUri(getContentResolver(), "AVEDIT video", uri));
            startActivity(Intent.createChooser(send, "Share video"));
        } catch (IOException | RuntimeException error) {
            toast("The latest export is unavailable in Movies/AVEDIT.");
        }
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private void add(LinearLayout parent, View child, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        parent.addView(child, params);
    }

    private TextView text(String label, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) {
            view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        }
        return view;
    }

    private Button button(String label, boolean primary, Runnable action) {
        Button view = new Button(this);
        view.setAllCaps(false);
        view.setText(label);
        view.setTextSize(15);
        view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        view.setTextColor(primary ? BACKGROUND : TEXT);
        view.setMinHeight(dp(48));
        view.setMinimumHeight(dp(48));
        view.setMinWidth(0);
        view.setMinimumWidth(0);
        view.setPadding(dp(12), dp(4), dp(12), dp(4));
        view.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(primary ? 0x28000000 : 0x35ffffff),
                shape(primary ? ACCENT : PANEL, 12), null));
        view.setOnClickListener(clicked -> action.run());
        return view;
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private int dp(int units) {
        return Math.round(units * getResources().getDisplayMetrics().density);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
