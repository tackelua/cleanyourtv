package com.gathin.tvhome;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Plays gentle offline ambient tracks from {@code <theme dir>/music/} while the standby screensaver
 * (ClockDream / ClockActivity) is visible. Respects AudioFocus, other active media apps, Quiet Hours
 * (e.g. 22:00-08:00), day/evening soft gain levels, and fades in smoothly without changing system TV volume.
 */
final class StandbyMusicPlayer {
    private static final String TAG = "TvHome.StandbyMusic";
    private static final int FADE_STEPS = 25;
    private static final long FADE_STEP_MS = 100L;

    private final Context appContext;
    private final Handler handler;
    private final Random random = new Random();

    private boolean enabled;
    private int dayVolume = 40;
    private int eveningVolume = 28;
    private int quietStartHour = 22;
    private int quietEndHour = 8;
    private final List<File> tracks = new ArrayList<>();
    private final List<File> queue = new ArrayList<>();
    private String lastPlayed = "";

    private MediaPlayer player;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean playing;
    private int fadeStep;
    private float targetGain;

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (change == AudioManager.AUDIOFOCUS_LOSS
                || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            stop();
        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            setPlayerGain(targetGain * 0.35f);
        } else if (change == AudioManager.AUDIOFOCUS_GAIN && playing) {
            setPlayerGain(targetGain);
        }
    };

    private final Runnable fadeInTick = new Runnable() {
        @Override
        public void run() {
            if (!playing || player == null) return;
            fadeStep++;
            float frac = Math.min(1f, (float) fadeStep / FADE_STEPS);
            setPlayerGain(targetGain * frac);
            if (fadeStep < FADE_STEPS) {
                handler.postDelayed(this, FADE_STEP_MS);
            }
        }
    };

    StandbyMusicPlayer(Context ctx, Handler handler) {
        this.appContext = ctx.getApplicationContext();
        this.handler = handler;
        loadConfig();
    }

    private void loadConfig() {
        File dir = Config.dir(appContext);
        if (dir == null) return;
        File cfgFile = new File(dir, Config.FILE_NAME);
        if (cfgFile.isFile() && cfgFile.length() > 0 && cfgFile.length() <= 65536) {
            try (FileInputStream in = new FileInputStream(cfgFile)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
                if (text.startsWith("\ufeff")) text = text.substring(1);
                JSONObject json = new JSONObject(text);
                enabled = json.optBoolean("standby_music", false);
                dayVolume = clamp(json.optInt("standby_music_volume", 40), 0, 100);
                eveningVolume = clamp(json.optInt("standby_music_evening_volume", 28), 0, 100);
                quietStartHour = clamp(json.optInt("standby_music_quiet_start_hour", 22), -1, 23);
                quietEndHour = clamp(json.optInt("standby_music_quiet_end_hour", 8), 0, 23);
            } catch (Exception e) {
                Log.w(TAG, "Could not parse standby music config: " + e.getMessage());
            }
        }
        File musicDir = new File(dir, ThemeFiles.MUSIC);
        File[] list = musicDir.listFiles((d, name) -> ThemeFiles.musicTrack(name));
        if (list != null && list.length > 0) {
            Arrays.sort(list, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            tracks.addAll(Arrays.asList(list));
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private boolean inQuietHours() {
        if (quietStartHour < 0) return false;
        int h = LocalTime.now().getHour();
        if (quietStartHour == quietEndHour) return false;
        if (quietStartHour > quietEndHour) {
            return h >= quietStartHour || h < quietEndHour;
        }
        return h >= quietStartHour && h < quietEndHour;
    }

    private float currentTargetGain() {
        int h = LocalTime.now().getHour();
        int pct = (h >= 19 || h < 7) ? eveningVolume : dayVolume;
        if (pct <= 0) return 0f;
        return (float) Math.pow(pct / 100.0, 1.45);
    }

    void start() {
        if (!enabled || tracks.isEmpty() || playing) return;
        if (inQuietHours()) {
            Log.i(TAG, "Quiet hours active; standby music muted.");
            return;
        }
        audioManager = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) return;
        if (audioManager.isMusicActive()) {
            Log.i(TAG, "Another app is playing audio; skipping standby music.");
            return;
        }
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(focusListener, handler)
                .build();
        int res = audioManager.requestAudioFocus(focusRequest);
        if (res != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.i(TAG, "Audio focus not granted; skipping standby music.");
            return;
        }
        playing = true;
        playNext(true);
    }

    void checkQuietHours() {
        if (!playing) return;
        if (inQuietHours()) {
            Log.i(TAG, "Entered quiet hours; stopping standby music.");
            stop();
        } else {
            float g = currentTargetGain();
            if (Math.abs(g - targetGain) > 0.01f) {
                targetGain = g;
                setPlayerGain(targetGain);
            }
        }
    }

    private File nextTrack() {
        if (tracks.isEmpty()) return null;
        if (queue.isEmpty()) {
            queue.addAll(tracks);
            Collections.shuffle(queue, random);
            if (queue.size() > 1 && queue.get(0).getName().equals(lastPlayed)) {
                Collections.swap(queue, 0, queue.size() - 1);
            }
        }
        File f = queue.remove(0);
        lastPlayed = f.getName();
        return f;
    }

    private void playNext(boolean fadeIn) {
        if (!playing) return;
        if (inQuietHours()) {
            stop();
            return;
        }
        releasePlayer();
        File track = nextTrack();
        if (track == null) {
            stop();
            return;
        }
        try {
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            mp.setDataSource(track.getAbsolutePath());
            targetGain = currentTargetGain();
            mp.setOnPreparedListener(p -> {
                if (!playing || p != player) {
                    try { p.release(); } catch (Exception ignored) {}
                    return;
                }
                if (fadeIn) {
                    fadeStep = 0;
                    setPlayerGain(0f);
                    p.start();
                    handler.removeCallbacks(fadeInTick);
                    handler.postDelayed(fadeInTick, FADE_STEP_MS);
                } else {
                    setPlayerGain(targetGain);
                    p.start();
                }
                Log.i(TAG, "Playing standby track: " + track.getName() + " gain=" + targetGain);
            });
            mp.setOnCompletionListener(p -> {
                if (playing) playNext(false);
            });
            mp.setOnErrorListener((p, what, extra) -> {
                Log.w(TAG, "Playback error on " + track.getName() + ": " + what + "/" + extra);
                if (playing && tracks.size() > 1) {
                    handler.postDelayed(() -> playNext(false), 1000L);
                } else {
                    stop();
                }
                return true;
            });
            player = mp;
            mp.prepareAsync();
        } catch (Exception e) {
            Log.w(TAG, "Could not start track " + track.getName() + ": " + e.getMessage());
            stop();
        }
    }

    private void setPlayerGain(float g) {
        if (player == null) return;
        try {
            float clamped = Math.max(0f, Math.min(1f, g));
            player.setVolume(clamped, clamped);
        } catch (IllegalStateException ignored) {}
    }

    private void releasePlayer() {
        handler.removeCallbacks(fadeInTick);
        if (player != null) {
            MediaPlayer mp = player;
            player = null;
            try {
                if (mp.isPlaying()) mp.stop();
            } catch (Exception ignored) {}
            try {
                mp.release();
            } catch (Exception ignored) {}
        }
    }

    void stop() {
        playing = false;
        releasePlayer();
        if (audioManager != null && focusRequest != null) {
            try {
                audioManager.abandonAudioFocusRequest(focusRequest);
            } catch (Exception ignored) {}
            focusRequest = null;
        }
    }
}
