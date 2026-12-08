package com.custom.gboard

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode

private const val GBOARD_PACKAGE = "com.google.android.inputmethod.latin"
private const val CUSTOM_SETTINGS_HELPER =
    "Lcom/custom/gboard/extension/CustomSettingsHelper;"

private const val SETTINGS_ACTIVITY_CLASS =
    "Ldev/jason/gboardpatches/extension/settings/GboardPatchesSettingsActivity;"
private const val POLICY_CLASS =
    "Ldev/jason/gboardpatches/extension/longpressquickactions/GboardLongPressQuickActionsPolicy;"
private const val QUICK_ACTION_CLASS =
    "Ldev/jason/gboardpatches/extension/longpressquickactions/GboardLongPressQuickActionsPolicy\$QuickAction;"
private const val RUNTIME_CLASS =
    "Ldev/jason/gboardpatches/extension/longpressquickactions/GboardLongPressQuickActionsRuntime;"
private const val EDITOR_ACTIONS_CLASS =
    "Ldev/jason/gboardpatches/extension/core/input/GboardEditorActions;"

@Suppress("unused")
val customSettingsAndSnippetsPatch = bytecodePatch(
    name = "Custom Settings & Number Snippets",
    description = "Adds a single-page Gboard Customization settings dialog for private 0-9 number key snippets and Gemini API key.",
) {
    compatibleWith(Compatibility(name = "Gboard", packageName = GBOARD_PACKAGE))
    extendWith("extensions/gboard-custom-actions.mpe")

    finalize {
        // 1. Hook GboardPatchesSettingsActivity to add a single entry card on the root Patches screen.
        runCatching { mutableClassDefBy(SETTINGS_ACTIVITY_CLASS) }.getOrNull()?.let { settingsClass ->
            settingsClass.methods.firstOrNull { it.name == "buildRootScreen" }?.addInstructions(
                0,
                """
                    const/4 v0, 0x1
                    invoke-static {v0}, $CUSTOM_SETTINGS_HELPER->setRootScreen(Z)V
                """.trimIndent(),
            )

            settingsClass.methods.firstOrNull { it.name == "openFeature" }?.addInstructions(
                0,
                """
                    const/4 v0, 0x0
                    invoke-static {v0}, $CUSTOM_SETTINGS_HELPER->setRootScreen(Z)V
                """.trimIndent(),
            )

            settingsClass.methods.firstOrNull { it.name == "applyScreen" }?.let { applyMethod ->
                val instructions = applyMethod.implementation?.instructions ?: return@let
                val returnIndices = instructions.mapIndexedNotNull { index, instruction ->
                    if (instruction.opcode == Opcode.RETURN_VOID) index else null
                }.reversed()

                for (index in returnIndices) {
                    applyMethod.addInstructions(
                        index,
                        """
                            invoke-static {p0}, $CUSTOM_SETTINGS_HELPER->maybeInjectSettingsCard(Landroid/app/Activity;)V
                        """.trimIndent(),
                    )
                }
            }
        }

        // 2. Ensure preferences cache initializes before quick-action key metadata binding.
        runCatching { mutableClassDefBy(RUNTIME_CLASS) }.getOrNull()?.let { runtimeClass ->
            runtimeClass.methods.firstOrNull { method ->
                method.name == "maybePatchMetadata" && method.parameterTypes.size == 2
            }?.addInstructions(
                0,
                """
                    invoke-static {p1}, $CUSTOM_SETTINGS_HELPER->ensureInitializedFromView(Landroid/view/View;)V
                """.trimIndent(),
            )
        }

        // 3. Inject 0-9 digit snippet actions into GboardLongPressQuickActionsPolicy.resolve(int, String).
        runCatching { mutableClassDefBy(POLICY_CLASS) }.getOrNull()?.let { policyClass ->
            policyClass.methods.firstOrNull { method ->
                method.name == "resolve" &&
                    method.parameterTypes == listOf("I", "Ljava/lang/String;")
            }?.addInstructionsWithLabels(
                0,
                """
                    invoke-static {p1}, $CUSTOM_SETTINGS_HELPER->resolveDigitQuickAction(Ljava/lang/String;)Ljava/lang/Object;
                    move-result-object v0
                    if-eqz v0, :custom_digit_skip
                    check-cast v0, $QUICK_ACTION_CLASS
                    return-object v0
                    :custom_digit_skip
                """.trimIndent(),
            )
        }

        // 4. Intercept digit snippet action codes in GboardEditorActions.perform(InputMethodService, int, ...).
        runCatching { mutableClassDefBy(EDITOR_ACTIONS_CLASS) }.getOrNull()?.let { editorClass ->
            editorClass.methods.firstOrNull { method ->
                method.name == "perform" &&
                    method.parameterTypes.size >= 2 &&
                    method.parameterTypes[0] == "Landroid/inputmethodservice/InputMethodService;" &&
                    method.parameterTypes[1] == "I"
            }?.addInstructionsWithLabels(
                0,
                """
                    invoke-static {p0, p1}, $CUSTOM_SETTINGS_HELPER->maybePerformDigitSnippet(Landroid/inputmethodservice/InputMethodService;I)Z
                    move-result v0
                    if-eqz v0, :custom_digit_perform_skip
                    const/4 v0, 0x1
                    return v0
                    :custom_digit_perform_skip
                """.trimIndent(),
            )
        }
    }
}
