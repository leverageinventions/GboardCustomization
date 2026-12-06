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

// Text inserted by the Tab (T) shortcut. Change to "\t" for a literal tab character or "    " for 4 spaces.
private const val TAB_TEXT = "    "

// Bit flags used to route custom actions inside GboardEditorActions.perform().
private const val KEY_EVENT_DISPATCH_FLAG = 0x40000000
private const val SPECIAL_ACTION_FLAG = 0x20000000

// Direct InputConnection special action IDs.
private const val SPECIAL_INSERT_TAB = SPECIAL_ACTION_FLAG or 0x1
private const val SPECIAL_DOC_START = SPECIAL_ACTION_FLAG or 0x2
private const val SPECIAL_DOC_END = SPECIAL_ACTION_FLAG or 0x3
private const val SPECIAL_LINE_START = SPECIAL_ACTION_FLAG or 0x4
private const val SPECIAL_LINE_END = SPECIAL_ACTION_FLAG or 0x5
private const val SPECIAL_SELECT_LINE = SPECIAL_ACTION_FLAG or 0x6
private const val SPECIAL_CASE_UPPER = SPECIAL_ACTION_FLAG or 0x7
private const val SPECIAL_CASE_LOWER = SPECIAL_ACTION_FLAG or 0x8
private const val SPECIAL_CASE_CAPITALIZE = SPECIAL_ACTION_FLAG or 0x9

// Android KeyEvent keycodes and ContextMenu IDs.
private const val KEYCODE_ESCAPE = 111
private const val KEYCODE_FORWARD_DEL = 112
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
        label = "|←",
        dispatchId = SPECIAL_LINE_START,
    ),
    ExtraShortcut(
        letter = "j",
        actionCode = -0x27b7,
        label = "→|",
        dispatchId = SPECIAL_LINE_END,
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
        label = "Tab",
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
        label = "Paste",
        dispatchId = CONTEXT_MENU_PASTE,
        iconResId = GBOARD_PASTE_ICON_RES_ID,
    ),
    ExtraShortcut(
        letter = "q",
        actionCode = -0x27b6,
        label = "Esc",
        dispatchId = KEY_EVENT_DISPATCH_FLAG or KEYCODE_ESCAPE,
    ),
    ExtraShortcut(
        letter = "u",
        actionCode = -0x27b8,
        label = "AA",
        dispatchId = SPECIAL_CASE_UPPER,
    ),
    ExtraShortcut(
        letter = "l",
        actionCode = -0x27b9,
        label = "aa",
        dispatchId = SPECIAL_CASE_LOWER,
    ),
    ExtraShortcut(
        letter = "s",
        actionCode = -0x27ba,
        label = "Aa",
        dispatchId = SPECIAL_CASE_CAPITALIZE,
    ),
    ExtraShortcut(
        letter = "k",
        actionCode = -0x27bb,
        label = "|↔|",
        dispatchId = SPECIAL_SELECT_LINE,
    ),
)

private fun Int.toSmaliHex(): String =
    if (this < 0) "-0x${(-this.toLong()).toString(16)}" else "0x${this.toString(16)}"

private fun String.escapeSmali(): String =
    replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\t", "\\t")
        .replace("\n", "\\n")

