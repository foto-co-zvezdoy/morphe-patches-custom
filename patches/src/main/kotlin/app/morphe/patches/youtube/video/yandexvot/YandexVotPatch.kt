/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.youtube.video.yandexvot

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefByOrNull
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.patch.resourceXmlOrNull
import app.morphe.patches.youtube.shared.Constants
import app.morphe.util.ResourceGroup
import app.morphe.util.copyResources
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val ADDON_MANAGER_TYPE =
    "Lapp/morphe/extension/youtube/addon/AddOnManager;"

private const val YANDEX_VOT_ADDON_CLASS =
    "Lapp/morphe/extension/youtube/patches/yandexvot/YandexVotAddOn;"

private const val PLAYER_VOLUME_PATCH_CLASS =
    "Lapp/morphe/extension/youtube/patches/PlayerVolumePatch;"

// Setting preferences must use the full tags the host settings serialize: bare
// "SwitchPreference"/"ListPreference" tags inflate framework preferences that
// do not implement SettingPreference, so their values would never reach the
// YandexVotSettings setting objects.
private const val BOOLEAN_SETTING_PREFERENCE_TAG =
    "app.morphe.extension.shared.settings.preference.BooleanSettingPreference"

private const val CUSTOM_DIALOG_LIST_PREFERENCE_TAG =
    "app.morphe.extension.shared.settings.preference.CustomDialogListPreference"

// The prebuilt patches library does not expose the host settings/add-on constants
// to this stripped source set, so the shared file name and AddOnApi descriptor are
// repeated here as literals (same values as the host bundle declares).
private const val ADD_ON_PREFERENCES_FILE_PATH = "morphe_addon_prefs.xml"

private const val EXTENSION_ADD_ON_API_CLASS_DESCRIPTOR =
    "Lapp/morphe/extension/youtube/addon/AddOnApi;"

