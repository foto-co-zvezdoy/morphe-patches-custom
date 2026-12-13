/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.youtube.video.smartutils

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.InstructionLocation.MatchAfterImmediately
import app.morphe.patcher.InstructionLocation.MatchAfterWithin
import app.morphe.patcher.checkCast
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.methodCall
import app.morphe.patcher.opcode
import app.morphe.patcher.parametersMatch
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode

// Copied from the canonical privacy fingerprints in
// app.morphe.patches.shared.misc.privacy so this add-on patch matches the share/copy
// methods independently (the canonical Sanitize sharing links patch may also hook them).
// Keep these in sync with the canonical definitions.
// This stripped patches source set only compiles the add-on patches and takes shared
// code from the prebuilt patches library, which does not expose the canonical objects,
// so the needed definitions are copied here instead of imported.

// Copied from app.morphe.patches.youtube.shared (YouTubeMainActivityConstructorFingerprint)
// and YOUTUBE_MAIN_ACTIVITY_CLASS_TYPE there.
internal object SmartUtilsMainActivityConstructorFingerprint : Fingerprint(
    definingClass = "Lcom/google/android/apps/youtube/app/watchwhile/MainActivity;",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.CONSTRUCTOR),
    parameters = listOf()
)

internal object SmartUtilsCopyTextFingerprint : Fingerprint(
    returnType = "V",
    parameters = listOf("L", "Ljava/util/Map;"),
    filters = listOf(
        opcode(Opcode.IGET_OBJECT),
        // Wider than the canonical Within(2): when the canonical Sanitize sharing links
        // patch is also enabled it inserts its sanitize call (2 instructions) right after
        // the IGET_OBJECT, pushing the string past Within(2) before this patch's finalize
        // re-matches the fingerprint.
        string("text/plain", location = MatchAfterWithin(5)),
        methodCall(
            smali = "Landroid/content/ClipData;->newPlainText(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Landroid/content/ClipData;",
            location = MatchAfterWithin(2)
        ),
        opcode(Opcode.MOVE_RESULT_OBJECT, location = MatchAfterWithin(2)),
        methodCall(
            smali = "Landroid/content/ClipboardManager;->setPrimaryClip(Landroid/content/ClipData;)V",
            location = MatchAfterWithin(2)
        )
    )
)

internal object SmartUtilsSystemShareSheetFingerprint : Fingerprint(
    returnType = "V",
    parameters = listOf("L", "Ljava/util/Map;"),
    filters = listOf(
        methodCall(
            smali = "Landroid/content/Intent;->setClassName(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;"
        ),

        methodCall(
            smali = "Ljava/util/List;->iterator()Ljava/util/Iterator;",
            location = MatchAfterWithin(4)
        ),

        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            type = "Ljava/lang/String;",
            location = MatchAfterWithin(15)
        ),

        // Canonical Within(15) plus the 2 instructions the canonical Sanitize sharing
        // links patch inserts before putExtra when both patches are enabled.
        methodCall(
            smali = "Landroid/content/Intent;->putExtra(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;",
            location = MatchAfterWithin(17)
        )
    )
)

internal object SmartUtilsShareSheetFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        opcode(Opcode.IGET_OBJECT),
        checkCast("Ljava/lang/String;", location = MatchAfterImmediately()),
        opcode(Opcode.GOTO, location = MatchAfterImmediately()),

        methodCall(smali = "Landroid/content/Intent;->putExtra(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;"),

        string("YTShare_Logging_Share_Intent_Endpoint_Byte_Array")
    ),
    custom = { method, _ ->
        // 21.25 and older
        parametersMatch(method.parameters, listOf("L", "Ljava/util/Map;"))
                // 21.26+
                || parametersMatch(method.parameters, listOf("L"))
    }
)
