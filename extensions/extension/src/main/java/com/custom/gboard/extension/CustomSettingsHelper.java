package com.custom.gboard.extension;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.inputmethodservice.InputMethodService;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputConnection;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import org.json.JSONObject;

public final class CustomSettingsHelper {

    /**************************************************************************
     *                        CONSTANTS & STORAGE KEYS                        *
     **************************************************************************/

    private static final String PREFS_NAME = "gboard_customization_prefs";
    private static final String KEY_SNIPPET_PREFIX = "digit_snippet_";
    private static final String KEY_GEMINI_API_KEY = "gemini_api_key";
    private static final String SETTINGS_CARD_TAG = "gboard_custom_settings_card";

    // Unique negative action codes for digit snippets 0..9 (-0x27f0 .. -0x27f9).
    private static final int DIGIT_ACTION_BASE = -0x27f0;
    private static final int PASTE_ICON_RES_ID = 0x7f08042e;

    private static final String QUICK_ACTION_CLASS =
            "dev.jason.gboardpatches.extension.longpressquickactions.GboardLongPressQuickActionsPolicy$QuickAction";
    private static final String SHORTCUT_ENUM_CLASS =
            "dev.jason.gboardpatches.extension.editingaccesspoints.GboardEditingShortcutPolicy$Shortcut";

    /**************************************************************************
     *                          IN-MEMORY CACHE                               *
     **************************************************************************/

    private static volatile Context appContext = null;
    private static volatile boolean cacheLoaded = false;
    private static volatile boolean isRootSettingsScreen = true;

    private static final String[] cachedSnippets = new String[10];
    private static volatile String cachedGeminiApiKey = "";
    private static final Object[] cachedQuickActions = new Object[10];

    private CustomSettingsHelper() {
    }

    /**************************************************************************
     *                     INITIALIZATION & DATA ACCESS                       *
     **************************************************************************/

    public static void ensureInitializedFromView(View view) {
        if (view != null) {
            ensureInitialized(view.getContext());
        }
    }

    public static void ensureInitialized(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        if (appContext == null) {
            appContext = app;
        }
        if (!cacheLoaded) {
            reloadCache(app);
        }
    }

    private static synchronized void reloadCache(Context context) {
        if (context == null) {
            return;
        }
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        for (int i = 0; i < 10; i++) {
            String value = prefs.getString(KEY_SNIPPET_PREFIX + i, "");
            cachedSnippets[i] = value != null ? value : "";
        }
        String apiKey = prefs.getString(KEY_GEMINI_API_KEY, "");
        cachedGeminiApiKey = apiKey != null ? apiKey : "";
        cacheLoaded = true;
    }

    public static String getSnippet(int digit) {
        if (digit < 0 || digit > 9) {
            return "";
        }
        if (!cacheLoaded && appContext != null) {
            reloadCache(appContext);
        }
        String value = cachedSnippets[digit];
        return value != null ? value : "";
    }

    public static String getGeminiApiKey() {
        if (!cacheLoaded && appContext != null) {
            reloadCache(appContext);
        }
        return cachedGeminiApiKey != null ? cachedGeminiApiKey : "";
    }

    private static synchronized void saveAll(Context context, String[] snippets, String apiKey) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        appContext = app;