private val YANDEX_VOT_STRINGS_EN = mapOf(
    "morphe_yandex_vot_screen_title" to "Yandex VOT",
    "morphe_yandex_vot_screen_summary" to "Russian voice-over translation of videos via the Yandex cloud",
    "morphe_yandex_vot_cat_general" to "General",
    "morphe_yandex_vot_enabled_title" to "Enable translation button",
    "morphe_yandex_vot_enabled_summary" to "Show the Russian voice-over button in the player",
    "morphe_yandex_vot_auto_enable_title" to "Auto-translate on video open",
    "morphe_yandex_vot_auto_enable_summary" to "Automatically start Russian voice-over when any video is opened",
    "morphe_yandex_vot_cat_audio" to "Audio and ducking",
    "morphe_yandex_vot_duck_volume_title" to "Original volume during translation",
    "morphe_yandex_vot_duck_volume_summary" to
        "Current level: %s. With dynamic ducking, the original audio returns to 100% during long pauses in the dub (over about 0.9 sec).",
    "morphe_yandex_vot_cat_yandex" to "Yandex account (lively voices)",
    "morphe_yandex_vot_oauth_token_title" to "Yandex OAuth token",
    "morphe_yandex_vot_oauth_token_summary" to
        "Not set - standard voices are used. Warning: the token is stored in preferences and is included in exported settings backups - do not share backups containing it.",
    "morphe_yandex_vot_oauth_token_summary_set" to
        "Token is set. Warning: it is included in exported settings backups - do not share backups containing it.",
    "morphe_yandex_vot_get_token_title" to "Get a Yandex token",
    "morphe_yandex_vot_get_token_summary" to
        "Open the Yandex authorization page in the browser and copy access_token from the redirect URL",
    "morphe_yandex_vot_fallback_standard_title" to "Standard voice if lively is unavailable",
    "morphe_yandex_vot_fallback_standard_summary" to
        "Use the standard Yandex voice if a lively voice is unavailable for the video",
    "morphe_yandex_vot_cat_debug" to "Diagnostics",
    "morphe_yandex_vot_copy_logs_title" to "Copy logs",
    "morphe_yandex_vot_copy_logs_summary" to "Copy the work log to the clipboard",
    "morphe_yandex_vot_clear_logs_title" to "Clear logs",
    "morphe_yandex_vot_clear_logs_summary" to "Clear the accumulated debug log",
    "morphe_yandex_vot_logs_copied" to "Logs copied to the clipboard",
    "morphe_yandex_vot_logs_empty" to "The log is empty",
    "morphe_yandex_vot_logs_cleared" to "The log has been cleared",
    "morphe_yandex_vot_logs_copy_failed" to "Could not copy logs to the clipboard.",
    "morphe_yandex_vot_loading" to "Requesting translation from Yandex...",
    "morphe_yandex_vot_preparing" to "New video, preparing translation (wait 30-60 sec)...",
    "morphe_yandex_vot_ready" to "Translation is ready!",
    "morphe_yandex_vot_error" to "Yandex translation error: %s",
    "morphe_yandex_vot_error_timeout" to "Timed out waiting for Yandex translation. Please try again.",
    "morphe_yandex_vot_error_empty_url" to "Yandex returned an empty audio URL.",
    "morphe_yandex_vot_error_status" to "Yandex returned status: %s",
    "morphe_yandex_vot_error_network" to
        "Network error while contacting Yandex. Check your connection and try again.",
    "morphe_yandex_vot_error_server" to "Yandex server error (HTTP %s).",
    "morphe_yandex_vot_error_audio_request" to "Yandex requested audio without a translation ID.",
    "morphe_yandex_vot_error_incomplete_upload" to "Incomplete audio upload to Yandex (missing chunks).",
    "morphe_yandex_vot_error_playback" to "Playback error (%1\$s/%2\$s).",
    "morphe_yandex_vot_error_invalid_url" to "Yandex returned an invalid audio URL.",
    "morphe_yandex_vot_error_unsupported_live" to "Voice-over translation is not available for live streams.",
    "morphe_yandex_vot_error_unsupported_shorts" to "Voice-over translation is not available for Shorts.",
    "morphe_yandex_vot_error_unsupported_ad" to "Voice-over translation is not available during ads.",
    "morphe_yandex_vot_error_unsupported_cast" to "Voice-over translation is not available while casting.",
    "morphe_yandex_vot_error_unknown_duration" to "Video length is not available yet. Please try again.",
    "morphe_yandex_vot_error_too_long" to "This video is too long for Yandex voice-over translation.",
    "morphe_yandex_vot_fallback_notice" to "Lively voice is unavailable for this video. Using the standard voice.",
    "morphe_yandex_vot_lively_unavailable" to "Lively voice is unavailable for this video",
    "morphe_yandex_vot_no_video" to "No active video to translate",
    "morphe_yandex_vot_step_download" to "1/4 Downloading audio...",
    "morphe_yandex_vot_step_transcode" to "2/4 Preparing audio...",
    "morphe_yandex_vot_step_upload" to "3/4 Uploading to Yandex (%1\$s/%2\$s)...",
    "morphe_yandex_vot_step_dubbing" to "4/4 Yandex is voicing...",
)

