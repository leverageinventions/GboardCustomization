package com.custom.gboard

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode

private const val GBOARD_PACKAGE = "com.google.android.inputmethod.latin"
private const val SOFT_KEYBOARD_VIEW =
    "Lcom/google/android/libraries/inputmethod/widgets/SoftKeyboardView;"
private const val APP_BAR_LAYOUT =
    "Lcom/google/android/material/appbar/AppBarLayout;"
private const val SWIPE_HELPER =
    "Lcom/custom/gboard/extension/SwipeSelectionHelper;"

private object StartInputViewFingerprint : Fingerprint(
    name = "onStartInputView",
    returnType = "V",
    parameters = listOf("Landroid/view/inputmethod/EditorInfo;", "Z"),
)

@Suppress("unused")
val swipeSelectionPatch = bytecodePatch(
    name = "SwipeSelection",
    description = "Swipe horizontally across the keyboard (including the Emoji panel) to move the cursor linearly, drag from Shift/Delete for granular selection, and keep Emoji Kitchen collapsed at the top of the emoji list.",
) {
    compatibleWith(Compatibility(name = "Gboard", packageName = GBOARD_PACKAGE))
    extendWith("extensions/gboard-custom-actions.mpe")

    execute {
        // 1. Capture active InputMethodService and reset state when the keyboard hides.
        StartInputViewFingerprint.method.addInstructions(
            0,
            """
                invoke-static {p0}, $SWIPE_HELPER->setActiveService(Landroid/inputmethodservice/InputMethodService;)V
            """.trimIndent(),
        )

        mutableClassDefBy(StartInputViewFingerprint.originalClassDef.type)
            .methods
            .firstOrNull { method ->
                method.name == "onWindowHidden" &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == "V"
            }?.addInstructions(
                0,
                """
                    invoke-static {}, $SWIPE_HELPER->resetState()V
                """.trimIndent(),
            )

        // 2. Intercept SoftKeyboardView.dispatchTouchEvent(MotionEvent)Z.
        val softKeyboardViewClass = mutableClassDefBy(SOFT_KEYBOARD_VIEW)
        val dispatchTouchMethod = softKeyboardViewClass.methods.firstOrNull { method ->
            method.name == "dispatchTouchEvent" &&
                method.parameterTypes == listOf("Landroid/view/MotionEvent;") &&
                method.returnType == "Z"
        } ?: error("Could not locate SoftKeyboardView.dispatchTouchEvent(MotionEvent)Z.")

        dispatchTouchMethod.addInstructionsWithLabels(
            0,
            """
                invoke-static {p0, p1}, $SWIPE_HELPER->onDispatchTouchEvent(Landroid/view/ViewGroup;Landroid/view/MotionEvent;)Z
                move-result v0
                if-eqz v0, :swipe_selection_passthrough
                const/4 v0, 0x1
                return v0
                :swipe_selection_passthrough
            """.trimIndent(),
        )

        // 3. Pin Emoji Kitchen AppBarLayout to the top (remove ENTER_ALWAYS) and start collapsed.
        runCatching { mutableClassDefBy(APP_BAR_LAYOUT) }
            .getOrNull()
            ?.methods
            ?.firstOrNull { method ->
                method.name == "onAttachedToWindow" &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == "V"
            }?.let { attachMethod ->
                val impl = attachMethod.implementation ?: return@let
                val invokeOp = if (impl.registerCount >= 16) {
                    "invoke-static/range {p0 .. p0}"
                } else {
                    "invoke-static {p0}"
                }
                impl.instructions
                    .withIndex()
                    .filter { it.value.opcode == Opcode.RETURN_VOID }
                    .map { it.index }
                    .reversed()
                    .forEach { returnIndex ->
                        attachMethod.addInstructions(
                            returnIndex,
                            """
                                $invokeOp, $SWIPE_HELPER->onAppBarAttached(Landroid/view/ViewGroup;)V
                            """.trimIndent(),
                        )
                    }
            }
    }
}