@Suppress("unused")
val extraLongPressShortcutsPatch = patch(
    name = "Extra Long-Press Editing Shortcuts",
    description = "Adds line/doc navigation, Tab, Escape, Forward Delete, case transforms (U/L/S), line selection (K), formatted Paste (F), and switches V to Paste as Plain Text.",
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

        // 4. Add performLineAction(...) to GboardEditorActions for Line Start, Line End, and Select Line.
        val performLineActionMethod = ImmutableMethod(
            EDITOR_ACTIONS_CLASS,
            "performLineAction",
            listOf(
                ImmutableMethodParameter(INPUT_CONNECTION_TYPE, null, "connection"),
                ImmutableMethodParameter("I", null, "actionId"),
                ImmutableMethodParameter(BOOLEAN_SUPPLIER_TYPE, null, "isCurrentEditor"),
            ),
            "Z",
            AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
            null,
            null,
            MutableMethodImplementation(10),
        ).toMutable().apply {
            addInstructions(
                0,
                """
                if-nez p0, :has_ic
                const/4 v0, 0x0
                return v0

                :has_ic
                new-instance v0, Landroid/view/inputmethod/ExtractedTextRequest;
                invoke-direct { v0 }, Landroid/view/inputmethod/ExtractedTextRequest;-><init>()V
                const/4 v1, 0x0
                invoke-interface { p0, v0, v1 }, Landroid/view/inputmethod/InputConnection;->getExtractedText(Landroid/view/inputmethod/ExtractedTextRequest;I)Landroid/view/inputmethod/ExtractedText;
                move-result-object v0
                if-eqz v0, :fallback
                iget-object v2, v0, Landroid/view/inputmethod/ExtractedText;->text:Ljava/lang/CharSequence;
                if-eqz v2, :fallback

                iget v3, v0, Landroid/view/inputmethod/ExtractedText;->startOffset:I
                iget v4, v0, Landroid/view/inputmethod/ExtractedText;->selectionEnd:I
                invoke-interface { v2 }, Ljava/lang/CharSequence;->toString()Ljava/lang/String;
                move-result-object v2
                invoke-virtual { v2 }, Ljava/lang/String;->length()I
                move-result v1
                if-gez v4, :clamp_high
                const/4 v4, 0x0
                :clamp_high
                if-le v4, v1, :find_bounds
                move v4, v1

                :find_bounds
                add-int/lit8 v0, v4, -0x1
                const/16 v1, 0xa
                invoke-virtual { v2, v1, v0 }, Ljava/lang/String;->lastIndexOf(II)I
                move-result v5
                invoke-virtual { v2, v1, v4 }, Ljava/lang/String;->indexOf(II)I
                move-result v6

                const v0, ${SPECIAL_LINE_START.toSmaliHex()}
                if-ne p1, v0, :check_line_end
                add-int/lit8 v0, v5, 0x1
                add-int/2addr v0, v3
                invoke-interface { p0, v0, v0 }, Landroid/view/inputmethod/InputConnection;->setSelection(II)Z
                move-result v0
                return v0

                :check_line_end
                const v0, ${SPECIAL_LINE_END.toSmaliHex()}
                if-ne p1, v0, :check_select_line
                if-ltz v6, :end_at_len
                move v0, v6
                goto :apply_line_end
                :end_at_len
                invoke-virtual { v2 }, Ljava/lang/String;->length()I
                move-result v0
                :apply_line_end
                add-int/2addr v0, v3
                invoke-interface { p0, v0, v0 }, Landroid/view/inputmethod/InputConnection;->setSelection(II)Z
                move-result v0
                return v0

                :check_select_line
                const v0, ${SPECIAL_SELECT_LINE.toSmaliHex()}
                if-ne p1, v0, :return_false
                if-ltz v5, :sel_start_zero
                move v0, v5
                goto :compute_sel_end
                :sel_start_zero
                const/4 v0, 0x0
                :compute_sel_end
                if-ltz v6, :sel_end_len
                move v1, v6
                goto :apply_select_line
                :sel_end_len
                invoke-virtual { v2 }, Ljava/lang/String;->length()I
                move-result v1
                :apply_select_line
                add-int/2addr v0, v3
                add-int/2addr v1, v3
                invoke-interface { p0, v0, v1 }, Landroid/view/inputmethod/InputConnection;->setSelection(II)Z
                move-result v0
                return v0

                :fallback
                const v0, ${SPECIAL_LINE_START.toSmaliHex()}
                if-ne p1, v0, :fallback_end
                const/16 v0, 0x7a
                invoke-static { p0, v0, p2 }, $EDITOR_ACTIONS_CLASS->sendKey(${INPUT_CONNECTION_TYPE}I${BOOLEAN_SUPPLIER_TYPE})Z
                move-result v0
                return v0

                :fallback_end
                const v0, ${SPECIAL_LINE_END.toSmaliHex()}
                if-ne p1, v0, :return_false
                const/16 v0, 0x7b
                invoke-static { p0, v0, p2 }, $EDITOR_ACTIONS_CLASS->sendKey(${INPUT_CONNECTION_TYPE}I${BOOLEAN_SUPPLIER_TYPE})Z
                move-result v0
                return v0

                :return_false
                const/4 v0, 0x0
                return v0
                """.trimIndent(),
            )
        }
        editorActionsClass.methods.add(performLineActionMethod)

        // 5. Add performCaseAction(...) to GboardEditorActions for Uppercase, Lowercase, and Capitalize.
        val performCaseActionMethod = ImmutableMethod(
            EDITOR_ACTIONS_CLASS,
            "performCaseAction",
            listOf(
                ImmutableMethodParameter(INPUT_CONNECTION_TYPE, null, "connection"),
                ImmutableMethodParameter("I", null, "actionId"),
            ),
            "Z",
            AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
            null,
            null,
            MutableMethodImplementation(12),
        ).toMutable().apply {
            addInstructions(
                0,
                """
                if-nez p0, :has_ic
                const/4 v0, 0x0
                return v0

                :has_ic
                new-instance v0, Landroid/view/inputmethod/ExtractedTextRequest;
                invoke-direct { v0 }, Landroid/view/inputmethod/ExtractedTextRequest;-><init>()V
                const/4 v1, 0x0
                invoke-interface { p0, v0, v1 }, Landroid/view/inputmethod/InputConnection;->getExtractedText(Landroid/view/inputmethod/ExtractedTextRequest;I)Landroid/view/inputmethod/ExtractedText;
                move-result-object v0
                if-eqz v0, :fail
                iget-object v2, v0, Landroid/view/inputmethod/ExtractedText;->text:Ljava/lang/CharSequence;
                if-eqz v2, :fail

                iget v3, v0, Landroid/view/inputmethod/ExtractedText;->startOffset:I
                iget v4, v0, Landroid/view/inputmethod/ExtractedText;->selectionStart:I
                iget v5, v0, Landroid/view/inputmethod/ExtractedText;->selectionEnd:I
                invoke-interface { v2 }, Ljava/lang/CharSequence;->toString()Ljava/lang/String;
                move-result-object v2
                invoke-virtual { v2 }, Ljava/lang/String;->length()I
                move-result v0

                if-gez v4, :clamp_s_hi
                const/4 v4, 0x0
                :clamp_s_hi
                if-le v4, v0, :clamp_e_lo
                move v4, v0
                :clamp_e_lo
                if-gez v5, :clamp_e_hi
                const/4 v5, 0x0
                :clamp_e_hi
                if-le v5, v0, :order_sel
                move v5, v0
                :order_sel
                if-le v4, v5, :sel_ordered
                move v1, v4
                move v4, v5
                move v5, v1
                :sel_ordered
                move v6, v5

                if-ge v4, v5, :find_word
                const/4 v7, 0x1
                goto :transform

                :find_word
                const/4 v7, 0x0
                :scan_left
                if-lez v4, :scan_right
                add-int/lit8 v1, v4, -0x1
                invoke-virtual { v2, v1 }, Ljava/lang/String;->charAt(I)C
                move-result v1
                invoke-static { v1 }, Ljava/lang/Character;->isLetter(C)Z
                move-result v1
                if-eqz v1, :scan_right
                add-int/lit8 v4, v4, -0x1
                goto :scan_left

                :scan_right
                if-ge v5, v0, :check_empty
                invoke-virtual { v2, v5 }, Ljava/lang/String;->charAt(I)C
                move-result v1
                invoke-static { v1 }, Ljava/lang/Character;->isLetter(C)Z
                move-result v1
                if-eqz v1, :check_empty
                add-int/lit8 v5, v5, 0x1
                goto :scan_right

                :check_empty
                if-eq v4, v5, :fail

                :transform
                invoke-virtual { v2, v4, v5 }, Ljava/lang/String;->substring(II)Ljava/lang/String;
                move-result-object v9
                invoke-static {}, Ljava/util/Locale;->getDefault()Ljava/util/Locale;
                move-result-object v8

                const v0, ${SPECIAL_CASE_UPPER.toSmaliHex()}
                if-ne p1, v0, :check_lower
                invoke-virtual { v9, v8 }, Ljava/lang/String;->toUpperCase(Ljava/util/Locale;)Ljava/lang/String;
                move-result-object v9
                goto :apply_change

                :check_lower
                const v0, ${SPECIAL_CASE_LOWER.toSmaliHex()}
                if-ne p1, v0, :do_capitalize
                invoke-virtual { v9, v8 }, Ljava/lang/String;->toLowerCase(Ljava/util/Locale;)Ljava/lang/String;
                move-result-object v9
                goto :apply_change

                :do_capitalize
                invoke-virtual { v9, v8 }, Ljava/lang/String;->toLowerCase(Ljava/util/Locale;)Ljava/lang/String;
                move-result-object v9
                const/4 v0, 0x0
                const/4 v1, 0x1
                invoke-virtual { v9, v0, v1 }, Ljava/lang/String;->substring(II)Ljava/lang/String;
                move-result-object v0
                invoke-virtual { v0, v8 }, Ljava/lang/String;->toUpperCase(Ljava/util/Locale;)Ljava/lang/String;
                move-result-object v0
                invoke-virtual { v9, v1 }, Ljava/lang/String;->substring(I)Ljava/lang/String;
                move-result-object v1
                invoke-virtual { v0, v1 }, Ljava/lang/String;->concat(Ljava/lang/String;)Ljava/lang/String;
                move-result-object v9

                :apply_change
                invoke-interface { p0 }, Landroid/view/inputmethod/InputConnection;->beginBatchEdit()Z
                add-int v0, v3, v4
                add-int v1, v3, v5
                invoke-interface { p0, v0, v1 }, Landroid/view/inputmethod/InputConnection;->setSelection(II)Z
                const/4 v1, 0x1
                invoke-interface { p0, v9, v1 }, Landroid/view/inputmethod/InputConnection;->commitText(Ljava/lang/CharSequence;I)Z
                if-eqz v7, :restore_cursor
                invoke-virtual { v9 }, Ljava/lang/String;->length()I
                move-result v1
                add-int/2addr v1, v0
                invoke-interface { p0, v0, v1 }, Landroid/view/inputmethod/InputConnection;->setSelection(II)Z
                goto :finish_batch

                :restore_cursor
                add-int v0, v3, v6
                invoke-interface { p0, v0, v0 }, Landroid/view/inputmethod/InputConnection;->setSelection(II)Z

                :finish_batch
                invoke-interface { p0 }, Landroid/view/inputmethod/InputConnection;->endBatchEdit()Z
                const/4 v0, 0x1
                return v0

                :fail
                const/4 v0, 0x0
                return v0
                """.trimIndent(),
            )
        }
        editorActionsClass.methods.add(performCaseActionMethod)

        // 6. Add performSpecialAction(...) dispatcher to GboardEditorActions.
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
                const-string v0, "${TAB_TEXT.escapeSmali()}"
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
                if-ne p1, v0, :check_line_actions
                new-instance v0, Landroid/view/inputmethod/ExtractedTextRequest;
                invoke-direct { v0 }, Landroid/view/inputmethod/ExtractedTextRequest;-><init>()V
                const/4 v1, 0x0
                invoke-interface { p0, v0, v1 }, Landroid/view/inputmethod/InputConnection;->getExtractedText(Landroid/view/inputmethod/ExtractedTextRequest;I)Landroid/view/inputmethod/ExtractedText;
                move-result-object v0
                if-eqz v0, :doc_end_fallback
                iget-object v1, v0, Landroid/view/inputmethod/ExtractedText;->text:Ljava/lang/CharSequence;
                if-eqz v1, :doc_end_fallback
                iget v0, v0, Landroid/view/inputmethod/ExtractedText;->startOffset:I
                invoke-interface { v1 }, Ljava/lang/CharSequence;->length()I
                move-result v1
                add-int/2addr v0, v1
                invoke-interface { p0, v0, v0 }, Landroid/view/inputmethod/InputConnection;->setSelection(II)Z
                move-result v0
                return v0

                :doc_end_fallback
                const/16 v0, 0x7b
                invoke-static { p0, v0, p2 }, $EDITOR_ACTIONS_CLASS->sendKey(${INPUT_CONNECTION_TYPE}I${BOOLEAN_SUPPLIER_TYPE})Z
                move-result v0
                return v0

                :check_line_actions
                const v0, ${SPECIAL_LINE_START.toSmaliHex()}
                if-eq p1, v0, :dispatch_line
                const v0, ${SPECIAL_LINE_END.toSmaliHex()}
                if-eq p1, v0, :dispatch_line
                const v0, ${SPECIAL_SELECT_LINE.toSmaliHex()}
                if-eq p1, v0, :dispatch_line
                goto :check_case_actions

                :dispatch_line
                invoke-static { p0, p1, p2 }, $EDITOR_ACTIONS_CLASS->performLineAction(${INPUT_CONNECTION_TYPE}I${BOOLEAN_SUPPLIER_TYPE})Z
                move-result v0
                return v0

                :check_case_actions
                const v0, ${SPECIAL_CASE_UPPER.toSmaliHex()}
                if-eq p1, v0, :dispatch_case
                const v0, ${SPECIAL_CASE_LOWER.toSmaliHex()}
                if-eq p1, v0, :dispatch_case
                const v0, ${SPECIAL_CASE_CAPITALIZE.toSmaliHex()}
                if-eq p1, v0, :dispatch_case
                const/4 v0, 0x0
                return v0

                :dispatch_case
                invoke-static { p0, p1 }, $EDITOR_ACTIONS_CLASS->performCaseAction(${INPUT_CONNECTION_TYPE}I)Z
                move-result v0
                return v0
                """.trimIndent(),
            )
        }
        editorActionsClass.methods.add(performSpecialActionMethod)

        // 7. Route KEY_EVENT_DISPATCH_FLAG and SPECIAL_ACTION_FLAG inside both perform() overloads.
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