private val YANDEX_VOT_STRINGS_RU = mapOf(
    "morphe_yandex_vot_screen_title" to "Yandex VOT",
    "morphe_yandex_vot_screen_summary" to "Русская голосовая озвучка видео через облако Яндекса",
    "morphe_yandex_vot_cat_general" to "Основные",
    "morphe_yandex_vot_enabled_title" to "Включить кнопку перевода",
    "morphe_yandex_vot_enabled_summary" to "Показывать кнопку включения русской озвучки в плеере",
    "morphe_yandex_vot_auto_enable_title" to "Автоперевод при открытии видео",
    "morphe_yandex_vot_auto_enable_summary" to "Автоматически запускать русскую озвучку при открытии любого видео",
    "morphe_yandex_vot_cat_audio" to "Звук и приглушение",
    "morphe_yandex_vot_duck_volume_title" to "Громкость оригинала при переводе",
    "morphe_yandex_vot_duck_volume_summary" to
        "Текущий уровень: %s. При динамическом приглушении в длинных паузах дубляжа (больше примерно 0,9 сек) оригинал возвращается на 100%.",
    "morphe_yandex_vot_cat_yandex" to "Аккаунт Яндекса (Живые голоса)",
    "morphe_yandex_vot_oauth_token_title" to "OAuth-токен Яндекса",
    "morphe_yandex_vot_oauth_token_summary" to
        "Не задан — используются стандартные голоса. Внимание: токен хранится в настройках и попадает в экспортируемые резервные копии настроек — не делитесь такими копиями.",
    "morphe_yandex_vot_oauth_token_summary_set" to
        "Токен установлен. Внимание: он попадает в экспортируемые резервные копии настроек — не делитесь такими копиями.",
    "morphe_yandex_vot_get_token_title" to "Получить токен Яндекса",
    "morphe_yandex_vot_get_token_summary" to
        "Открыть страницу авторизации Яндекса в браузере и скопировать access_token из ссылки",
    "morphe_yandex_vot_fallback_standard_title" to "Стандартный голос, если живой недоступен",
    "morphe_yandex_vot_fallback_standard_summary" to
        "Использовать обычный голос Яндекса, если живой голос недоступен для видео",
    "morphe_yandex_vot_cat_debug" to "Диагностика",
    "morphe_yandex_vot_copy_logs_title" to "Скопировать логи",
    "morphe_yandex_vot_copy_logs_summary" to "Скопировать журнал работы в буфер обмена",
    "morphe_yandex_vot_clear_logs_title" to "Очистить логи",
    "morphe_yandex_vot_clear_logs_summary" to "Очистить накопленный журнал отладки",
    "morphe_yandex_vot_logs_copied" to "Логи скопированы в буфер обмена",
    "morphe_yandex_vot_logs_empty" to "Журнал логов пуст",
    "morphe_yandex_vot_logs_cleared" to "Журнал логов очищен",
    "morphe_yandex_vot_logs_copy_failed" to "Не удалось скопировать логи в буфер обмена.",
    "morphe_yandex_vot_loading" to "Запрос перевода у Яндекса…",
    "morphe_yandex_vot_preparing" to "Видео новое, готовим перевод (подождите 30–60 сек)…",
    "morphe_yandex_vot_ready" to "Перевод готов!",
    "morphe_yandex_vot_error" to "Ошибка перевода Яндекса: %s",
    "morphe_yandex_vot_error_timeout" to "Превышено время ожидания перевода Яндекса. Попробуйте ещё раз.",
    "morphe_yandex_vot_error_empty_url" to "Яндекс вернул пустой URL аудио.",
    "morphe_yandex_vot_error_status" to "Яндекс вернул статус: %s",
    "morphe_yandex_vot_error_network" to
        "Ошибка сети при обращении к Яндексу. Проверьте подключение и попробуйте ещё раз.",
    "morphe_yandex_vot_error_server" to "Ошибка сервера Яндекса (HTTP %s).",
    "morphe_yandex_vot_error_audio_request" to "Яндекс запросил аудио без идентификатора перевода.",
    "morphe_yandex_vot_error_incomplete_upload" to "Неполная загрузка аудио в Яндекс (пропущены чанки).",
    "morphe_yandex_vot_error_playback" to "Ошибка воспроизведения (%1\$s/%2\$s).",
    "morphe_yandex_vot_error_invalid_url" to "Яндекс вернул некорректный URL аудио.",
    "morphe_yandex_vot_error_unsupported_live" to "Озвучка недоступна для прямых эфиров.",
    "morphe_yandex_vot_error_unsupported_shorts" to "Озвучка недоступна для Shorts.",
    "morphe_yandex_vot_error_unsupported_ad" to "Озвучка недоступна во время рекламы.",
    "morphe_yandex_vot_error_unsupported_cast" to "Озвучка недоступна во время трансляции на другое устройство.",
    "morphe_yandex_vot_error_unknown_duration" to "Длительность видео ещё не известна. Попробуйте ещё раз.",
    "morphe_yandex_vot_error_too_long" to "Это видео слишком длинное для озвучки Яндекса.",
    "morphe_yandex_vot_fallback_notice" to "Живой голос недоступен для этого видео. Используется стандартный голос.",
    "morphe_yandex_vot_lively_unavailable" to "Живой голос недоступен для этого видео",
    "morphe_yandex_vot_no_video" to "Нет активного видео для перевода",
    "morphe_yandex_vot_step_download" to "1/4 Скачиваем звук…",
    "morphe_yandex_vot_step_transcode" to "2/4 Готовим аудио…",
    "morphe_yandex_vot_step_upload" to "3/4 Отправляем в Яндекс (%1\$s/%2\$s)…",
    "morphe_yandex_vot_step_dubbing" to "4/4 Яндекс озвучивает…",
)

