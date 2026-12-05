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

// High bit marker used to route custom KeyEvent codes through GboardEditorActions.perform() to sendKey().
private const val KEY_EVENT_DISPATCH_FLAG = 0x40000000

// Android KeyEvent keycodes and ContextMenu IDs.
private const val KEYCODE_TAB = 61
private const val KEYCODE_FORWARD_DEL = 112
private const val KEYCODE_MOVE_HOME = 122
private const val KEYCODE_MOVE_END = 123
private const val CONTEXT_MENU_PASTE_AS_PLAIN_TEXT = 0x01020031 // android.R.id.pasteAsPlainText

private data class ExtraShortcut(
    val letter: String,
    val actionCode: Int,
    val label: String,
    val dispatchId: Int,
    val iconResId: Int = 0,
)

/**
 * Editable table of extra long-press shortcuts.
 * Avoid reusing Jason's default letters (a, z, c, x, v, y) and keep each actionCode unique.
 * To add more KeyEvent actions later (e.g. DPAD arrows: 19=UP, 20=DOWN, 21=LEFT, 22=RIGHT),
 * append a new ExtraShortcut entry using (KEY_EVENT_DISPATCH_FLAG or keyCode).
 */
private val EXTRA_SHORTCUTS = listOf(
    ExtraShortcut(
        letter = "h",
        actionCode = -0x27b0,
        label = "⇤",
        dispatchId = KEY_EVENT_DISPATCH_FLAG or KEYCODE_MOVE_HOME,
    ),
    ExtraShortcut(
        letter = "e",
        actionCode = -0x27b1,
        label = "⇥",
        dispatchId = KEY_EVENT_DISPATCH_FLAG or KEYCODE_MOVE_END,
    ),
    ExtraShortcut(
        letter = "t",
        actionCode = -0x27b2,
        label = "↹",
        dispatchId = KEY_EVENT_DISPATCH_FLAG or KEYCODE_TAB,
    ),
    ExtraShortcut(
        letter = "b",
        actionCode = -0x27b3,
        label = "Aa",
        dispatchId = CONTEXT_MENU_PASTE_AS_PLAIN_TEXT,
    ),
    ExtraShortcut(
        letter = "d",
        actionCode = -0x27b4,
        label = "⌦",
        dispatchId = KEY_EVENT_DISPATCH_FLAG or KEYCODE_FORWARD_DEL,
    ),
)

private fun Int.toSmaliHex(): String =
    if (this < 0) "-0x${(-this.toLong()).toString(16)}" else "0x${this.toString(16)}"

private fun String.escapeSmali(): String =
    replace("\\", "\\\\").replace("\"", "\\\"")

@Suppress("unused")
val extraLongPressShortcutsPatch = patch(
    name = "Extra Long-Press Editing Shortcuts",
    description = "Adds Home (H), End (E), Tab (T), Paste as Plain Text (B), and Forward Delete (D) to GboardWu Long-Press Editing Shortcuts.",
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

        // 4. Route KEY_EVENT_DISPATCH_FLAG action IDs in GboardEditorActions.perform() to sendKey().
        listOf(IMS_TYPE, INPUT_CONNECTION_TYPE).forEach { targetType ->
            val performMethod = editorActionsClass.methods.firstOrNull { method ->
                method.name == "perform" &&
                    method.parameterTypes == listOf(targetType, "I", "Z", BOOLEAN_SUPPLIER_TYPE)
            } ?: return@forEach

            performMethod.addInstructions(
                0,
                """
                const/high16 v0, ${KEY_EVENT_DISPATCH_FLAG.toSmaliHex()}
                and-int v0, p1, v0
                if-eqz v0, :original_perform
                const/high16 v0, ${KEY_EVENT_DISPATCH_FLAG.toSmaliHex()}
                xor-int v0, p1, v0
                invoke-static { p0, v0, p3 }, $EDITOR_ACTIONS_CLASS->sendKey(${targetType}I${BOOLEAN_SUPPLIER_TYPE})Z
                move-result v0
                return v0
                :original_perform
                """.trimIndent(),
            )
        }
    }
}
