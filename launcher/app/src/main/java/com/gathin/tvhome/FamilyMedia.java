package com.gathin.tvhome;

import android.content.ComponentName;
import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;

import java.util.List;

/** family: what the app in front says is playing, from its media session, for the companion page. */
final class FamilyMedia {
    static final class Now {
        final String title, sub;
        final Boolean playing;

        Now(String title, String sub, Boolean playing) {
            this.title = title;
            this.sub = sub;
            this.playing = playing;
        }
    }

    private FamilyMedia() {}

    /** The front app's session, or null when it has none or the listener isn't allowed (FamilyMediaListener). */
    static Now now(Context ctx, String front) {
        if (front == null) return null;
        MediaSessionManager m = ctx.getSystemService(MediaSessionManager.class);
        if (m == null) return null;
        List<MediaController> list;
        try {
            list = m.getActiveSessions(new ComponentName(ctx, FamilyMediaListener.class));
        } catch (SecurityException e) {
            return null;
        }
        for (MediaController c : list) {
            if (!front.equals(c.getPackageName())) continue;
            MediaMetadata md = c.getMetadata();
            String title = md == null ? null : first(md, MediaMetadata.METADATA_KEY_DISPLAY_TITLE,
                    MediaMetadata.METADATA_KEY_TITLE);
            String sub = md == null ? null : first(md, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
                    MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM);
            PlaybackState s = c.getPlaybackState();
            Boolean playing = s == null ? null : s.getState() == PlaybackState.STATE_PLAYING;
            if (title == null && playing == null) return null;
            return new Now(title, sub, playing);
        }
        return null;
    }

    private static String first(MediaMetadata md, String... keys) {
        for (String k : keys) {
            CharSequence v = md.getText(k);
            if (v != null && v.toString().trim().length() > 0) return v.toString().trim();
        }
        return null;
    }
}