@Suppress("unused")
val yandexVotPatch = patch(
    name = "Перевод видео от Яндекса (VOT)",
    description = "Добавляет кнопку в плеер для русской голосовой озвучки видео через облако Яндекса (требует официальные патчи Morphe).",
) {
    extendWith("extensions/youtube-yandexvot.mpe")

    compatibleWith(Constants.COMPATIBILITY_YOUTUBE)

    execute {
        copyResources(
            "yandexvotbutton",
            ResourceGroup(
                "drawable",
                "morphe_yandex_vot.xml",
                "morphe_yandex_vot_bold.xml"
            )
        )

        addStrings("res/values/strings.xml", YANDEX_VOT_STRINGS_EN)
        addStrings("res/values-ru/strings.xml", YANDEX_VOT_STRINGS_RU)

        addDuckVolumeArrays(
            "res/values/arrays.xml",
            listOf("0% (full mute)", "5%", "10%", "15%", "20%")
        )
        addDuckVolumeArrays(
            "res/values-ru/arrays.xml",
            listOf("0% (полный мут)", "5%", "10%", "15%", "20%")
        )

        registerAddOn()

        // Declared in execute, i.e. before any finalize merges add-on preferences
        // (SettingsPatch.mergeAddOnPreferences runs in its finalize).
        addAddOnPreferences()
    }

    finalize {
        validateAddOnApi()
        validatePlayerVolumeHook()
        validateExtensionClasses()
    }
}

private fun registerAddOn() {
    val addOnManager = mutableClassDefByOrNull(ADDON_MANAGER_TYPE)
        ?: throw PatchException(
            "AddOnManager not found in dex. Please enable official Morphe patches alongside Yandex VOT patches."
        )

    val registerMethod = addOnManager.methods.firstOrNull { method ->
        method.name == "registerAddOns" &&
            method.parameterTypes.isEmpty() &&
            method.returnType == "V"
    } ?: throw PatchException("AddOnManager.registerAddOns()V not found in dex")

    registerMethod.addInstruction(
        0,
        "invoke-static {}, $YANDEX_VOT_ADDON_CLASS->register()V"
    )
}

/**
 * Declares the Yandex VOT preferences in the shared add-on declaration file.
 * Creates the file if no add-on created it yet, otherwise appends a new screen.
 * No icon/layout is declared: the settings patch copies one node into every
 * preference file variant, so icons are not supported.
 */
