/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.youtube.video.smartutils

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefByOrNull
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.patch.resourceXmlOrNull
import app.morphe.patcher.util.addInstructionsAtControlFlowLabel
import app.morphe.patcher.util.addMethod
import app.morphe.patcher.util.registersUsed
import app.morphe.patcher.xml.XmlElement
import app.morphe.patches.youtube.shared.Constants
import app.morphe.util.cloneMutable
import app.morphe.util.transformMethods
import app.morphe.util.traverseClassHierarchy
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val ADDON_MANAGER_TYPE =
    "Lapp/morphe/extension/youtube/addon/AddOnManager;"

private const val SMART_UTILS_ADDON_CLASS =
    "Lapp/morphe/extension/youtube/patches/smartutils/SmartUtilsAddOn;"

private const val SLEEP_SENSOR_GUARD_CLASS =
    "Lapp/morphe/extension/youtube/patches/smartutils/SleepSensorGuard;"

private const val LINK_SANITIZER_CLASS =
    "Lapp/morphe/extension/youtube/patches/smartutils/LinkSanitizer;"

private const val SMART_UTILS_SCREEN_KEY = "morphe_smart_utils_screen"

// Same path as ADD_ON_PREFERENCES_FILE_PATH in the shared SettingsPatch. The constant cannot be
// imported here because this stripped patches source set only compiles the add-on patches and
// takes shared code from the prebuilt patches library, which does not expose it yet.
private const val ADD_ON_PREFERENCES_FILE_PATH = "morphe_addon_prefs.xml"

private val SMART_UTILS_STRINGS_EN = mapOf(
    "morphe_smart_utils_screen_title" to "Smart utils",
    "morphe_smart_utils_screen_summary" to "Auto-sleep, daily watch statistics and link cleaning",
    "morphe_smart_utils_enabled_title" to "Enable Smart utils",
    "morphe_smart_utils_enabled_summary" to "Auto-sleep skips Shorts and inline feed previews; it runs during background playback and PiP except in battery saver mode. Turning this off stops every Smart utils feature.",
    "morphe_smart_utils_cat_stats" to "Statistics and limit",
    "morphe_smart_utils_stats_title" to "Today's statistics",
    "morphe_smart_utils_stats_summary" to "Today: %1\$s | Yesterday: %2\$s",
    "morphe_smart_utils_stats_disabled" to "Off",
    "morphe_smart_utils_stats_dialog_title" to "Watch statistics for 7 days",
    "morphe_smart_utils_day_today" to "Today (%1\$s): %2\$s",
    "morphe_smart_utils_day_yesterday" to "Yesterday (%1\$s): %2\$s",
    "morphe_smart_utils_total_7_days" to "Total for 7 days: %s",
    "morphe_smart_utils_duration_hm" to "%1\$s h %2\$s min",
    "morphe_smart_utils_daily_limit_title" to "Daily watch limit",
    "morphe_smart_utils_daily_limit_summary" to "Remind when the daily limit is exceeded: %s",
    "morphe_smart_utils_daily_limit_toast" to "Reminder: you have watched YouTube for %s today",
    "morphe_smart_utils_cat_sleep" to "Auto-sleep and privacy",
    "morphe_smart_utils_sleep_timeout_title" to "Auto-sleep on inactivity",
    "morphe_smart_utils_sleep_timeout_summary" to "Timeout without movement or touches: %s",
    "morphe_smart_utils_sleep_paused_toast" to "Auto-sleep: video paused",
    "morphe_smart_utils_sanitize_links_title" to "Clean links from trackers",
    "morphe_smart_utils_sanitize_links_summary" to "Remove si, is, pp, feature and utm_* when copying or sharing YouTube links",
)

