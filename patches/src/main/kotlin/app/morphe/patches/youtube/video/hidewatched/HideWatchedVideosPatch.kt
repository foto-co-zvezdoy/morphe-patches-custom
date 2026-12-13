/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.youtube.video.hidewatched

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.InstructionLocation.MatchAfterImmediately
import app.morphe.patcher.InstructionLocation.MatchAfterWithin
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.methodCall
import app.morphe.patcher.opcode
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefByOrNull
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.patch.resourceXmlOrNull
import app.morphe.patches.youtube.shared.Constants
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val ADDON_MANAGER_TYPE =
    "Lapp/morphe/extension/youtube/addon/AddOnManager;"

private const val LITHO_FILTER_PATCH_TYPE =
    "Lapp/morphe/extension/shared/patches/components/LithoFilterPatch;"

private const val FILTER_ARRAY_DESCRIPTOR =
    "[Lapp/morphe/extension/shared/patches/components/Filter;"

private const val HIDE_WATCHED_ADDON_CLASS =
    "Lapp/morphe/extension/youtube/patches/hidewatched/HideWatchedAddOn;"

private const val BOOLEAN_SETTING_PREFERENCE_TAG =
    "app.morphe.extension.shared.settings.preference.BooleanSettingPreference"

private const val CUSTOM_DIALOG_LIST_PREFERENCE_TAG =
    "app.morphe.extension.shared.settings.preference.CustomDialogListPreference"

private const val STATS_PREFERENCE_TAG =
    "app.morphe.extension.youtube.patches.hidewatched.HideWatchedStatsPreference"

private const val ADDON_PREFS_ROOT_TAG = "morphe-add-on-preferences"

// Same path as ADD_ON_PREFERENCES_FILE_PATH in the shared SettingsPatch. The constant cannot be
// imported here because this stripped patches source set only compiles the add-on patches and
// takes shared code from the prebuilt patches library, which does not expose it yet.
private const val ADD_ON_PREFERENCES_FILE_PATH = "morphe_addon_prefs.xml"

/**
 * The <clinit> of LithoFilterPatch, where the shared Litho filter patch stores the array returned
 * by {@code patch_getFilterArray()} into the static {@code filters} field. This add-on is loaded
 * in its own class loader and cannot use {@code addLithoFilter()} of the patches bundle, so it
 * appends its filter to that array instead. The method and class are present in the dex once the
 * official Morphe patches (which own the shared Litho filter patch) are enabled.
 */
private object LithoFilterInitFingerprint : Fingerprint(
    definingClass = LITHO_FILTER_PATCH_TYPE,
    accessFlags = listOf(AccessFlags.STATIC, AccessFlags.CONSTRUCTOR),
    filters = listOf(
        methodCall(
            definingClass = LITHO_FILTER_PATCH_TYPE,
            name = "patch_getFilterArray",
            parameters = listOf(),
            returnType = FILTER_ARRAY_DESCRIPTOR
        ),
        opcode(Opcode.MOVE_RESULT_OBJECT, MatchAfterImmediately()),
        fieldAccess(
            opcode = Opcode.SPUT_OBJECT,
            definingClass = "this",
            type = FILTER_ARRAY_DESCRIPTOR,
            location = MatchAfterWithin(5)
        )
    )
)

private val HIDE_WATCHED_STRINGS_EN = mapOf(
    "morphe_hide_watched_screen_title" to "Hide watched videos",
    "morphe_hide_watched_screen_summary" to "Hide already watched videos from your recommendations",
    "morphe_hide_watched_cat_general" to "General",
    "morphe_hide_watched_enabled_title" to "Hide watched videos",
    "morphe_hide_watched_enabled_summary" to "Hide watched videos from recommendations, subscriptions and related videos. Live streams are never tracked, and a card whose ID is not in the database is still checked for thumbnail progress markers.",
    "morphe_hide_watched_threshold_title" to "Mark as watched after...",
    "morphe_hide_watched_threshold_summary" to "Current threshold: %s",
    "morphe_hide_watched_in_search_title" to "Also hide in search",
    "morphe_hide_watched_in_search_summary" to "Hide watched videos in search results",
    "morphe_hide_watched_cat_data" to "Watched database",
    "morphe_hide_watched_stats_title" to "Statistics and database cleanup",
    "morphe_hide_watched_stats_summary" to "Watched database: %s videos (tap to clear)",
    "morphe_hide_watched_clear_dialog_title" to "Clear the watched database?",
    "morphe_hide_watched_clear_dialog_message" to "This removes %s entries. Previously watched videos will start appearing in recommendations again.",
    "morphe_hide_watched_cleared_toast" to "Watched videos database cleared",
)

