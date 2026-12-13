/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches.yandexvot;

import android.view.View;
import android.widget.ImageView;

import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.ResourceUtils;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.addon.AddOnApi;
import app.morphe.extension.youtube.patches.LegacyPlayerControlsPatch;
import app.morphe.extension.youtube.videoplayer.LegacyPlayerControlButton;
import app.morphe.extension.youtube.videoplayer.PlayerIcons;
import app.morphe.extension.youtube.videoplayer.PlayerOverlayButton;

/**
 * Player overlay and legacy control button for Yandex voice-over translation.
 */
final class YandexVotButton {

    private static final String ADDON_ID = "yandex_vot";
    private static final String ICON_NAME = "morphe_yandex_vot";

    @Nullable
    private static LegacyPlayerControlButton legacy;

    @Nullable
    private static WeakReference<ImageView> overlayButtonRef;

    private YandexVotButton() {}

    static void registerAddOn() {
        YandexVotManager.addStateChangeCallback(YandexVotButton::refreshVisualState);
        AddOnApi.addPlayerOverlayButtonsListener(YandexVotButton::initializeButton);
        AddOnApi.addLegacyPlayerControlsListener(YandexVotButton::initializeLegacyButton);
    }

    private static void initializeButton(View controlsView) {
        try {
            if (LegacyPlayerControlsPatch.RESTORE_OLD_PLAYER_BUTTONS
                    || !YandexVotSettings.YANDEX_VOT_ENABLED.get()) {
                return;
            }

            ImageView button = PlayerOverlayButton.addButton(
                    controlsView,
                    PlayerIcons.name(ICON_NAME),
                    view -> YandexVotManager.toggle(),
                    null
            );
            overlayButtonRef = button != null ? new WeakReference<>(button) : null;
            if (button != null) {
                button.setContentDescription(ResourceUtils.getString("morphe_yandex_vot_screen_title"));
                PlayerOverlayButton.setToggleAccessibilityDelegate(
                        button, () -> YandexVotManager.getState() != YandexVotManager.State.OFF);
            }
            refreshVisualState();
        } catch (Throwable ex) {
            Logger.printException(() -> "initializeButton failure", ex);
        }
    }

    private static void initializeLegacyButton(View controlsView) {
        try {
            if (!LegacyPlayerControlsPatch.RESTORE_OLD_PLAYER_BUTTONS) {
                return;
            }

            // Legacy buttons resolve the icon style internally (LegacyPlayerControlButton
            // uses PlayerIcons.id), so the raw base name is passed here.
            legacy = AddOnApi.createLegacyButton(
                    ADDON_ID,
                    controlsView,
                    ICON_NAME,
                    YandexVotSettings.YANDEX_VOT_ENABLED,
                    view -> YandexVotManager.toggle(),
                    null
            );
            refreshVisualState();
        } catch (Throwable ex) {
            Logger.printException(() -> "initializeLegacyButton failure", ex);
        }
    }

    private static void refreshVisualState() {
        try {
            Utils.verifyOnMainThread();
            final int alpha;
            switch (YandexVotManager.getState()) {
                case ACTIVE:
                    alpha = 255;
                    break;
                case LOADING:
                    alpha = 190;
                    break;
                case OFF:
                default:
                    alpha = 128;
                    break;
            }

            WeakReference<ImageView> ref = overlayButtonRef;
            ImageView overlay = ref != null ? ref.get() : null;
            if (overlay != null) {
                overlay.setImageAlpha(alpha);
            }
            LegacyPlayerControlButton leg = legacy;
            if (leg != null) {
                leg.setImageAlpha(alpha);
            }
        } catch (Throwable ex) {
            Logger.printException(() -> "refreshVisualState failure", ex);
        }
    }
}