private fun addAddOnPreferences() {
    ensureResourceXmlFile(
        ADD_ON_PREFERENCES_FILE_PATH,
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<morphe-add-on-preferences></morphe-add-on-preferences>\n"
    )

    val declarations = resourceXmlOrNull(ADD_ON_PREFERENCES_FILE_PATH)
        ?: throw PatchException("Add-on preferences file could not be created: $ADD_ON_PREFERENCES_FILE_PATH")

    declarations.use { xml ->
        val root = xml.root
        if (root.tag != "morphe-add-on-preferences") {
            throw PatchException("Invalid add-on preference declaration: $ADD_ON_PREFERENCES_FILE_PATH")
        }

        val alreadyDeclared = root.children.any { screen ->
            screen.children.any { it.attribute("android:key") == "morphe_yandex_vot_screen" }
        }
        if (alreadyDeclared) return@use

        root.appendChild("screen") {
            setAttribute("after", "morphe_return_youtube_dislike_screen")

            appendChild("PreferenceScreen") {
                setAttribute("android:key", "morphe_yandex_vot_screen")
                setAttribute("android:title", "@string/morphe_yandex_vot_screen_title")
                setAttribute("android:summary", "@string/morphe_yandex_vot_screen_summary")

                appendChild("PreferenceCategory") {
                    setAttribute("android:title", "@string/morphe_yandex_vot_cat_general")
                    appendChild(BOOLEAN_SETTING_PREFERENCE_TAG) {
                        setAttribute("android:key", "morphe_yandex_vot_enabled")
                        setAttribute("android:title", "@string/morphe_yandex_vot_enabled_title")
                        setAttribute("android:summary", "@string/morphe_yandex_vot_enabled_summary")
                        setAttribute("android:defaultValue", "true")
                    }
                    appendChild(BOOLEAN_SETTING_PREFERENCE_TAG) {
                        setAttribute("android:key", "morphe_yandex_vot_auto_enable")
                        setAttribute("android:title", "@string/morphe_yandex_vot_auto_enable_title")
                        setAttribute("android:summary", "@string/morphe_yandex_vot_auto_enable_summary")
                        setAttribute("android:defaultValue", "false")
                    }
                }

                appendChild("PreferenceCategory") {
                    setAttribute("android:title", "@string/morphe_yandex_vot_cat_audio")
                    appendChild(CUSTOM_DIALOG_LIST_PREFERENCE_TAG) {
                        setAttribute("android:key", "morphe_yandex_vot_duck_volume")
                        setAttribute("android:title", "@string/morphe_yandex_vot_duck_volume_title")
                        setAttribute("android:summary", "@string/morphe_yandex_vot_duck_volume_summary")
                        setAttribute("android:entries", "@array/morphe_yandex_vot_duck_volume_entries")
                        setAttribute("android:entryValues", "@array/morphe_yandex_vot_duck_volume_values")
                        setAttribute("android:defaultValue", "0")
                    }
                }

                appendChild("PreferenceCategory") {
                    setAttribute("android:title", "@string/morphe_yandex_vot_cat_yandex")
                    appendChild("app.morphe.extension.youtube.patches.yandexvot.YandexOAuthTokenPreference") {
                        setAttribute("android:key", "morphe_yandex_vot_oauth_token")
                        setAttribute("android:title", "@string/morphe_yandex_vot_oauth_token_title")
                        setAttribute("android:summary", "@string/morphe_yandex_vot_oauth_token_summary")
                    }
                    appendChild("app.morphe.extension.youtube.patches.yandexvot.YandexOAuthLinkPreference") {
                        setAttribute("android:key", "morphe_yandex_vot_get_token")
                        setAttribute("android:title", "@string/morphe_yandex_vot_get_token_title")
                        setAttribute("android:summary", "@string/morphe_yandex_vot_get_token_summary")
                    }
                    appendChild(BOOLEAN_SETTING_PREFERENCE_TAG) {
                        setAttribute("android:key", "morphe_yandex_vot_fallback_standard")
                        setAttribute("android:title", "@string/morphe_yandex_vot_fallback_standard_title")
                        setAttribute("android:summary", "@string/morphe_yandex_vot_fallback_standard_summary")
                        setAttribute("android:defaultValue", "true")
                    }
                }

                appendChild("PreferenceCategory") {
                    setAttribute("android:title", "@string/morphe_yandex_vot_cat_debug")
                    appendChild("app.morphe.extension.youtube.patches.yandexvot.YandexCopyLogsPreference") {
                        setAttribute("android:key", "morphe_yandex_vot_copy_logs")
                        setAttribute("android:title", "@string/morphe_yandex_vot_copy_logs_title")
                        setAttribute("android:summary", "@string/morphe_yandex_vot_copy_logs_summary")
                    }
                    appendChild("app.morphe.extension.youtube.patches.yandexvot.YandexClearLogsPreference") {
                        setAttribute("android:key", "morphe_yandex_vot_clear_logs")
                        setAttribute("android:title", "@string/morphe_yandex_vot_clear_logs_title")
                        setAttribute("android:summary", "@string/morphe_yandex_vot_clear_logs_summary")
                    }
                }
            }
        }
    }
}

private fun addStrings(path: String, strings: Map<String, String>) {
    ensureResourceXmlFile(
        path,
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources></resources>\n"
    )

    resourceXml(path).use { xml ->
        val resources = xml.elements("resources").firstOrNull()
            ?: throw PatchException("Resource file has no <resources> element: $path")
        val existing = resources.children.mapNotNull { it.attribute("name") }.toSet()
        strings.forEach { (name, value) ->
            if (name !in existing) {
                resources.appendChild("string") {
                    setAttribute("name", name)
                    text = value
                }
            }
        }
    }
}