private val HIDE_WATCHED_STRINGS_RU = mapOf(
    "morphe_hide_watched_screen_title" to "Скрытие просмотренных",
    "morphe_hide_watched_screen_summary" to "Скрывать уже просмотренные видео из ленты рекомендаций",
    "morphe_hide_watched_cat_general" to "Основные",
    "morphe_hide_watched_enabled_title" to "Скрывать просмотренные видео",
    "morphe_hide_watched_enabled_summary" to "Убирать просмотренные видео из рекомендаций, подписок и похожих видео. Прямые трансляции не отслеживаются, а карточка, ID которой нет в базе, всё равно проверяется по маркерам прогресса на миниатюре.",
    "morphe_hide_watched_threshold_title" to "Считать просмотренным через…",
    "morphe_hide_watched_threshold_summary" to "Текущий порог: %s",
    "morphe_hide_watched_in_search_title" to "Скрывать также в поиске",
    "morphe_hide_watched_in_search_summary" to "Скрывать просмотренные видео в результатах поиска",
    "morphe_hide_watched_cat_data" to "База просмотренных",
    "morphe_hide_watched_stats_title" to "Статистика и очистка базы",
    "morphe_hide_watched_stats_summary" to "В базе скрытия: %s видео (нажмите для очистки)",
    "morphe_hide_watched_clear_dialog_title" to "Очистить базу просмотренных?",
    "morphe_hide_watched_clear_dialog_message" to "Будет удалено %s записей. Просмотренные ранее видео снова начнут появляться в рекомендациях.",
    "morphe_hide_watched_cleared_toast" to "База просмотренных видео очищена",
)