private val SMART_UTILS_STRINGS_RU = mapOf(
    "morphe_smart_utils_screen_title" to "Умные утилиты",
    "morphe_smart_utils_screen_summary" to "Авто-сон, счётчик реального просмотра и очистка ссылок",
    "morphe_smart_utils_enabled_title" to "Включить «Умные утилиты»",
    "morphe_smart_utils_enabled_summary" to "Авто-сон не работает в Shorts и превью в ленте; на фоне и в PiP работает, кроме режима экономии батареи. Выключение этого переключателя останавливает все функции «Умных утилит».",
    "morphe_smart_utils_cat_stats" to "Статистика и лимит",
    "morphe_smart_utils_stats_title" to "Статистика за сегодня",
    "morphe_smart_utils_stats_summary" to "Сегодня: %1\$s | Вчера: %2\$s",
    "morphe_smart_utils_stats_disabled" to "Выключено",
    "morphe_smart_utils_stats_dialog_title" to "Статистика просмотра за 7 дней",
    "morphe_smart_utils_day_today" to "Сегодня (%1\$s): %2\$s",
    "morphe_smart_utils_day_yesterday" to "Вчера (%1\$s): %2\$s",
    "morphe_smart_utils_total_7_days" to "Всего за 7 дней: %s",
    "morphe_smart_utils_duration_hm" to "%1\$s ч %2\$s мин",
    "morphe_smart_utils_daily_limit_title" to "Лимит просмотра в день",
    "morphe_smart_utils_daily_limit_summary" to "Напоминать при превышении лимита: %s",
    "morphe_smart_utils_daily_limit_toast" to "Напоминание: сегодня вы смотрите YouTube уже %s",
    "morphe_smart_utils_cat_sleep" to "Авто-сон и конфиденциальность",
    "morphe_smart_utils_sleep_timeout_title" to "Авто-сон по неподвижности",
    "morphe_smart_utils_sleep_timeout_summary" to "Таймаут без движения и касаний: %s",
    "morphe_smart_utils_sleep_paused_toast" to "Авто-сон: видео поставлено на паузу",
    "morphe_smart_utils_sanitize_links_title" to "Очистка ссылок от трекеров",
    "morphe_smart_utils_sanitize_links_summary" to "Удалять si, is, pp, feature и utm_* при копировании и отправке ссылок YouTube",
)

