package com.custom.gboard

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

private const val GBOARD_PACKAGE = "com.google.android.inputmethod.latin"

private const val POLICY_CLASS =
    "Ldev/jason/gboardpatches/extension/longpressquickactions/GboardLongPressQuickActionsPolicy;"
private const val QUICK_ACTION_CLASS =
    "Ldev/jason/gboardpatches/extension/longpressquickactions/GboardLongPressQuickActionsPolicy\$QuickAction;"
private const val SHORTCUT_CLASS =
    "Ldev/jason/gboardpatches/extension/longpressquickactions/GboardEditingShortcutPolicy\$Shortcut;"
private const val PLACEMENT_CLASS =
    "Ldev/jason/gboardpatches/extension/longpressquickactions/GboardLongPressShortcutPlacement;"
private const val REFLECTION_HANDLES_CLASS =
    "Ldev/jason/gboardpatches/extension/longpressquickactions/GboardLongPressQuickActionsReflectionHandles;"
private const val EDITOR_ACTIONS_CLASS =
    "Ldev/jason/gboardpatches/extension/core/input/GboardEditorActions;"

private const val IMS_TYPE = "Landroid/inputmethodservice/InputMethodService;"
private const val INPUT_CONNECTION_TYPE = "Landroid/view/inputmethod/InputConnection;"
private const val BOOLEAN_SUPPLIER_TYPE = "Ljava/util/function/BooleanSupplier;"

// Bit flags used to route custom actions inside GboardEditorActions.perform().
private const val KEY_EVENT_DISPATCH_FLAG = 0x40000000
private const val SPECIAL_ACTION_FLAG = 0x20000000

// Direct InputConnection special actions.
private const val SPECIAL_INSERT_TAB = SPECIAL_ACTION_FLAG or 0x1
private const val SPECIAL_DOC_START = SPECIAL_ACTION_FLAG or 0x2
private const val SPECIAL_DOC_END = SPECIAL_ACTION_FLAG or 0x3

// Android KeyEvent keycodes and ContextMenu IDs.
private const val KEYCODE_ESCAPE = 111
private const val KEYCODE_FORWARD_DEL = 112
private const val KEYCODE_MOVE_HOME = 122
private const val CONTEXT_MENU_PASTE = 0x01020022              // android.R.id.paste
private const val CONTEXT_MENU_PASTE_AS_PLAIN_TEXT = 0x01020031 // android.R.id.pasteAsPlainText

// Native Gboard drawable resource ID for the Paste icon.
private const val GBOARD_PASTE_ICON_RES_ID = 0x7f08042e

private data class ExtraShortcut(
    val letter: String,
    val actionCode: Int,
    val label: String,
    val dispatchId: Int,
    val iconResId: Int = 0,
)

/**
 * Editable table of extra and overridden long-press shortcuts.
 * Edit labels or letters freely; keep each actionCode unique.
 */
private val EXTRA_SHORTCUTS = listOf(
    ExtraShortcut(
        letter = "h",
        actionCode = -0x27b0,
        label = "⇤",
        dispatchId = KEY_EVENT_DISPATCH_FLAG or KEYCODE_MOVE_HOME,
    ),
    ExtraShortcut(
        letter = "b",
        actionCode = -0x27b1,
        label = "⤒",
        dispatchId = SPECIAL_DOC_START,
    ),
    ExtraShortcut(
        letter = "e",
        actionCode = -0x27b2,
        label = "⤓",
        dispatchId = SPECIAL_DOC_END,
    ),
    ExtraShortcut(
        letter = "t",
        actionCode = -0x27b3,
        label = "↹",
        dispatchId = SPECIAL_INSERT_TAB,
    ),
    ExtraShortcut(
        letter = "d",
        actionCode = -0x27b4,
        label = "⌦",
        dispatchId = KEY_EVENT_DISPATCH_FLAG or KEYCODE_FORWARD_DEL,
    ),
    ExtraShortcut(
        letter = "v",
        actionCode = -0x2768,
        label = "Paste",
        dispatchId = CONTEXT_MENU_PASTE_AS_PLAIN_TEXT,
        iconResId = GBOARD_PASTE_ICON_RES_ID,
    ),
    ExtraShortcut(
        letter = "f",
        actionCode = -0x27b5,
        label = "Fmt",
        dispatchId = CONTEXT_MENU_PASTE,
    ),
    ExtraShortcut(
        letter = "q",
        actionCode = -0x27b6,
        label = "Esc",
        dispatchId = KEY_EVENT_DISPATCH_FLAG or KEYCODE_ESCAPE,
    ),
)

private fun Int.toSmaliHex(): String =
    if (this < 0) "-0x${(-this.toLong()).toString(16)}" else "0x${this.toString(16)}"