@Suppress("unused")
val hideWatchedVideosPatch = patch(
    name = "Hide watched videos",
    description = "Hides watched videos from recommendations. Live streams are never tracked; a video played to the end (including Shorts) is always marked watched. Cards whose ID is not in the watched database are still checked for thumbnail progress markers. Requires the official Morphe patches.",
) {
    extendWith("extensions/youtube-hidewatched.mpe")

    compatibleWith(Constants.COMPATIBILITY_YOUTUBE)

    execute {
        addStrings("res/values/strings.xml", HIDE_WATCHED_STRINGS_EN)
        addStrings("res/values-ru/strings.xml", HIDE_WATCHED_STRINGS_RU)

        addStringArray(
            "res/values/arrays.xml",
            "morphe_hide_watched_threshold_entries",
            listOf(
                "Immediately on open",
                "15 seconds (default)",
                "30 seconds",
                "1 minute",
            ),
        )
        addStringArray(
            "res/values/arrays.xml",
            "morphe_hide_watched_threshold_values",
            listOf("0", "15", "30", "60"),
        )
        addStringArray(
            "res/values-ru/arrays.xml",
            "morphe_hide_watched_threshold_entries",
            listOf(
                "Сразу при открытии",
                "15 секунд (по умолчанию)",
                "30 секунд",
                "1 минута",
            ),
        )
        addStringArray(
            "res/values-ru/arrays.xml",
            "morphe_hide_watched_threshold_values",
            listOf("0", "15", "30", "60"),
        )

        // Declared in execute (not finalize) so the settings patch finalize, which merges add-on
        // preferences, always sees this declaration regardless of finalize ordering. Other add-ons
        // may have created the file in an earlier execute; append to it instead of replacing.
        addAddOnPreferences()
    }

    finalize {
        val addOnManager = mutableClassDefByOrNull(ADDON_MANAGER_TYPE)
            ?: throw PatchException(
                "AddOnManager not found. Please enable official Morphe Patches alongside Hide Watched Videos."
            )

        val registerMethod = addOnManager.methods.firstOrNull {
            it.name == "registerAddOns" && it.parameterTypes.isEmpty()
        } ?: throw PatchException("AddOnManager.registerAddOns() not found")
        if (registerMethod.returnType != "V" || registerMethod.parameterTypes.isNotEmpty()) {
            throw PatchException(
                "Unexpected AddOnManager.registerAddOns() signature: " +
                    "${registerMethod.returnType} registerAddOns(${registerMethod.parameterTypes})"
            )
        }

        val registerAlreadyInserted = registerMethod.implementation?.instructions?.any { instr ->
            instr is ReferenceInstruction &&
                (instr.reference as? MethodReference)?.let { ref ->
                    ref.definingClass == HIDE_WATCHED_ADDON_CLASS && ref.name == "register"
                } == true
        } == true
        if (!registerAlreadyInserted) {
            registerMethod.addInstruction(
                0,
                "invoke-static {}, $HIDE_WATCHED_ADDON_CLASS->register()V"
            )
        }

        // Append this add-on's filter to the array built by patch_getFilterArray() in
        // LithoFilterPatch <clinit>. addLithoFilter() cannot be used because add-on bundles are
        // loaded in their own class loader, separate from this patches bundle.
        val clinitFingerprint = LithoFilterInitFingerprint
        // Other patches may have modified LithoFilterPatch.<clinit> using this fingerprint;
        // re-match so instruction indexes are up to date.
        val clinitMethod = try {
            clinitFingerprint.clearMatch()
            clinitFingerprint.method
        } catch (ex: Exception) {
            // This add-on cannot declare a dependency on the official patches, and the shared
            // Litho filter patch (with patch_getFilterArray()) only exists in the dex once
            // they are enabled. Report that requirement instead of a raw fingerprint error.
            throw PatchException(
                "Hide Watched Videos requires the official Morphe patches (Settings + Litho) — fingerprint not found"
            )
        }
        if (clinitMethod.name != "<clinit>") {
            throw PatchException("Unexpected LithoFilterPatch init method: ${clinitMethod.name}")
        }

        val matches = clinitFingerprint.instructionMatches
        if (matches.size < 3) {
            throw PatchException("LithoFilterPatch <clinit> fingerprint did not match the expected instructions")
        }

        val callRef = matches[0].methodReference
        if (callRef.definingClass != LITHO_FILTER_PATCH_TYPE ||
            callRef.name != "patch_getFilterArray" ||
            callRef.parameterTypes.isNotEmpty() ||
            callRef.returnType != FILTER_ARRAY_DESCRIPTOR
        ) {
            throw PatchException("Unexpected patch_getFilterArray() signature in LithoFilterPatch")
        }

        val sputRef = matches[2].fieldReference
        if (sputRef.definingClass != LITHO_FILTER_PATCH_TYPE ||
            sputRef.name != "filters" ||
            sputRef.type != FILTER_ARRAY_DESCRIPTOR
        ) {
            throw PatchException(
                "Unexpected static filter field in LithoFilterPatch <clinit>: " +
                    "${sputRef.definingClass}->${sputRef.name}:${sputRef.type}"
            )
        }

        val appendAlreadyInserted = clinitMethod.implementation?.instructions?.any { instr ->
            instr is ReferenceInstruction &&
                (instr.reference as? MethodReference)?.let { ref ->
                    ref.definingClass == HIDE_WATCHED_ADDON_CLASS && ref.name == "appendFilter"
                } == true
        } == true

        if (!appendAlreadyInserted) {
            val moveResultIndex = matches[1].index
            val moveResultInstr = clinitMethod.getInstruction<OneRegisterInstruction>(moveResultIndex)
            if (moveResultInstr.opcode != Opcode.MOVE_RESULT_OBJECT) {
                throw PatchException(
                    "Unexpected instruction after patch_getFilterArray() in LithoFilterPatch.<clinit>()"
                )
            }

            val arrayReg = moveResultInstr.registerA
            val invokeAppend = if (arrayReg <= 15) {
                "invoke-static { v$arrayReg }"
            } else {
                "invoke-static/range { v$arrayReg .. v$arrayReg }"
            }
            clinitMethod.addInstructions(
                moveResultIndex + 1,
                """
                    $invokeAppend, $HIDE_WATCHED_ADDON_CLASS->appendFilter($FILTER_ARRAY_DESCRIPTOR)$FILTER_ARRAY_DESCRIPTOR
                    move-result-object v$arrayReg
                """
            )
        }
    }
}