@Suppress("unused")
val smartUtilsPatch = patch(
    name = "Умные утилиты (Авто-сон, Счётчик, Ссылки)",
    description = "Добавляет авто-паузу при засыпании по акселерометру, счётчик реального времени просмотра и очистку ссылок от трекеров (требует официальные патчи Morphe).",
) {
    extendWith("extensions/youtube-smartutils.mpe")

    compatibleWith(Constants.COMPATIBILITY_YOUTUBE)

    execute {
        fun XmlElement.appendSmartUtilsScreen() {
            fun XmlElement.appendBooleanSetting(key: String, title: String, summary: String?, defaultValue: String) {
                appendChild("app.morphe.extension.shared.settings.preference.BooleanSettingPreference") {
                    setAttribute("android:key", key)
                    setAttribute("android:title", "@string/$title")
                    if (summary != null) {
                        setAttribute("android:summary", "@string/$summary")
                    }
                    setAttribute("android:defaultValue", defaultValue)
                }
            }

            fun XmlElement.appendListSetting(
                key: String,
                title: String,
                summary: String?,
                entries: String,
                entryValues: String,
                defaultValue: String,
            ) {
                appendChild("app.morphe.extension.shared.settings.preference.CustomDialogListPreference") {
                    setAttribute("android:key", key)
                    setAttribute("android:title", "@string/$title")
                    if (summary != null) {
                        setAttribute("android:summary", "@string/$summary")
                    }
                    setAttribute("android:entries", "@array/$entries")
                    setAttribute("android:entryValues", "@array/$entryValues")
                    setAttribute("android:defaultValue", defaultValue)
                }
            }

            appendChild("PreferenceScreen") {
                setAttribute("android:key", SMART_UTILS_SCREEN_KEY)
                setAttribute("android:title", "@string/morphe_smart_utils_screen_title")
                setAttribute("android:summary", "@string/morphe_smart_utils_screen_summary")

                // Master switch first; the child settings declare parent(morphe_smart_utils_enabled)
                // and are disabled while it is off.
                appendBooleanSetting(
                    "morphe_smart_utils_enabled",
                    "morphe_smart_utils_enabled_title",
                    "morphe_smart_utils_enabled_summary",
                    "true",
                )

                appendChild("PreferenceCategory") {
                    setAttribute("android:title", "@string/morphe_smart_utils_cat_stats")
                    appendChild("app.morphe.extension.youtube.patches.smartutils.WatchStatsPreference") {
                        setAttribute("android:key", "morphe_smart_utils_watch_stats")
                        setAttribute("android:title", "@string/morphe_smart_utils_stats_title")
                    }
                    appendListSetting(
                        "morphe_smart_utils_daily_limit_hours",
                        "morphe_smart_utils_daily_limit_title",
                        "morphe_smart_utils_daily_limit_summary",
                        "morphe_smart_utils_daily_limit_entries",
                        "morphe_smart_utils_daily_limit_values",
                        "0",
                    )
                }

                appendChild("PreferenceCategory") {
                    setAttribute("android:title", "@string/morphe_smart_utils_cat_sleep")
                    appendListSetting(
                        "morphe_smart_utils_sleep_timeout",
                        "morphe_smart_utils_sleep_timeout_title",
                        "morphe_smart_utils_sleep_timeout_summary",
                        "morphe_smart_utils_sleep_timeout_entries",
                        "morphe_smart_utils_sleep_timeout_values",
                        "25",
                    )
                    appendBooleanSetting(
                        "morphe_smart_utils_sanitize_links",
                        "morphe_smart_utils_sanitize_links_title",
                        "morphe_smart_utils_sanitize_links_summary",
                        "true",
                    )
                }
            }
        }

        resourceXml("res/values/strings.xml").use { xml ->
            val resources = xml.elements("resources").first()
            val existing = resources.children.mapNotNull { it.attribute("name") }.toSet()
            SMART_UTILS_STRINGS_EN.forEach { (name, value) ->
                if (name !in existing) {
                    resources.appendChild("string") {
                        setAttribute("name", name)
                        text = value
                    }
                }
            }
        }

        // Russian translations live in values-ru; create the file when the app has none.
        val ruStringsFile = resourceFile("res/values-ru/strings.xml", false)
        if (!ruStringsFile.exists()) {
            ruStringsFile.parentFile?.mkdirs()
            ruStringsFile.writeText("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources />\n")
        }
        resourceXml("res/values-ru/strings.xml").use { xml ->
            val resources = xml.elements("resources").first()
            val existing = resources.children.mapNotNull { it.attribute("name") }.toSet()
            SMART_UTILS_STRINGS_RU.forEach { (name, value) ->
                if (name !in existing) {
                    resources.appendChild("string") {
                        setAttribute("name", name)
                        text = value
                    }
                }
            }
        }

        resourceXml("res/values/arrays.xml").use { xml ->
            val resources = xml.elements("resources").first()
            val existingArrays = resources.elements("string-array")
                .mapNotNull { it.attribute("name") }
                .toSet()

            if ("morphe_smart_utils_daily_limit_entries" !in existingArrays) {
                resources.appendChild("string-array") {
                    setAttribute("name", "morphe_smart_utils_daily_limit_entries")
                    listOf("Off", "1 hour", "2 hours", "3 hours", "4 hours").forEach { entry ->
                        appendChild("item") { text = entry }
                    }
                }
            }
            if ("morphe_smart_utils_daily_limit_values" !in existingArrays) {
                resources.appendChild("string-array") {
                    setAttribute("name", "morphe_smart_utils_daily_limit_values")
                    listOf("0", "1", "2", "3", "4").forEach { value ->
                        appendChild("item") { text = value }
                    }
                }
            }

            if ("morphe_smart_utils_sleep_timeout_entries" !in existingArrays) {
                resources.appendChild("string-array") {
                    setAttribute("name", "morphe_smart_utils_sleep_timeout_entries")
                    listOf("Off", "15 min", "25 min (default)", "40 min", "60 min").forEach { entry ->
                        appendChild("item") { text = entry }
                    }
                }
            }
            if ("morphe_smart_utils_sleep_timeout_values" !in existingArrays) {
                resources.appendChild("string-array") {
                    setAttribute("name", "morphe_smart_utils_sleep_timeout_values")
                    listOf("0", "15", "25", "40", "60").forEach { value ->
                        appendChild("item") { text = value }
                    }
                }
            }
        }

        val ruArraysFile = resourceFile("res/values-ru/arrays.xml", false)
        if (!ruArraysFile.exists()) {
            ruArraysFile.parentFile?.mkdirs()
            ruArraysFile.writeText("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources />\n")
        }
        resourceXml("res/values-ru/arrays.xml").use { xml ->
            val resources = xml.elements("resources").first()
            val existingArrays = resources.elements("string-array")
                .mapNotNull { it.attribute("name") }
                .toSet()

            if ("morphe_smart_utils_daily_limit_entries" !in existingArrays) {
                resources.appendChild("string-array") {
                    setAttribute("name", "morphe_smart_utils_daily_limit_entries")
                    listOf("Выкл", "1 час", "2 часа", "3 часа", "4 часа").forEach { entry ->
                        appendChild("item") { text = entry }
                    }
                }
            }
            if ("morphe_smart_utils_daily_limit_values" !in existingArrays) {
                resources.appendChild("string-array") {
                    setAttribute("name", "morphe_smart_utils_daily_limit_values")
                    listOf("0", "1", "2", "3", "4").forEach { value ->
                        appendChild("item") { text = value }
                    }
                }
            }

            if ("morphe_smart_utils_sleep_timeout_entries" !in existingArrays) {
                resources.appendChild("string-array") {
                    setAttribute("name", "morphe_smart_utils_sleep_timeout_entries")
                    listOf("Выкл", "15 мин", "25 мин (по умолчанию)", "40 мин", "60 мин").forEach { entry ->
                        appendChild("item") { text = entry }
                    }
                }
            }
            if ("morphe_smart_utils_sleep_timeout_values" !in existingArrays) {
                resources.appendChild("string-array") {
                    setAttribute("name", "morphe_smart_utils_sleep_timeout_values")
                    listOf("0", "15", "25", "40", "60").forEach { value ->
                        appendChild("item") { text = value }
                    }
                }
            }
        }

        // Declare preferences through the add-on preferences file, which the settings patch
        // merges into the Morphe settings screens after morphe_hide_watched_screen.
        // Create the declaration when no other add-on created one, otherwise append to it.
        val addOnPrefsFile = resourceFile(ADD_ON_PREFERENCES_FILE_PATH, false)
        if (!addOnPrefsFile.exists()) {
            addOnPrefsFile.parentFile?.mkdirs()
            addOnPrefsFile.writeText("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<morphe-add-on-preferences />\n")
        }
        resourceXmlOrNull(ADD_ON_PREFERENCES_FILE_PATH)?.use { xml ->
            val root = xml.root.takeIf { it.tag == "morphe-add-on-preferences" }
                ?: throw PatchException("Invalid add-on preference declaration: $ADD_ON_PREFERENCES_FILE_PATH")
            val alreadyDeclared = root.children.any { screen ->
                screen.children.any { it.attribute("android:key") == SMART_UTILS_SCREEN_KEY }
            }
            if (!alreadyDeclared) {
                root.appendChild("screen") {
                    setAttribute("after", "morphe_hide_watched_screen")
                    appendSmartUtilsScreen()
                }
            }
        } ?: throw PatchException("Smart Utils add-on preferences declaration could not be created")
    }

    finalize {
        val addOnManager = mutableClassDefByOrNull(ADDON_MANAGER_TYPE)
            ?: throw PatchException(
                "AddOnManager not found. Please enable official Morphe Patches alongside Smart Utils."
            )

        val registerMethod = addOnManager.methods.firstOrNull {
            it.name == "registerAddOns" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("AddOnManager.registerAddOns()V not found")

        val registerAlreadyInserted = registerMethod.implementation?.instructions?.any { instr ->
            instr is ReferenceInstruction &&
                (instr.reference as? MethodReference)?.let { ref ->
                    ref.definingClass == SMART_UTILS_ADDON_CLASS && ref.name == "register"
                } == true
        } == true
        if (!registerAlreadyInserted) {
            registerMethod.addInstruction(
                0,
                "invoke-static {}, $SMART_UTILS_ADDON_CLASS->register()V"
            )
        }

        hookDispatchTouchEvent()
        hookCopyText()
        hookShareSheet(SmartUtilsShareSheetFingerprint, "share sheet")
        hookShareSheet(SmartUtilsSystemShareSheetFingerprint, "system share sheet")
    }
}

private fun invokeStaticSmali(target: String, registers: List<Int>): String {
    val consecutive = registers.zipWithNext().all { (first, second) -> second == first + 1 }
    return if (consecutive && registers.any { it > 15 }) {
        "invoke-static/range { v${registers.first()} .. v${registers.last()} }, $target"
    } else {
        "invoke-static { ${registers.joinToString(", ") { "v$it" }} }, $target"
    }
}

private fun hookDispatchTouchEvent() {
    SmartUtilsMainActivityConstructorFingerprint.clearMatch()
    // Accessing classDef throws loudly when the fingerprint did not match.
    val mainActivityClass = SmartUtilsMainActivityConstructorFingerprint.classDef

    val existingDispatchMethod = mainActivityClass.methods.firstOrNull {
        it.name == "dispatchTouchEvent" &&
            it.parameterTypes == listOf("Landroid/view/MotionEvent;") &&
            it.returnType == "Z"
    }

    if (existingDispatchMethod != null) {
        existingDispatchMethod.addInstructionsAtControlFlowLabel(
            0,
            "invoke-static { p1 }, $SLEEP_SENSOR_GUARD_CLASS->onTouchEvent(Landroid/view/MotionEvent;)V"
        )
        return
    }

    // Full hierarchy traversal with FINAL stripped (class and methods), like SwipeControlsPatch,
    // so the override below is legal wherever dispatchTouchEvent is declared final.
    traverseClassHierarchy(mainActivityClass) {
        accessFlags = accessFlags and AccessFlags.FINAL.value.inv()
        transformMethods {
            cloneMutable(accessFlags = accessFlags and AccessFlags.FINAL.value.inv())
        }
    }

    val superClassType = mainActivityClass.superclass
        ?: throw PatchException("YouTube MainActivity has no superclass for dispatchTouchEvent invoke-super")

    mainActivityClass.addMethod(
        name = "dispatchTouchEvent",
        accessFlags = listOf(AccessFlags.PUBLIC),
        returnType = "Z",
        parameters = listOf("Landroid/view/MotionEvent;"),
        smali = """
            invoke-static { p1 }, $SLEEP_SENSOR_GUARD_CLASS->onTouchEvent(Landroid/view/MotionEvent;)V
            invoke-super { p0, p1 }, $superClassType->dispatchTouchEvent(Landroid/view/MotionEvent;)Z
            move-result v0
            return v0
        """
    )
}

private fun hookCopyText() {
    SmartUtilsCopyTextFingerprint.clearMatch()
    val copyTextMethod = SmartUtilsCopyTextFingerprint.method

    val setPrimaryClipMatch = SmartUtilsCopyTextFingerprint.instructionMatches.firstOrNull { match ->
        val called = match.getMethodCalled()
        called.definingClass == "Landroid/content/ClipboardManager;" && called.name == "setPrimaryClip"
    } ?: throw PatchException(
        "Smart Utils: ClipboardManager.setPrimaryClip call not found in the copy-link method"
    )

    val registers = setPrimaryClipMatch.instruction.registersUsed
    if (registers.size != 2) {
        throw PatchException(
            "Smart Utils: unexpected register count for setPrimaryClip call: ${registers.size}"
        )
    }

    copyTextMethod.replaceInstruction(
        setPrimaryClipMatch.index,
        invokeStaticSmali(
            "$LINK_SANITIZER_CLASS->setPrimaryClip(Landroid/content/ClipboardManager;Landroid/content/ClipData;)V",
            registers,
        )
    )
}

private fun hookShareSheet(fingerprint: Fingerprint, shareMethodName: String) {
    fingerprint.clearMatch()
    val method = fingerprint.method
    val matches = fingerprint.instructionMatches

    // Replace createChooser calls first: replaceInstruction is 1-to-1 and keeps indexes valid
    // for the insertions below. The extension clones the foreign target intent.
    // The fingerprints do not filter on createChooser (it is not present in every share
    // method), so instructionMatches never contains it. Scan the instructions of the already
    // matched method for Intent.createChooser calls (the 2-arg and 3-arg signatures) instead.
    // Absence is not an error and needs no warning: the putExtra sanitization below still
    // covers the shared link, and if putExtra is missing too the PatchException below fires.
    val createChooserCalls = mutableListOf<Triple<Int, List<Int>, Int>>()
    method.implementation?.instructions?.forEachIndexed { index, instruction ->
        val reference = (instruction as? ReferenceInstruction)?.reference as? MethodReference
            ?: return@forEachIndexed
        if (reference.definingClass == "Landroid/content/Intent;" &&
            reference.name == "createChooser" &&
            reference.parameterTypes.size in 2..3
        ) {
            createChooserCalls += Triple(index, instruction.registersUsed, reference.parameterTypes.size)
        }
    }
    createChooserCalls.forEach { (index, registers, parameterCount) ->
        val target = when (parameterCount) {
            2 -> "$LINK_SANITIZER_CLASS->createChooser(Landroid/content/Intent;Ljava/lang/CharSequence;)Landroid/content/Intent;"
            3 -> "$LINK_SANITIZER_CLASS->createChooser(Landroid/content/Intent;Ljava/lang/CharSequence;Landroid/content/IntentSender;)Landroid/content/Intent;"
            else -> throw PatchException(
                "Smart Utils: unexpected register count for Intent.createChooser call: ${registers.size}"
            )
        }
        if (registers.size != parameterCount) {
            throw PatchException(
                "Smart Utils: unexpected register count for Intent.createChooser call: ${registers.size}"
            )
        }
        method.replaceInstruction(index, invokeStaticSmali(target, registers))
    }

    val putExtraMatches = matches.filter { match ->
        val called = match.getMethodCalled()
        called.definingClass == "Landroid/content/Intent;" &&
            called.name == "putExtra" &&
            called.parameterTypes.map { it.toString() } ==
            listOf("Ljava/lang/String;", "Ljava/lang/String;")
    }
    if (putExtraMatches.isEmpty()) {
        throw PatchException(
            "Smart Utils: no Intent.putExtra(String, String) call found in $shareMethodName method"
        )
    }

    // Insert in descending index order so earlier instruction indexes stay valid.
    putExtraMatches.sortedByDescending { it.index }.forEach { match ->
        val registers = match.instruction.registersUsed
        if (registers.size != 3) {
            throw PatchException(
                "Smart Utils: unexpected register count for Intent.putExtra call: ${registers.size}"
            )
        }
        val valueRegister = registers[2]
        method.addInstructionsAtControlFlowLabel(
            match.index,
            """
                invoke-static { v$valueRegister }, $LINK_SANITIZER_CLASS->sanitizeForSharing(Ljava/lang/String;)Ljava/lang/String;
                move-result-object v$valueRegister
            """
        )
    }
}
