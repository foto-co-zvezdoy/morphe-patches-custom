/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import static app.morphe.extension.shared.StringRef.str;

import android.content.Context;
import android.text.InputType;
import android.util.AttributeSet;
import android.widget.EditText;

import app.morphe.extension.shared.settings.preference.ResettableEditTextPreference;

/**
 * Resettable password-style EditTextPreference for the Yandex OAuth token.
 * The text is entered as a password, sanitized on save (a pasted redirect URL
 * keeps only its access_token value), and the summary warns that the token is
 * included in exported settings backups.
 */
@SuppressWarnings({"deprecation", "unused"})
public class YandexOAuthTokenPreference extends ResettableEditTextPreference {

    {
        YandexVotSettings.init();
        applyPasswordInputType(getEditText());
    }

    public YandexOAuthTokenPreference(Context context, AttributeSet attrs, int defStyleAttr, int defStyleRes) {
        super(context, attrs, defStyleAttr, defStyleRes);
    }

    public YandexOAuthTokenPreference(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public YandexOAuthTokenPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public YandexOAuthTokenPreference(Context context) {
        super(context);
    }

    @Override
    protected void onSetInitialValue(boolean restoreValue, Object defaultValue) {
        super.onSetInitialValue(restoreValue, defaultValue);
        updateSummary(getText());
    }

    @Override
    public void setText(String text) {
        String sanitized = YandexVotSettings.sanitizeOAuthToken(text);
        super.setText(sanitized);
        updateSummary(sanitized);
    }

    @Override
    public CharSequence getSummary() {
        String text = getText();
        if (text != null && !text.trim().isEmpty()) {
            return str("morphe_yandex_vot_oauth_token_summary_set");
        }
        return str("morphe_yandex_vot_oauth_token_summary");
    }

    private void updateSummary(String text) {
        if (text != null && !text.trim().isEmpty()) {
            setSummary(str("morphe_yandex_vot_oauth_token_summary_set"));
        } else {
            setSummary(str("morphe_yandex_vot_oauth_token_summary"));
        }
    }

    private static void applyPasswordInputType(EditText editText) {
        if (editText != null) {
            editText.setInputType(
                    InputType.TYPE_CLASS_TEXT
                            | InputType.TYPE_TEXT_VARIATION_PASSWORD
                            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            );
        }
    }
}