private fun String.escapeSmali(): String =
    replace("\\", "\\\\").replace("\"", "\\\"")

@Suppress("unused")
val extraLongPressShortcutsPatch = patch(
    name = "Extra Long-Press Editing Shortcuts",
    description = "Adds Doc Start (B), Doc End (E), Tab (T), Formatted Paste (F), Escape (Q), Home (H), Forward Delete (D), and switches V to Paste as Plain Text.",
    default = true,
) {
    compatibleWith(
        Compatibility(
            name = "Gboard",
            packageName = GBOARD_PACKAGE,
        ),
    )

    finalize {
        val quickActionClass = runCatching { mutableClassDefBy(QUICK_ACTION_CLASS) }.getOrNull()
            ?: return@finalize
        val policyClass = runCatching { mutableClassDefBy(POLICY_CLASS) }.getOrNull()
            ?: return@finalize
        val placementClass = runCatching { mutableClassDefBy(PLACEMENT_CLASS) }.getOrNull()
            ?: return@finalize
        val reflectionHandlesClass = runCatching { mutableClassDefBy(REFLECTION_HANDLES_CLASS) }.getOrNull()
            ?: return@finalize
        val editorActionsClass = runCatching { mutableClassDefBy(EDITOR_ACTIONS_CLASS) }.getOrNull()
            ?: return@finalize

        // 1. Add a public constructor to QuickAction that accepts a custom label and dispatch ID.
        val customQuickActionCtor = ImmutableMethod(
            QUICK_ACTION_CLASS,
            "<init>",
            listOf(
                ImmutableMethodParameter("I", null, "actionCode"),
                ImmutableMethodParameter("I", null, "iconResId"),
                ImmutableMethodParameter("Ljava/lang/String;", null, "label"),
                ImmutableMethodParameter("I", null, "contextMenuActionId"),
            ),
            "V",
            AccessFlags.PUBLIC.value or AccessFlags.CONSTRUCTOR.value,
            null,
            null,
            MutableMethodImplementation(6),
        ).toMutable().apply {
            addInstructions(
                0,
                """
                invoke-direct { p0 }, Ljava/lang/Object;-><init>()V
                iput p1, p0, $QUICK_ACTION_CLASS->actionCode:I
                iput p2, p0, $QUICK_ACTION_CLASS->iconResId:I
                iput-object p3, p0, $QUICK_ACTION_CLASS->debugName:Ljava/lang/String;
                iput p4, p0, $QUICK_ACTION_CLASS->contextMenuActionId:I
                const/4 v0, 0x0
                iput-object v0, p0, $QUICK_ACTION_CLASS->shortcut:$SHORTCUT_CLASS
                return-void
                """.trimIndent(),
            )
        }
        quickActionClass.methods.add(customQuickActionCtor)

        // 2. Add resolveCustom(String) to GboardLongPressQuickActionsPolicy and hook resolve(int, String).
        val resolveCustomSmali = buildString {
            appendLine("if-eqz p0, :return_null")
            EXTRA_SHORTCUTS.forEachIndexed { idx, shortcut ->
                appendLine("const-string v0, \"${shortcut.letter.escapeSmali()}\"")
                appendLine("invoke-virtual { p0, v0 }, Ljava/lang/String;->equalsIgnoreCase(Ljava/lang/String;)Z")
                appendLine("move-result v0")
                appendLine("if-eqz v0, :next_$idx")
                appendLine("new-instance v0, $QUICK_ACTION_CLASS")
                appendLine("const v1, ${shortcut.actionCode.toSmaliHex()}")
                appendLine("const v2, ${shortcut.iconResId.toSmaliHex()}")
                appendLine("const-string v3, \"${shortcut.label.escapeSmali()}\"")
                appendLine("const v4, ${shortcut.dispatchId.toSmaliHex()}")
                appendLine("invoke-direct/range { v0 .. v4 }, $QUICK_ACTION_CLASS-><init>(IILjava/lang/String;I)V")
                appendLine("return-object v0")
                appendLine(":next_$idx")
            }
            appendLine(":return_null")
            appendLine("const/4 v0, 0x0")
            appendLine("return-object v0")
        }.trimEnd()

        val resolveCustomMethod = ImmutableMethod(
            POLICY_CLASS,
            "resolveCustom",
            listOf(ImmutableMethodParameter("Ljava/lang/String;", null, "pressText")),
            QUICK_ACTION_CLASS,
            AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
            null,
            null,
            MutableMethodImplementation(6),
        ).toMutable().apply {
            addInstructions(0, resolveCustomSmali)
        }
        policyClass.methods.add(resolveCustomMethod)

        val resolveMethod = policyClass.methods.firstOrNull {
            it.name == "resolve" && it.parameterTypes == listOf("I", "Ljava/lang/String;")
        } ?: return@finalize

        resolveMethod.addInstructions(
            0,
            """
            invoke-static { p1 }, $POLICY_CLASS->resolveCustom(Ljava/lang/String;)$QUICK_ACTION_CLASS
            move-result-object v0
            if-eqz v0, :original_resolve
            return-object v0
            :original_resolve
            """.trimIndent(),
        )

        // 3. Add applyCustomLabel(...) to GboardLongPressShortcutPlacement and hook insertLongPressAction(...).
        val applyCustomLabelMethod = ImmutableMethod(
            PLACEMENT_CLASS,
            "applyCustomLabel",
            listOf(
                ImmutableMethodParameter("[Ljava/lang/String;", null, "labels"),
                ImmutableMethodParameter(QUICK_ACTION_CLASS, null, "action"),
                ImmutableMethodParameter("Z", null, "first"),
            ),
            "[Ljava/lang/String;",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            null,
            null,
            MutableMethodImplementation(5),
        ).toMutable().apply {
            addInstructions(
                0,
                """
                if-eqz p0, :done
                if-eqz p1, :done
                iget v0, p1, $QUICK_ACTION_CLASS->iconResId:I
                if-nez v0, :done
                iget-object v0, p1, $QUICK_ACTION_CLASS->debugName:Ljava/lang/String;
                if-eqz v0, :done
                array-length v1, p0
                if-lez v1, :done
                if-eqz p2, :last_slot
                const/4 v1, 0x0
                goto :store_label
                :last_slot
                add-int/lit8 v1, v1, -0x1
                :store_label
                aput-object v0, p0, v1
                :done
                return-object p0
                """.trimIndent(),
            )
        }
        placementClass.methods.add(applyCustomLabelMethod)

        val insertMethod = reflectionHandlesClass.methods.firstOrNull {
            it.name == "insertLongPressAction"
        } ?: return@finalize

        val insertInstructions = insertMethod.implementation?.instructions ?: return@finalize
        val labelsCallIndex = insertInstructions.indexOfFirst { instruction ->
            val ref = (instruction as? ReferenceInstruction)?.reference as? MethodReference
            ref?.definingClass == PLACEMENT_CLASS && ref.name == "labels"
        }
        if (labelsCallIndex >= 0 && labelsCallIndex + 1 < insertInstructions.size) {
            val moveResultInstruction = insertInstructions[labelsCallIndex + 1] as? OneRegisterInstruction
            if (moveResultInstruction != null) {
                val resultReg = moveResultInstruction.registerA
                insertMethod.addInstructions(
                    labelsCallIndex + 2,
                    """
                    invoke-static { v$resultReg, p3, p4 }, $PLACEMENT_CLASS->applyCustomLabel([Ljava/lang/String;${QUICK_ACTION_CLASS}Z)[Ljava/lang/String;
                    move-result-object v$resultReg
                    """.trimIndent(),
                )
            }
        }

        // 4. Add performSpecialAction(...) to GboardEditorActions for Tab, Doc Start, and Doc End.
        val performSpecialActionMethod = ImmutableMethod(
            EDITOR_ACTIONS_CLASS,
            "performSpecialAction",
            listOf(
                ImmutableMethodParameter(INPUT_CONNECTION_TYPE, null, "connection"),
                ImmutableMethodParameter("I", null, "actionId"),
                ImmutableMethodParameter(BOOLEAN_SUPPLIER_TYPE, null, "isCurrentEditor"),
            ),
            "Z",
            AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
            null,
            null,
            MutableMethodImplementation(6),
        ).toMutable().apply {
            addInstructions(
                0,
                """
                if-nez p0, :has_connection
                const/4 v0, 0x0
                return v0

                :has_connection
                const v0, ${SPECIAL_INSERT_TAB.toSmaliHex()}
                if-ne p1, v0, :check_doc_start
                const/16 v0, 0x9
                invoke-static { v0 }, Ljava/lang/String;->valueOf(C)Ljava/lang/String;
                move-result-object v0
                const/4 v1, 0x1
                invoke-interface { p0, v0, v1 }, Landroid/view/inputmethod/InputConnection;->commitText(Ljava/lang/CharSequence;I)Z
                move-result v0
                return v0

                :check_doc_start
                const v0, ${SPECIAL_DOC_START.toSmaliHex()}
                if-ne p1, v0, :check_doc_end
                const/4 v0, 0x0
                invoke-interface { p0, v0, v0 }, Landroid/view/inputmethod/InputConnection;->setSelection(II)Z
                move-result v0
                return v0

                :check_doc_end
                const v0, ${SPECIAL_DOC_END.toSmaliHex()}
                if-ne p1, v0, :unknown_action
                new-instance v0, Landroid/view/inputmethod/ExtractedTextRequest;
                invoke-direct { v0 }, Landroid/view/inputmethod/ExtractedTextRequest;-><init>()V
                const/4 v1, 0x0
                invoke-interface { p0, v0, v1 }, Landroid/view/inputmethod/InputConnection;->getExtractedText(Landroid/view/inputmethod/ExtractedTextRequest;I)Landroid/view/inputmethod/ExtractedText;
                move-result-object v0
                if-eqz v0, :doc_end_fallback
                iget-object v0, v0, Landroid/view/inputmethod/ExtractedText;->text:Ljava/lang/CharSequence;
                if-eqz v0, :doc_end_fallback
                invoke-interface { v0 }, Ljava/lang/CharSequence;->length()I
                move-result v0
                invoke-interface { p0, v0, v0 }, Landroid/view/inputmethod/InputConnection;->setSelection(II)Z
                move-result v0
                return v0

                :doc_end_fallback
                const/16 v0, 0x7b
                invoke-static { p0, v0, p2 }, $EDITOR_ACTIONS_CLASS->sendKey(${INPUT_CONNECTION_TYPE}I${BOOLEAN_SUPPLIER_TYPE})Z
                move-result v0
                return v0

                :unknown_action
                const/4 v0, 0x0
                return v0
                """.trimIndent(),
            )
        }
        editorActionsClass.methods.add(performSpecialActionMethod)

        // 5. Route KEY_EVENT_DISPATCH_FLAG and SPECIAL_ACTION_FLAG inside both perform() overloads.
        val imsPerformMethod = editorActionsClass.methods.firstOrNull { method ->
            method.name == "perform" &&
                method.parameterTypes == listOf(IMS_TYPE, "I", "Z", BOOLEAN_SUPPLIER_TYPE)
        }
        imsPerformMethod?.addInstructions(
            0,
            """
            const/high16 v0, ${KEY_EVENT_DISPATCH_FLAG.toSmaliHex()}
            and-int v0, p1, v0
            if-eqz v0, :check_special
            const/high16 v0, ${KEY_EVENT_DISPATCH_FLAG.toSmaliHex()}
            xor-int v0, p1, v0
            invoke-static { p0, v0, p3 }, $EDITOR_ACTIONS_CLASS->sendKey(${IMS_TYPE}I${BOOLEAN_SUPPLIER_TYPE})Z
            move-result v0
            return v0
            :check_special
            const/high16 v0, ${SPECIAL_ACTION_FLAG.toSmaliHex()}
            and-int v0, p1, v0
            if-eqz v0, :original_perform
            if-nez p0, :get_ic
            const/4 v0, 0x0
            return v0
            :get_ic
            invoke-virtual { p0 }, Landroid/inputmethodservice/InputMethodService;->getCurrentInputConnection()Landroid/view/inputmethod/InputConnection;
            move-result-object v0
            invoke-static { v0, p1, p3 }, $EDITOR_ACTIONS_CLASS->performSpecialAction(${INPUT_CONNECTION_TYPE}I${BOOLEAN_SUPPLIER_TYPE})Z
            move-result v0
            return v0
            :original_perform
            """.trimIndent(),
        )

        val icPerformMethod = editorActionsClass.methods.firstOrNull { method ->
            method.name == "perform" &&
                method.parameterTypes == listOf(INPUT_CONNECTION_TYPE, "I", "Z", BOOLEAN_SUPPLIER_TYPE)
        }
        icPerformMethod?.addInstructions(
            0,
            """
            const/high16 v0, ${KEY_EVENT_DISPATCH_FLAG.toSmaliHex()}
            and-int v0, p1, v0
            if-eqz v0, :check_special
            const/high16 v0, ${KEY_EVENT_DISPATCH_FLAG.toSmaliHex()}
            xor-int v0, p1, v0
            invoke-static { p0, v0, p3 }, $EDITOR_ACTIONS_CLASS->sendKey(${INPUT_CONNECTION_TYPE}I${BOOLEAN_SUPPLIER_TYPE})Z
            move-result v0
            return v0
            :check_special
            const/high16 v0, ${SPECIAL_ACTION_FLAG.toSmaliHex()}
            and-int v0, p1, v0
            if-eqz v0, :original_perform
            invoke-static { p0, p1, p3 }, $EDITOR_ACTIONS_CLASS->performSpecialAction(${INPUT_CONNECTION_TYPE}I${BOOLEAN_SUPPLIER_TYPE})Z
            move-result v0
            return v0
            :original_perform
            """.trimIndent(),
        )
    }
}
