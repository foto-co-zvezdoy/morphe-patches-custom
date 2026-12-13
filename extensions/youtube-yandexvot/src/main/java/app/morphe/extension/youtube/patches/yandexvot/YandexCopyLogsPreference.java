/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static app.morphe.extension.shared.StringRef.str;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.PersistableBundle;
import android.preference.Preference;
import android.util.AttributeSet;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * Preference button that copies the accumulated {@link YandexVotLogger} ring buffer to the clipboard.
 * The clip is marked sensitive on Android 13+ so it stays out of clipboard previews.
 */
@SuppressWarnings({"deprecation", "unused"})
public class YandexCopyLogsPreference extends Preference {

    {
        setOnPreferenceClickListener(pref -> {
            String logs = YandexVotLogger.dump();
            if (logs.isEmpty()) {
                Utils.showToastShort(str("morphe_yandex_vot_logs_empty"));
                return true;
            }
            Context context = getContext();
            if (context == null) return true;
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                try {
                    cm.setPrimaryClip(sensitivePlainTextClip("Yandex VOT Logs", logs));
                    Utils.showToastShort(str("morphe_yandex_vot_logs_copied"));
                } catch (Throwable ex) {
                    Logger.printException(() -> "YandexCopyLogsPreference copy failure", ex);
                    Utils.showToastShort(str("morphe_yandex_vot_logs_copy_failed"));
                }
            }
            return true;
        });
    }

    public YandexCopyLogsPreference(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
    }

    public YandexCopyLogsPreference(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public YandexCopyLogsPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public YandexCopyLogsPreference(Context context) {
        super(context);
    }

    private static ClipData sensitivePlainTextClip(String label, String text) {
        ClipData clip = ClipData.newPlainText(label, text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ClipDescription description = new ClipDescription(
                    clip.getDescription().getLabel(),
                    new String[]{ClipDescription.MIMETYPE_TEXT_PLAIN}
            );
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            description.setExtras(extras);
            clip = new ClipData(description, clip.getItemAt(0));
        }
        return clip;
    }
}
