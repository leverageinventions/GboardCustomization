package com.custom.gboard

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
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

private const val HEADER_PREFERENCE_TAG =
    "com.google.android.libraries.inputmethod.settings.widget.HeaderPreference"
private const val RATE_US_PREFERENCE_TAG =
    "com.google.android.libraries.inputmethod.rateus.RateUsPreference"
private const val FOOTER_PREFERENCE_TAG =
    "com.android.settingslib.widget.FooterPreference"
private const val PREFERENCE_CATEGORY_TAG =
    "androidx.preference.PreferenceCategory"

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

                    if (allElements.any { it.getAttribute("android:key") == CUSTOM_ENTRY_KEY }) {
                        return@use
                    }

                    val directChildren = directChildElements(root)
                    val targetCategory = directChildren.lastOrNull { it.tagName == PREFERENCE_CATEGORY_TAG }
                    val footerPreference = directChildren.firstOrNull { it.tagName == FOOTER_PREFERENCE_TAG }
                    val patchesEntry = allElements.firstOrNull {
                        it.getAttribute("android:key") == PATCHES_ENTRY_KEY
                    }
                    val rateUsPreference = allElements.firstOrNull {
                        it.tagName == RATE_US_PREFERENCE_TAG
                    }

                    // Always create a clean HeaderPreference (never clone RateUsPreference).
                    val customEntry = doc.createElement(HEADER_PREFERENCE_TAG)
                    customEntry.setAttribute("android:key", CUSTOM_ENTRY_KEY)
                    customEntry.setAttribute("android:title", CUSTOM_ENTRY_TITLE)
                    customEntry.setAttribute("android:persistent", "false")
                    customEntry.setAttribute("android:selectable", "true")

                    val entryIcon = resolvePreferencesIcon(allElements, patchesEntry, rateUsPreference)
                    if (entryIcon != null) {
                        customEntry.setAttribute("android:icon", entryIcon)
                    }

                    val intentElement = doc.createElement("intent")
                    intentElement.setAttribute("android:action", CUSTOM_OPEN_ACTION)
                    intentElement.setAttribute("android:targetPackage", GBOARD_PACKAGE)
                    intentElement.setAttribute("android:targetClass", SETTINGS_ACTIVITY_FQCN)
                    customEntry.appendChild(intentElement)

                    // Place right above Patches (or at the end of the settings list before Patches runs).
                    when {
                        patchesEntry != null && patchesEntry.parentNode != null -> {
                            patchesEntry.parentNode.insertBefore(customEntry, patchesEntry)
                        }
                        targetCategory != null -> {
                            targetCategory.appendChild(customEntry)
                        }
                        footerPreference != null -> {
                            root.insertBefore(customEntry, footerPreference)
                        }
                        else -> {
                            root.appendChild(customEntry)
                        }
                    }
                }
            }
        }
    }
}

private fun resolvePreferencesIcon(
    allElements: List<Element>,
    patchesEntry: Element?,
    rateUsPreference: Element?,
): String? {
    val headerPreferences = allElements.filter { element ->
        element.tagName == HEADER_PREFERENCE_TAG &&
            element.getAttribute("android:key") != PATCHES_ENTRY_KEY &&
            element.getAttribute("android:key") != CUSTOM_ENTRY_KEY &&
            element.getAttribute("android:icon").isNotBlank()
    }

    val byAttribute = headerPreferences.firstOrNull { element ->
        element.getAttribute("android:key").contains("preference", ignoreCase = true) ||
            element.getAttribute("android:title").contains("preference", ignoreCase = true) ||
            element.getAttribute("android:fragment").contains("preference", ignoreCase = true)
    }?.getAttribute("android:icon")?.takeIf { it.isNotBlank() }

    if (byAttribute != null) {
        return byAttribute
    }

    // In Gboard's root settings.xml, Languages is index 0 and Preferences is index 1.
    val byPosition = headerPreferences.getOrNull(1)
        ?.getAttribute("android:icon")
        ?.takeIf { it.isNotBlank() }

    if (byPosition != null) {
        return byPosition
    }

    return patchesEntry?.getAttribute("android:icon")?.takeIf { it.isNotBlank() }
        ?: rateUsPreference?.getAttribute("android:icon")?.takeIf { it.isNotBlank() }
}

private fun directChildElements(parent: Element): List<Element> {
    val result = mutableListOf<Element>()
    val children = parent.childNodes
    for (i in 0 until children.length) {
        val child = children.item(i)
        if (child is Element) {
            result.add(child)
        }
    }
    return result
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
val customSettingsPatch = bytecodePatch(
    name = "Customization Settings",
    description = "Adds a native Customization settings page in Gboard Settings for all custom patches.",
) {
    compatibleWith(Compatibility(name = "Gboard", packageName = GBOARD_PACKAGE))
    dependsOn(customSettingsRootEntryResourcePatch)
    extendWith("extensions/gboard-custom-actions.mpe")

    finalize {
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
    }
}