private fun addDuckVolumeArrays(path: String, entries: List<String>) {
    ensureResourceXmlFile(
        path,
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources></resources>\n"
    )

    resourceXml(path).use { xml ->
        val resources = xml.elements("resources").firstOrNull()
            ?: throw PatchException("Resource file has no <resources> element: $path")
        val existingArrays = resources.elements("string-array")
            .mapNotNull { it.attribute("name") }
            .toSet()

        if ("morphe_yandex_vot_duck_volume_entries" !in existingArrays) {
            resources.appendChild("string-array") {
                setAttribute("android:translate", "false")
                setAttribute("name", "morphe_yandex_vot_duck_volume_entries")
                entries.forEach { entry ->
                    appendChild("item") { text = entry }
                }
            }
        }
        if ("morphe_yandex_vot_duck_volume_values" !in existingArrays) {
            resources.appendChild("string-array") {
                setAttribute("android:translate", "false")
                setAttribute("name", "morphe_yandex_vot_duck_volume_values")
                listOf("0", "5", "10", "15", "20").forEach { value ->
                    appendChild("item") { text = value }
                }
            }
        }
    }
}

/**
 * Creates a resource XML file (with the given skeleton) if it does not exist yet.
 * Patcher resource files are addressed relative to the unpacked APK root, so a
 * declaration file in the root and locale files such as values-ru work the same.
 */
private fun ensureResourceXmlFile(path: String, skeleton: String) {
    val existing = resourceXmlOrNull(path)
    if (existing != null) {
        existing.use { }
        return
    }

    val file = resourceFile(path, false)
    file.parentFile?.mkdirs()
    file.writeText(skeleton)
}

/**
 * Add-on bundles are loaded in their own class loader and cannot depend on host
 * patches, so instead of dependsOn this fails loudly when the host add-on API
 * (and with it the injected calls into the app) is missing from the dex.
 */
private fun validateAddOnApi() {
    val addOnApi = mutableClassDefByOrNull(EXTENSION_ADD_ON_API_CLASS_DESCRIPTOR)
        ?: throw PatchException(
            "AddOnApi not found in dex. Yandex VOT requires official Morphe patches " +
                "(for example Voice over translation) to be enabled alongside it."
        )

    val requiredMethods = listOf(
        "videoIdChanged",
        "newVideoStarted",
        "videoTimeChanged",
        "initializeButton",
    )
    val missing = requiredMethods.filter { name ->
        addOnApi.methods.none { it.name == name && it.returnType == "V" }
    }
    if (missing.isNotEmpty()) {
        throw PatchException(
            "AddOnApi injection points are missing in dex: ${missing.joinToString(", ")}. " +
                "Please enable official Morphe patches alongside Yandex VOT patches."
        )
    }

    // Definitions alone are not enough: the official patches must also have
    // injected CALLS to these injection points into the patched app (without
    // them the add-on never receives events). Verification only - this scan
    // never modifies a class. (A hand scan is used instead of a Fingerprint
    // because the call sites live in unrelated app methods owned by several
    // host patches; there is no single method to fingerprint.)
    val foundCalls = mutableSetOf<String>()
    classDefForEach { classDef ->
        if (foundCalls.size < requiredMethods.size) {
            classDef.methods.forEach { method ->
                method.implementation?.instructions?.forEach { instruction ->
                    val reference = (instruction as? ReferenceInstruction)?.reference as? MethodReference
                    if (reference != null &&
                        reference.definingClass == EXTENSION_ADD_ON_API_CLASS_DESCRIPTOR &&
                        reference.name in requiredMethods
                    ) {
                        foundCalls.add(reference.name)
                    }
                }
            }
        }
    }
    val missingCalls = requiredMethods.filter { it !in foundCalls }
    if (missingCalls.isNotEmpty()) {
        throw PatchException(
            "AddOnApi injection calls are missing in dex: ${missingCalls.joinToString(", ")}. " +
                "Please enable official Morphe patches alongside Yandex VOT patches."
        )
    }
}

