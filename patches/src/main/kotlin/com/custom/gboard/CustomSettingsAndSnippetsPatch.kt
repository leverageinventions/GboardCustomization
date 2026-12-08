package com.custom.gboard

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.Opcode
import org.w3c.dom.Element

private const val GBOARD_PACKAGE = "com.google.android.inputmethod.latin"
private const val CUSTOM_SETTINGS_HELPER =
    "Lcom/custom/gboard/extension/CustomSettingsHelper;"

private const val SETTINGS_ACTIVITY_FQCN =
    "dev.jason.gboardpatches.extension.settings.GboardPatchesSettingsActivity"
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

private const val PATCHES_ENTRY_KEY = "gboard_patches_entry"
private const val CUSTOM_ENTRY_KEY = "gboard_custom_settings_entry"
private const val CUSTOM_ENTRY_TITLE = "Customization"
private const val CUSTOM_OPEN_ACTION = "com.custom.gboard.OPEN_CUSTOMIZATION"

private val GBOARD_SETTINGS_XML_PATHS = listOf(
    "res/xml/settings.xml",
    "res/xml/settings_legacy.xml",
)

private val customSettingsRootEntryResourcePatch = resourcePatch {
    finalize {
        for (xmlPath in GBOARD_SETTINGS_XML_PATHS) {
            runCatching {
                document(xmlPath).use { doc ->
                    val root = doc.documentElement ?: return@use
                    val allElements = collectElements(root)

                    // Avoid duplicating the entry if already injected.
                    if (allElements.any { it.getAttribute("android:key") == CUSTOM_ENTRY_KEY }) {
                        return@use
                    }

                    // Prefer cloning Jason's native Patches entry (inherits exact tag & star icon).
                    val templateEntry =
                        allElements.firstOrNull { it.getAttribute("android:key") == PATCHES_ENTRY_KEY }
                            ?: allElements.firstOrNull {
                                it.tagName.contains("RateUs", ignoreCase = true) ||
                                    it.getAttribute("android:key").contains("rate", ignoreCase = true)
                            }
                            ?: return@use

                    val customEntry = templateEntry.cloneNode(false) as Element
                    customEntry.setAttribute("android:key", CUSTOM_ENTRY_KEY)
                    customEntry.setAttribute("android:title", CUSTOM_ENTRY_TITLE)
                    customEntry.setAttribute("android:persistent", "false")
                    customEntry.setAttribute("android:selectable", "true")
                    customEntry.removeAttribute("android:summary")

                    val intentElement = doc.createElement("intent")
                    intentElement.setAttribute("android:action", CUSTOM_OPEN_ACTION)
                    intentElement.setAttribute("android:targetPackage", GBOARD_PACKAGE)
                    intentElement.setAttribute("android:targetClass", SETTINGS_ACTIVITY_FQCN)
                    customEntry.appendChild(intentElement)

                    val parent = templateEntry.parentNode ?: root
                    val nextSibling = templateEntry.nextSibling
                    if (nextSibling != null) {
                        parent.insertBefore(customEntry, nextSibling)
                    } else {
                        parent.appendChild(customEntry)
                    }
                }
            }
        }
    }
}

private fun collectElements(root: Element): List<Element> {
    val result = mutableListOf<Element>()
    val stack = ArrayDeque<Element>()
    stack.add(root)
    while (stack.isNotEmpty()) {
        val current = stack.removeFirst()
        result.add(current)
        val children = current.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child is Element) {
                stack.add(child)
            }
        }
    }
    return result
}

@Suppress("unused")
val customSettingsAndSnippetsPatch = bytecodePatch(
    name = "Custom Settings & Number Snippets",
    description = "Adds a native Customization page in Gboard Settings for private 0-9 number snippets and Gemini API key.",
) {
    compatibleWith(Compatibility(name = "Gboard", packageName = GBOARD_PACKAGE))
    dependsOn(customSettingsRootEntryResourcePatch)
    extendWith("extensions/gboard-custom-actions.mpe")

    finalize {
        // 1. Render full-screen Customization page when GboardPatchesSettingsActivity opens with our action.
        runCatching { mutableClassDefBy(SETTINGS_ACTIVITY_CLASS) }.getOrNull()?.let { settingsClass ->
            settingsClass.methods.firstOrNull { method ->
                method.name == "onCreate" &&
                    method.parameterTypes == listOf("Landroid/os/Bundle;")
            }?.let { onCreateMethod ->
                val instructions = onCreateMethod.implementation?.instructions ?: return@let
                val returnIndices = instructions.mapIndexedNotNull { index, instruction ->
                    if (instruction.opcode == Opcode.RETURN_VOID) index else null
                }.reversed()

                for (index in returnIndices) {
                    onCreateMethod.addInstructions(
                        index,
                        """
                            invoke-static {p0}, $CUSTOM_SETTINGS_HELPER->maybeAttachCustomSettingsPage(Landroid/app/Activity;)V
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