private fun addStrings(path: String, strings: Map<String, String>) {
    ensureXmlFile(path)
    resourceXml(path).use { xml ->
        val resources = xml.elements("resources").first()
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

private fun addStringArray(path: String, name: String, items: List<String>) {
    ensureXmlFile(path)
    resourceXml(path).use { xml ->
        val resources = xml.elements("resources").first()
        val existingArrays = resources.elements("string-array")
            .mapNotNull { it.attribute("name") }
            .toSet()

        if (name !in existingArrays) {
            resources.appendChild("string-array") {
                setAttribute("name", name)
                items.forEach { item ->
                    appendChild("item") { text = item }
                }
            }
        }
    }
}

private fun ensureXmlFile(path: String) {
    var exists = false
    resourceXmlOrNull(path)?.use { exists = true }
    if (!exists) {
        val file = resourceFile(path, false)
        file.parentFile?.mkdirs()
        file.writeText("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources>\n</resources>\n")
    }
}

private fun addAddOnPreferences() {
    var exists = false
    resourceXmlOrNull(ADD_ON_PREFERENCES_FILE_PATH)?.use { exists = true }
    if (!exists) {
        val file = resourceFile(ADD_ON_PREFERENCES_FILE_PATH, false)
        file.parentFile?.mkdirs()
        file.writeText(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<$ADDON_PREFS_ROOT_TAG>\n</$ADDON_PREFS_ROOT_TAG>\n"
        )
    }

    resourceXml(ADD_ON_PREFERENCES_FILE_PATH).use { xml ->
        val root = xml.root
        if (root.tag != ADDON_PREFS_ROOT_TAG) {
            throw PatchException("Invalid add-on preference declaration: $ADD_ON_PREFERENCES_FILE_PATH")
        }
        if (findByKey(root, "morphe_hide_watched_screen") != null) return@use

        root.appendChild("screen") {
            setAttribute("after", "morphe_yandex_vot_screen")

            appendChild("PreferenceScreen") {
                setAttribute("android:key", "morphe_hide_watched_screen")
                setAttribute("android:title", "@string/morphe_hide_watched_screen_title")
                setAttribute("android:summary", "@string/morphe_hide_watched_screen_summary")

                appendChild("PreferenceCategory") {
                    setAttribute("android:title", "@string/morphe_hide_watched_cat_general")
                    appendChild(BOOLEAN_SETTING_PREFERENCE_TAG) {
                        setAttribute("android:key", "morphe_hide_watched_enabled")
                        setAttribute("android:title", "@string/morphe_hide_watched_enabled_title")
                        setAttribute("android:summary", "@string/morphe_hide_watched_enabled_summary")
                        setAttribute("android:defaultValue", "true")
                    }
                    appendChild(CUSTOM_DIALOG_LIST_PREFERENCE_TAG) {
                        setAttribute("android:key", "morphe_hide_watched_threshold")
                        setAttribute("android:title", "@string/morphe_hide_watched_threshold_title")
                        setAttribute("android:summary", "@string/morphe_hide_watched_threshold_summary")
                        setAttribute("android:entries", "@array/morphe_hide_watched_threshold_entries")
                        setAttribute("android:entryValues", "@array/morphe_hide_watched_threshold_values")
                        setAttribute("android:defaultValue", "15")
                    }
                    appendChild(BOOLEAN_SETTING_PREFERENCE_TAG) {
                        setAttribute("android:key", "morphe_hide_watched_in_search")
                        setAttribute("android:title", "@string/morphe_hide_watched_in_search_title")
                        setAttribute("android:summary", "@string/morphe_hide_watched_in_search_summary")
                        setAttribute("android:defaultValue", "false")
                    }
                }

                appendChild("PreferenceCategory") {
                    setAttribute("android:title", "@string/morphe_hide_watched_cat_data")
                    appendChild(STATS_PREFERENCE_TAG) {
                        setAttribute("android:key", "morphe_hide_watched_stats")
                        setAttribute("android:title", "@string/morphe_hide_watched_stats_title")
                    }
                }
            }
        }
    }
}

private fun findByKey(
    element: app.morphe.patcher.xml.XmlElement,
    key: String
): app.morphe.patcher.xml.XmlElement? {
    for (child in element.children) {
        val childKey = child.attribute("android:key").orEmpty()
        if (childKey == key || childKey.startsWith("${key}_sort_by")) {
            return child
        }
        findByKey(child, key)?.let { return it }
    }
    return null
}