/**
 * Dynamic ducking goes exclusively through the canonical PlayerVolumePatch duck
 * multiplier, whose hooks are injected by the host playerVolumeHookPatch. The
 * copied fingerprints are used only to verify those hooks were applied (reported
 * calls to PlayerVolumePatch.getAudioMultiplier and setAudioTrack); the matched
 * methods are never modified here.
 */
private fun validatePlayerVolumeHook() {
    val missingCalls = mutableListOf<String>()

    try {
        // The host patch modifies this method, so re-match to see its instructions.
        AudioSinkSetVolumeFingerprint.clearMatch()
        val method = AudioSinkSetVolumeFingerprint.method
        val hasHostCall = method.implementation?.instructions?.any { instruction ->
            hasMethodCall(instruction, "getAudioMultiplier", listOf("F"), "F")
        } == true
        if (!hasHostCall) missingCalls += "PlayerVolumePatch.getAudioMultiplier(F)F"
    } catch (ex: Throwable) {
        throw PatchException(
            "Yandex VOT could not verify the canonical audio volume hook " +
                "(AudioSink.setVolume fingerprint did not match). " +
                "Please enable the official Morphe 'Voice over translation' patch " +
                "(or any patch applying playerVolumeHookPatch) alongside Yandex VOT. " +
                "Cause: ${ex.message}",
            ex
        )
    }

    try {
        AudioTrackWrapperInitFingerprint.clearMatch()
        val method = AudioTrackWrapperInitFingerprint.method
        val hasHostCall = method.implementation?.instructions?.any { instruction ->
            hasMethodCall(
                instruction,
                "setAudioTrack",
                listOf("Landroid/media/AudioTrack;"),
                "V"
            )
        } == true
        if (!hasHostCall) missingCalls += "PlayerVolumePatch.setAudioTrack(Landroid/media/AudioTrack;)V"
    } catch (ex: Throwable) {
        throw PatchException(
            "Yandex VOT could not verify the canonical audio volume hook " +
                "(AudioTrack wrapper constructor fingerprint did not match). " +
                "Please enable the official Morphe 'Voice over translation' patch " +
                "(or any patch applying playerVolumeHookPatch) alongside Yandex VOT. " +
                "Cause: ${ex.message}",
            ex
        )
    }

    if (missingCalls.isNotEmpty()) {
        throw PatchException(
            "Yandex VOT requires the canonical volume hooks (${missingCalls.joinToString(", ")}) " +
                "to duck the original audio, but they are not present in dex. " +
                "Please enable the official Morphe 'Voice over translation' patch " +
                "(or any patch applying playerVolumeHookPatch) alongside Yandex VOT."
        )
    }
}

private fun hasMethodCall(
    instruction: com.android.tools.smali.dexlib2.iface.instruction.Instruction,
    name: String,
    parameterTypes: List<String>,
    returnType: String
): Boolean {
    val reference = (instruction as? ReferenceInstruction)?.reference as? MethodReference
    return reference != null &&
        reference.definingClass == PLAYER_VOLUME_PATCH_CLASS &&
        reference.name == name &&
        reference.returnType == returnType &&
        reference.parameterTypes == parameterTypes
}

private fun validateExtensionClasses() {
    // The preference classes are referenced by full name from the declared
    // settings XML, which the extension build cannot see, so verify them here.
    val requiredClasses = listOf(
        YANDEX_VOT_ADDON_CLASS,
        "Lapp/morphe/extension/youtube/patches/yandexvot/YandexOAuthTokenPreference;",
        "Lapp/morphe/extension/youtube/patches/yandexvot/YandexOAuthLinkPreference;",
        "Lapp/morphe/extension/youtube/patches/yandexvot/YandexCopyLogsPreference;",
        "Lapp/morphe/extension/youtube/patches/yandexvot/YandexClearLogsPreference;",
    )
    for (descriptor in requiredClasses) {
        val classDef = mutableClassDefByOrNull(descriptor)
            ?: throw PatchException("Extension class not found in dex: $descriptor")
        if (descriptor == YANDEX_VOT_ADDON_CLASS) {
            val hasRegister = classDef.methods.any { method ->
                method.name == "register" &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == "V"
            }
            if (!hasRegister) {
                throw PatchException("YandexVotAddOn.register()V not found in dex")
            }
        }
    }
}
