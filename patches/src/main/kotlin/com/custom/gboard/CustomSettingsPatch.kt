package com.custom.gboard

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import org.w3c.dom.Element

private const val GBOARD_PACKAGE = "com.google.android.inputmethod.latin"
private const val CUSTOM_SETTINGS_HELPER =
    "Lcom/custom/gboard/extension/CustomSettingsHelper;"

private const val JASON_EXTENSION_PACKAGE_PREFIX =
    "Ldev/jason/gboardpatches/extension/"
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
private const val CUSTOM_ENTRY_TITLE = "Tweaks"
private const val CUSTOM_OPEN_ACTION = "com.custom.gboard.OPEN_CUSTOMIZATION"

private val GBOARD_SETTINGS_XML_PATHS = listOf(
    "res/xml/settings.xml",
    "res/xml/settings_legacy.xml",
)

private val customSettingsStartInputViewFingerprint = Fingerprint(
    name = "onStartInputView",
    returnType = "V",
    parameters = listOf("Landroid/view/inputmethod/EditorInfo;", "Z"),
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
                        it.getAttribute("android:key") == RATE_US_PREFERENCE_TAG ||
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

    // Match Preferences by key, title, or simple fragment class name (avoiding ".preference." package paths).
    val byAttribute = headerPreferences.firstOrNull { element ->
        val key = element.getAttribute("android:key")
        val title = element.getAttribute("android:title")
        val fragmentSimpleName = element.getAttribute("android:fragment").substringAfterLast('.')
        val looksLikeLanguage = key.contains("language", ignoreCase = true) ||
            title.contains("language", ignoreCase = true) ||
            fragmentSimpleName.contains("language", ignoreCase = true)

        !looksLikeLanguage && (
            key.contains("preference", ignoreCase = true) ||
                title.contains("preference", ignoreCase = true) ||
                fragmentSimpleName.contains("preference", ignoreCase = true)
            )
    }?.getAttribute("android:icon")?.takeIf { it.isNotBlank() }

    if (byAttribute != null) {
        return byAttribute
    }

    // In Gboard's root settings.xml, Languages is index 0 and Preferences (sliders) is index 1.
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

private const val CUSTOM_EXTENSION_PACKAGE_PREFIX = "Lcom/custom/gboard/"
private const val ORIGINAL_FLAG_GETTER_NAME = "morpheOriginalFlagGet"

private val KNOWN_FLAG_ANCHORS = setOf(
    "undo_max_chunk",
    "emoji_picker_columns",
    "enable_grammar_checker",
    "text_clip_item_char_limit",
    "enable_close_proactive_suggestions_access_point",
)

private val EXCLUDED_OBJECT_METHOD_NAMES = setOf(
    "toString",
    "clone",
    "getClass",
    ORIGINAL_FLAG_GETTER_NAME,
)

private val FRAMEWORK_TYPE_PREFIXES = listOf(
    "Ljava/",
    "Landroid/",
    "Landroidx/",
    "Lkotlin/",
    "Lkotlinx/",
)

/**
 * Hooks Jason's flag-family runtime delegates (String flagName, Object stockResult) -> Object.
 * Returns the number of hooked delegate methods. When non-zero, Gboard's obfuscated Flag class
 * is left untouched to preserve full compatibility with GboardFlagFamilyComposer's preflight.
 */
private fun BytecodePatchContext.hookJasonFlagRuntimeDelegates(): Int {
    val targetClassTypes = mutableListOf<String>()
    classDefForEach { cls ->
        if (cls.type.startsWith(JASON_EXTENSION_PACKAGE_PREFIX)) {
            val hasFlagDelegate = cls.methods.any { method ->
                (method.accessFlags and AccessFlags.STATIC.value) != 0 &&
                    method.parameterTypes == listOf("Ljava/lang/String;", "Ljava/lang/Object;") &&
                    method.returnType == "Ljava/lang/Object;" &&
                    method.name.startsWith("apply") &&
                    method.name.endsWith("FlagValue")
            }
            if (hasFlagDelegate) {
                targetClassTypes.add(cls.type)
            }
        }
    }

    var hookedCount = 0
    for (classType in targetClassTypes) {
        val mutableClass = runCatching { mutableClassDefBy(classType) }.getOrNull() ?: continue
        for (method in mutableClass.methods) {
            if ((method.accessFlags and AccessFlags.STATIC.value) != 0 &&
                method.parameterTypes == listOf("Ljava/lang/String;", "Ljava/lang/Object;") &&
                method.returnType == "Ljava/lang/Object;" &&
                method.name.startsWith("apply") &&
                method.name.endsWith("FlagValue")
            ) {
                val impl = method.implementation ?: continue
                val invokeInstruction = if (impl.registerCount <= 16) {
                    "invoke-static { p0, p1 }, $CUSTOM_SETTINGS_HELPER->applyFlagOverride(Ljava/lang/String;Ljava/lang/Object;)Ljava/lang/Object;"
                } else {
                    "invoke-static/range { p0 .. p1 }, $CUSTOM_SETTINGS_HELPER->applyFlagOverride(Ljava/lang/String;Ljava/lang/Object;)Ljava/lang/Object;"
                }
                method.addInstructions(
                    0,
                    """
                        $invokeInstruction
                        move-result-object p1
                    """.trimIndent(),
                )
                hookedCount++
            }
        }
    }
    return hookedCount
}

/**
 * Standalone fallback invoked only when no Jason flag-family delegates are present.
 * Dynamically locates Gboard's concrete Flag implementation by tracing factory calls from
 * known un-obfuscated flag name literals and wraps its value getter without clobbering p0.
 */
private fun BytecodePatchContext.hookDynamicFlagGetterFallback() {
    val candidateFlagTypes = linkedSetOf<String>()

    // 1. Trace return types of flag factory methods invoked right after known flag name literals.
    classDefForEach { cls ->
        if (cls.type.startsWith(JASON_EXTENSION_PACKAGE_PREFIX) ||
            cls.type.startsWith(CUSTOM_EXTENSION_PACKAGE_PREFIX)
        ) {
            return@classDefForEach
        }
        for (method in cls.methods) {
            val instructions = method.implementation?.instructions?.toList() ?: continue
            for (index in instructions.indices) {
                val insn = instructions[index]
                if (insn.opcode != Opcode.CONST_STRING && insn.opcode != Opcode.CONST_STRING_JUMBO) {
                    continue
                }
                val literal = ((insn as? ReferenceInstruction)?.reference as? StringReference)?.string
                    ?: continue
                if (literal !in KNOWN_FLAG_ANCHORS) {
                    continue
                }
                val windowEnd = minOf(instructions.size - 1, index + 8)
                for (probe in (index + 1)..windowEnd) {
                    val ref = (instructions[probe] as? ReferenceInstruction)?.reference as? MethodReference
                        ?: continue
                    if ("Ljava/lang/String;" !in ref.parameterTypes) {
                        continue
                    }
                    val returnType = ref.returnType
                    if (returnType.startsWith("L") &&
                        returnType.endsWith(";") &&
                        FRAMEWORK_TYPE_PREFIXES.none { returnType.startsWith(it) }
                    ) {
                        candidateFlagTypes.add(returnType)
                        break
                    }
                }
            }
        }
    }

    if (candidateFlagTypes.isEmpty()) {
        return
    }

    // 2. Expand abstract/interface hierarchy and collect getter names + concrete Flag classes.
    val expandedFlagTypes = linkedSetOf<String>().apply { addAll(candidateFlagTypes) }
    val interfaceGetterNames = linkedSetOf<String>()
    val concreteFlagClassTypes = linkedSetOf<String>()
    val invalidGetterFlags = AccessFlags.STATIC.value or
        AccessFlags.ABSTRACT.value or
        AccessFlags.NATIVE.value or
        AccessFlags.SYNTHETIC.value or
        AccessFlags.BRIDGE.value

    classDefForEach { cls ->
        val isInterfaceOrAbstract =
            (cls.accessFlags and (AccessFlags.INTERFACE.value or AccessFlags.ABSTRACT.value)) != 0
        if (isInterfaceOrAbstract && (
                cls.type in expandedFlagTypes ||
                    cls.superclass in expandedFlagTypes ||
                    cls.interfaces.any { it in expandedFlagTypes }
                )
        ) {
            expandedFlagTypes.add(cls.type)
            for (method in cls.methods) {
                if ((method.accessFlags and AccessFlags.STATIC.value) == 0 &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == "Ljava/lang/Object;" &&
                    method.name !in EXCLUDED_OBJECT_METHOD_NAMES
                ) {
                    interfaceGetterNames.add(method.name)
                }
            }
        }
    }

    classDefForEach { cls ->
        val isInterfaceOrAbstract =
            (cls.accessFlags and (AccessFlags.INTERFACE.value or AccessFlags.ABSTRACT.value)) != 0
        if (isInterfaceOrAbstract) {
            return@classDefForEach
        }

        val matchesHierarchy = cls.type in expandedFlagTypes ||
            cls.superclass in expandedFlagTypes ||
            cls.interfaces.any { it in expandedFlagTypes }
        if (!matchesHierarchy) {
            return@classDefForEach
        }

        val hasStringField = cls.fields.any { field ->
            (field.accessFlags and AccessFlags.STATIC.value) == 0 &&
                field.type == "Ljava/lang/String;"
        }
        val hasObjectGetter = cls.methods.any { method ->
            (method.accessFlags and invalidGetterFlags) == 0 &&
                method.parameterTypes.isEmpty() &&
                method.returnType == "Ljava/lang/Object;" &&
                method.name !in EXCLUDED_OBJECT_METHOD_NAMES
        }
        if (hasStringField && hasObjectGetter) {
            concreteFlagClassTypes.add(cls.type)
        }
    }

    // 3. Wrap the concrete Flag getter using a private rename delegate so p0 is always safe.
    for (classType in concreteFlagClassTypes) {
        val mutableClass = runCatching { mutableClassDefBy(classType) }.getOrNull() ?: continue
        if (mutableClass.methods.any { it.name == ORIGINAL_FLAG_GETTER_NAME }) {
            continue
        }

        val nameField = resolveFlagNameField(mutableClass) ?: continue
        val getterCandidates = mutableClass.methods.filter { method ->
            (method.accessFlags and invalidGetterFlags) == 0 &&
                method.parameterTypes.isEmpty() &&
                method.returnType == "Ljava/lang/Object;" &&
                method.implementation != null &&
                method.name !in EXCLUDED_OBJECT_METHOD_NAMES
        }

        val getterMethod = getterCandidates.firstOrNull { it.name in interfaceGetterNames }
            ?: getterCandidates.singleOrNull()
            ?: continue

        val originalPrivateFlags = (
            getterMethod.accessFlags and
                (AccessFlags.PUBLIC.value or AccessFlags.PROTECTED.value).inv()
            ) or AccessFlags.PRIVATE.value or AccessFlags.FINAL.value
        val wrapperFlags = getterMethod.accessFlags and AccessFlags.SYNCHRONIZED.value.inv()

        val originalDelegate = ImmutableMethod(
            getterMethod.definingClass,
            ORIGINAL_FLAG_GETTER_NAME,
            getterMethod.parameters,
            getterMethod.returnType,
            originalPrivateFlags,
            getterMethod.annotations,
            getterMethod.hiddenApiRestrictions,
            getterMethod.implementation,
        ).toMutable()

        val wrapperMethod = ImmutableMethod(
            getterMethod.definingClass,
            getterMethod.name,
            emptyList(),
            "Ljava/lang/Object;",
            wrapperFlags,
            null,
            null,
            MutableMethodImplementation(3),
        ).toMutable().apply {
            addInstructions(
                0,
                """
                    invoke-direct { p0 }, ${mutableClass.type}->$ORIGINAL_FLAG_GETTER_NAME()Ljava/lang/Object;
                    move-result-object v0
                    iget-object v1, p0, ${mutableClass.type}->$nameField:Ljava/lang/String;
                    invoke-static { v1, v0 }, $CUSTOM_SETTINGS_HELPER->applyFlagOverride(Ljava/lang/String;Ljava/lang/Object;)Ljava/lang/Object;
                    move-result-object v0
                    return-object v0
                """.trimIndent(),
            )
        }

        if (mutableClass.methods.remove(getterMethod)) {
            mutableClass.methods.add(originalDelegate)
            mutableClass.methods.add(wrapperMethod)
        }
    }
}

private fun resolveFlagNameField(mutableClass: MutableClass): String? {
    for (ctor in mutableClass.methods) {
        if (ctor.name != "<init>" || "Ljava/lang/String;" !in ctor.parameterTypes) {
            continue
        }
        val instructions = ctor.implementation?.instructions ?: continue
        for (insn in instructions) {
            if (insn.opcode != Opcode.IPUT_OBJECT) {
                continue
            }
            val fieldRef = (insn as? ReferenceInstruction)?.reference as? FieldReference ?: continue
            if (fieldRef.definingClass == mutableClass.type && fieldRef.type == "Ljava/lang/String;") {
                return fieldRef.name
            }
        }
    }

    val stringFields = mutableClass.fields.filter { field ->
        (field.accessFlags and AccessFlags.STATIC.value) == 0 &&
            field.type == "Ljava/lang/String;"
    }
    return stringFields.singleOrNull()?.name
}

@Suppress("unused")
val customSettingsPatch = bytecodePatch(
    name = "Customization Settings",
    description = "Adds a native Tweaks settings page in Gboard Settings for all custom patches.",
) {
    compatibleWith(Compatibility(name = "Gboard", packageName = GBOARD_PACKAGE))
    dependsOn(customSettingsRootEntryResourcePatch)
    extendWith("extensions/gboard-custom-actions.mpe")

    execute {
        // Ensure CustomSettingsHelper initializes as soon as Gboard starts an input view.
        runCatching {
            customSettingsStartInputViewFingerprint.method.addInstructions(
                0,
                """
                    invoke-static { p0 }, $CUSTOM_SETTINGS_HELPER->ensureInitialized(Landroid/content/Context;)V
                """.trimIndent(),
            )
        }
    }

    finalize {
        // 1. Attach custom flag overrides via Jason's runtime chain, falling back to dynamic Flag discovery.
        runCatching {
            val jasonHookedCount = hookJasonFlagRuntimeDelegates()
            if (jasonHookedCount == 0) {
                hookDynamicFlagGetterFallback()
            }
        }

        // 2. Attach the native Tweaks page to GboardPatchesSettingsActivity.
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

            // 3. Forward SAF document picker results for Tweaks JSON backup export/import.
            settingsClass.methods.firstOrNull { method ->
                method.name == "onActivityResult" &&
                    method.parameterTypes == listOf("I", "I", "Landroid/content/Intent;") &&
                    method.returnType == "V"
            }?.let { onActivityResultMethod ->
                val impl = onActivityResultMethod.implementation ?: return@let
                val invokeOp = if (impl.registerCount > 16) {
                    "invoke-static/range {p0 .. p3}"
                } else {
                    "invoke-static {p0, p1, p2, p3}"
                }
                onActivityResultMethod.addInstructionsWithLabels(
                    0,
                    """
                        $invokeOp, $CUSTOM_SETTINGS_HELPER->onActivityResult(Landroid/app/Activity;IILandroid/content/Intent;)Z
                        move-result v0
                        if-eqz v0, :custom_settings_activity_result_passthrough
                        return-void
                        :custom_settings_activity_result_passthrough
                    """.trimIndent(),
                )
            }
        }
    }
}