        SharedPreferences.Editor editor =
                app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit();
        for (int i = 0; i < 10; i++) {
            String value = (snippets != null && i < snippets.length && snippets[i] != null)
                    ? snippets[i]
                    : "";
            cachedSnippets[i] = value;
            editor.putString(KEY_SNIPPET_PREFIX + i, value);
        }
        String safeKey = apiKey != null ? apiKey.trim() : "";
        cachedGeminiApiKey = safeKey;
        editor.putString(KEY_GEMINI_API_KEY, safeKey);
        editor.apply();
        cacheLoaded = true;
    }

    /**************************************************************************
     *                   DIGIT SNIPPET POLICY & EXECUTION                     *
     **************************************************************************/

    public static Object resolveDigitQuickAction(String pressText) {
        if (pressText == null || pressText.length() != 1) {
            return null;
        }
        char c = pressText.charAt(0);
        if (c < '0' || c > '9') {
            return null;
        }
        int digit = c - '0';
        String snippet = getSnippet(digit);
        if (snippet.isEmpty()) {
            return null;
        }
        return getOrCreateQuickAction(digit);
    }

    public static boolean maybePerformDigitSnippet(InputMethodService service, int actionCode) {
        int digit = DIGIT_ACTION_BASE - actionCode;
        if (digit < 0 || digit > 9) {
            return false;
        }
        if (service != null) {
            ensureInitialized(service);
        }
        String snippet = getSnippet(digit);
        if (snippet.isEmpty()) {
            return true;
        }
        InputConnection connection = service != null ? service.getCurrentInputConnection() : null;
        if (connection == null) {
            return true;
        }
        try {
            connection.commitText(snippet, 1);
        } catch (Throwable ignored) {
            // Ignore IPC errors from disconnected editors.
        }
        return true;
    }

    private static synchronized Object getOrCreateQuickAction(int digit) {
        if (cachedQuickActions[digit] != null) {
            return cachedQuickActions[digit];
        }
        try {
            Class<?> quickActionClass = Class.forName(QUICK_ACTION_CLASS);
            Class<?> shortcutEnumClass = Class.forName(SHORTCUT_ENUM_CLASS);

            @SuppressWarnings({"unchecked", "rawtypes"})
            Object pasteShortcut = Enum.valueOf((Class<? extends Enum>) shortcutEnumClass, "PASTE");

            Constructor<?> ctor = quickActionClass.getDeclaredConstructor(
                    int.class, int.class, shortcutEnumClass, boolean.class);
            ctor.setAccessible(true);

            int code = DIGIT_ACTION_BASE - digit;
            Object instance = ctor.newInstance(code, PASTE_ICON_RES_ID, pasteShortcut, true);

            Field contextMenuField = quickActionClass.getDeclaredField("contextMenuActionId");
            contextMenuField.setAccessible(true);
            contextMenuField.setInt(instance, code);

            Field debugNameField = quickActionClass.getDeclaredField("debugName");
            debugNameField.setAccessible(true);
            debugNameField.set(instance, "CUSTOM_SNIPPET_" + digit);

            cachedQuickActions[digit] = instance;
            return instance;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**************************************************************************
     *                    SETTINGS SCREEN ENTRY INJECTION                     *
     **************************************************************************/

    public static void setRootScreen(boolean isRoot) {
        isRootSettingsScreen = isRoot;
    }

    public static void maybeInjectSettingsCard(Activity activity) {
        if (activity == null || !isRootSettingsScreen) {
            return;
        }
        ensureInitialized(activity);

        View contentRoot = activity.findViewById(android.R.id.content);
        if (!(contentRoot instanceof ViewGroup)) {
            return;
        }

        LinearLayout panelContainer = findSettingsPanelContainer((ViewGroup) contentRoot);
        if (panelContainer == null) {
            return;
        }

        if (panelContainer.findViewWithTag(SETTINGS_CARD_TAG) != null) {
            return;
        }

        View card = buildSettingsEntryCard(activity);
        panelContainer.addView(card, 0);
    }

    private static LinearLayout findSettingsPanelContainer(ViewGroup parent) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (child instanceof ScrollView) {
                ScrollView scroll = (ScrollView) child;
                if (scroll.getChildCount() > 0 && scroll.getChildAt(0) instanceof LinearLayout) {
                    return (LinearLayout) scroll.getChildAt(0);
                }
            } else if (child instanceof ViewGroup) {
                LinearLayout found = findSettingsPanelContainer((ViewGroup) child);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static View buildSettingsEntryCard(final Activity activity) {
        boolean dark = isDarkTheme(activity);
        int cardBg = dark ? 0xFF282B30 : 0xFFF1F3F4;
        int cardStroke = dark ? 0xFF3C4043 : 0xFFDADCE0;
        int titleColor = dark ? 0xFFF1F3F4 : 0xFF202124;
        int subtitleColor = dark ? 0xFF9AA0A6 : 0xFF5F6368;

        LinearLayout card = new LinearLayout(activity);
        card.setTag(SETTINGS_CARD_TAG);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClickable(true);
        card.setFocusable(true);

        int padH = dp(activity, 16);
        int padV = dp(activity, 14);
        card.setPadding(padH, padV, padH, padV);

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(activity, 12);
        card.setLayoutParams(params);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cardBg);
        bg.setCornerRadius(dp(activity, 16));
        bg.setStroke(dp(activity, 1), cardStroke);
        card.setBackground(bg);

        TextView title = new TextView(activity);
        title.setText("Gboard Customization");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(titleColor);
        card.addView(title);

        TextView subtitle = new TextView(activity);
        subtitle.setText("Number key snippets (0-9) & Gemini API key");
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        subtitle.setTextColor(subtitleColor);
        LinearLayout.LayoutParams subParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        subParams.topMargin = dp(activity, 2);
        subtitle.setLayoutParams(subParams);
        card.addView(subtitle);

        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSettingsDialog(activity);
            }
        });

        return card;
    }

    /**************************************************************************
     *                    SINGLE-PAGE SETTINGS DIALOG UI                      *
     **************************************************************************/

    public static void showSettingsDialog(final Activity activity) {
        if (activity == null) {
            return;
        }
        ensureInitialized(activity);

        boolean dark = isDarkTheme(activity);
        int primaryText = dark ? 0xFFF1F3F4 : 0xFF202124;
        int secondaryText = dark ? 0xFF9AA0A6 : 0xFF5F6368;
        int accentColor = dark ? 0xFF8AB4F8 : 0xFF1A73E8;
        int inputBg = dark ? 0xFF202124 : 0xFFFFFFFF;
        int inputStroke = dark ? 0xFF5F6368 : 0xFFDADCE0;

        ScrollView scrollView = new ScrollView(activity);
        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 18);
        container.setPadding(pad, dp(activity, 12), pad, dp(activity, 12));
        scrollView.addView(container);

        // --- Section 1: Number Key Snippets (0-9) ---
        container.addView(createSectionHeader(activity, "Number Key Snippets (0-9)", accentColor));
        container.addView(createHelperText(
                activity,
                "Long-press digits 0-9 on the ?123 keyboard to insert. Leave blank to keep stock.",
                secondaryText));

        final EditText[] snippetInputs = new EditText[10];
        for (int i = 0; i < 10; i++) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            rowParams.topMargin = dp(activity, 8);
            row.setLayoutParams(rowParams);

            TextView badge = new TextView(activity);
            badge.setText(String.valueOf(i));
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setTextColor(primaryText);
            badge.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(
                    dp(activity, 28),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            badgeParams.rightMargin = dp(activity, 8);
            badge.setLayoutParams(badgeParams);
            row.addView(badge);

            EditText input = createStyledInput(
                    activity,
                    getSnippet(i),
                    "Snippet for key " + i,
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                    primaryText,
                    secondaryText,
                    inputBg,
                    inputStroke);
            input.setMaxLines(4);
            LinearLayout.LayoutParams inputParams = new LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f);
            input.setLayoutParams(inputParams);
            row.addView(input);

            snippetInputs[i] = input;
            container.addView(row);
        }

        // --- Section 2: Gemini API Key ---
        TextView apiHeader = createSectionHeader(activity, "Gemini API Key", accentColor);
        LinearLayout.LayoutParams apiHeaderParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        apiHeaderParams.topMargin = dp(activity, 20);
        apiHeader.setLayoutParams(apiHeaderParams);
        container.addView(apiHeader);

        container.addView(createHelperText(
                activity,
                "Stored privately on this device only (never synced to GitHub).",
                secondaryText));

        LinearLayout apiRow = new LinearLayout(activity);
        apiRow.setOrientation(LinearLayout.HORIZONTAL);
        apiRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams apiRowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        apiRowParams.topMargin = dp(activity, 8);
        apiRow.setLayoutParams(apiRowParams);

        final int maskedInputType =
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        final int visibleInputType =
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;

        final EditText apiKeyInput = createStyledInput(
                activity,
                getGeminiApiKey(),
                "AIza...",
                maskedInputType,
                primaryText,
                secondaryText,
                inputBg,
                inputStroke);
        apiKeyInput.setSingleLine(true);
        LinearLayout.LayoutParams apiInputParams = new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f);
        apiKeyInput.setLayoutParams(apiInputParams);
        apiRow.addView(apiKeyInput);

        final Button toggleButton = new Button(activity);
        toggleButton.setText("Show");
        toggleButton.setAllCaps(false);
        LinearLayout.LayoutParams toggleParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        toggleParams.leftMargin = dp(activity, 8);
        toggleButton.setLayoutParams(toggleParams);
        final boolean[] isKeyVisible = new boolean[]{false};
        toggleButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                isKeyVisible[0] = !isKeyVisible[0];
                int sel = apiKeyInput.getSelectionEnd();
                apiKeyInput.setInputType(isKeyVisible[0] ? visibleInputType : maskedInputType);
                if (sel >= 0) {
                    apiKeyInput.setSelection(Math.min(sel, apiKeyInput.getText().length()));
                }
                toggleButton.setText(isKeyVisible[0] ? "Hide" : "Show");
            }
        });
        apiRow.addView(toggleButton);
        container.addView(apiRow);

        // --- Section 3: Clipboard JSON Backup ---
        TextView backupHeader = createSectionHeader(activity, "Quick Backup (Clipboard JSON)", accentColor);
        LinearLayout.LayoutParams backupHeaderParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        backupHeaderParams.topMargin = dp(activity, 20);
        backupHeader.setLayoutParams(backupHeaderParams);
        container.addView(backupHeader);

        LinearLayout backupRow = new LinearLayout(activity);
        backupRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams backupRowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        backupRowParams.topMargin = dp(activity, 8);
        backupRow.setLayoutParams(backupRowParams);

        Button exportButton = new Button(activity);
        exportButton.setText("Export JSON");
        exportButton.setAllCaps(false);
        LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        exportButton.setLayoutParams(btnParams);
        exportButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exportConfigToClipboard(activity, snippetInputs, apiKeyInput);
            }
        });
        backupRow.addView(exportButton);

        Button importButton = new Button(activity);
        importButton.setText("Import JSON");
        importButton.setAllCaps(false);
        LinearLayout.LayoutParams importParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        importParams.leftMargin = dp(activity, 8);
        importButton.setLayoutParams(importParams);
        importButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                importConfigFromClipboard(activity, snippetInputs, apiKeyInput);
            }
        });
        backupRow.addView(importButton);
        container.addView(backupRow);

        new AlertDialog.Builder(activity)
                .setTitle("Gboard Customization")
                .setView(scrollView)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (dialog, which) -> {
                    String[] updated = new String[10];
                    for (int i = 0; i < 10; i++) {
                        updated[i] = snippetInputs[i].getText().toString();
                    }
                    saveAll(activity, updated, apiKeyInput.getText().toString());
                    Toast.makeText(
                            activity,
                            "Saved. Reopen keyboard to refresh digit keys.",
                            Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private static void exportConfigToClipboard(
            Context context,
            EditText[] snippetInputs,
            EditText apiKeyInput) {
        try {
            JSONObject root = new JSONObject();
            JSONObject snippetsObj = new JSONObject();
            for (int i = 0; i < 10; i++) {
                String value = snippetInputs[i].getText().toString();
                if (!value.isEmpty()) {
                    snippetsObj.put(String.valueOf(i), value);
                }
            }
            root.put("snippets", snippetsObj);
            root.put("geminiApiKey", apiKeyInput.getText().toString().trim());

            ClipboardManager cm =
                    (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Gboard Customization Backup", root.toString(2)));
                Toast.makeText(context, "Backup JSON copied to clipboard.", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {
            Toast.makeText(context, "Failed to export backup.", Toast.LENGTH_SHORT).show();
        }
    }

    private static void importConfigFromClipboard(
            Context context,
            EditText[] snippetInputs,
            EditText apiKeyInput) {
        try {
            ClipboardManager cm =
                    (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                Toast.makeText(context, "Clipboard is empty.", Toast.LENGTH_SHORT).show();
                return;
            }
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                Toast.makeText(context, "Clipboard is empty.", Toast.LENGTH_SHORT).show();
                return;
            }
            CharSequence text = clip.getItemAt(0).coerceToText(context);
            if (text == null || text.length() == 0) {
                Toast.makeText(context, "Clipboard has no text.", Toast.LENGTH_SHORT).show();
                return;
            }

            JSONObject root = new JSONObject(text.toString().trim());
            JSONObject snippetsObj = root.optJSONObject("snippets");
            if (snippetsObj != null) {
                for (int i = 0; i < 10; i++) {
                    snippetInputs[i].setText(snippetsObj.optString(String.valueOf(i), ""));
                }
            }
            if (root.has("geminiApiKey")) {
                apiKeyInput.setText(root.optString("geminiApiKey", ""));
            }
            Toast.makeText(context, "Imported. Tap Save to apply.", Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
            Toast.makeText(context, "Clipboard does not contain valid JSON.", Toast.LENGTH_SHORT).show();
        }
    }

    /**************************************************************************
     *                              UI HELPERS                                *
     **************************************************************************/

    private static TextView createSectionHeader(Context context, String text, int color) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setTextColor(color);
        return view;
    }

    private static TextView createHelperText(Context context, String text, int color) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        view.setTextColor(color);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(context, 4);
        view.setLayoutParams(params);
        return view;
    }

    private static EditText createStyledInput(
            Context context,
            String initialValue,
            String hint,
            int inputType,
            int textColor,
            int hintColor,
            int bgColor,
            int strokeColor) {
        EditText editText = new EditText(context);
        editText.setText(initialValue);
        editText.setHint(hint);
        editText.setInputType(inputType);
        editText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        editText.setTextColor(textColor);
        editText.setHintTextColor(hintColor);

        int padH = dp(context, 12);
        int padV = dp(context, 10);
        editText.setPadding(padH, padV, padH, padV);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(context, 10));
        bg.setStroke(dp(context, 1), strokeColor);
        editText.setBackground(bg);

        return editText;
    }

    private static boolean isDarkTheme(Context context) {
        int nightMode = context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        return nightMode == Configuration.UI_MODE_NIGHT_YES;
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
