package com.custom.gboard.extension;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.inputmethod.InputConnection;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.json.JSONObject;

public final class CustomSettingsHelper {

    /**************************************************************************
     *                        CONSTANTS & STORAGE KEYS                        *
     **************************************************************************/

    public static final String ACTION_OPEN_CUSTOMIZATION =
            "com.custom.gboard.OPEN_CUSTOMIZATION";

    private static final String PREFS_NAME = "gboard_customization_prefs";
    private static final String KEY_SNIPPET_PREFIX = "digit_snippet_";
    private static final String KEY_GEMINI_API_KEY = "gemini_api_key";

    // Unique negative action codes for digit snippets 0..9 (-0x27f0 .. -0x27f9).
    private static final int DIGIT_ACTION_BASE = -0x27f0;
    private static final int PASTE_ICON_RES_ID = 0x7f08042e;

    private static final long RESTART_ICON_ROTATION_MS = 700L;
    private static final long RESTART_DELAY_MS = 500L;

    private static final String QUICK_ACTION_CLASS =
            "dev.jason.gboardpatches.extension.longpressquickactions.GboardLongPressQuickActionsPolicy$QuickAction";
    private static final String RESTART_GUARD_CLASS =
            "dev.jason.gboardpatches.extension.settings.GboardRestartCrashRecoveryGuard";

    /**************************************************************************
     *                          IN-MEMORY CACHE                               *
     **************************************************************************/

    private static volatile Context appContext = null;
    private static volatile boolean cacheLoaded = false;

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
        if (pressText == null) {
            return null;
        }
        String trimmed = pressText.trim();
        if (trimmed.length() != 1) {
            return null;
        }
        char c = trimmed.charAt(0);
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
            Constructor<?> targetCtor = null;
            for (Constructor<?> ctor : quickActionClass.getDeclaredConstructors()) {
                Class<?>[] params = ctor.getParameterTypes();
                if (params.length == 4
                        && params[0] == int.class
                        && params[1] == int.class
                        && params[2].isEnum()
                        && params[3] == boolean.class) {
                    targetCtor = ctor;
                    break;
                }
            }
            if (targetCtor == null) {
                return null;
            }

            Class<?> shortcutEnumClass = targetCtor.getParameterTypes()[2];
            Object pasteShortcut = null;
            Object[] constants = shortcutEnumClass.getEnumConstants();
            if (constants != null) {
                for (Object constant : constants) {
                    if ("PASTE".equals(((Enum<?>) constant).name())) {
                        pasteShortcut = constant;
                        break;
                    }
                }
                if (pasteShortcut == null && constants.length > 0) {
                    pasteShortcut = constants[0];
                }
            }
            if (pasteShortcut == null) {
                return null;
            }

            targetCtor.setAccessible(true);
            int code = DIGIT_ACTION_BASE - digit;
            Object instance = targetCtor.newInstance(code, PASTE_ICON_RES_ID, pasteShortcut, true);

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
     *               FULL-SCREEN SETTINGS PAGE (JASON-STYLE)                  *
     **************************************************************************/

    public static void maybeAttachCustomSettingsPage(final Activity activity) {
        if (activity == null) {
            return;
        }
        Intent intent = activity.getIntent();
        if (intent == null || !ACTION_OPEN_CUSTOMIZATION.equals(intent.getAction())) {
            return;
        }

        ensureInitialized(activity);

        boolean dark = isDarkTheme(activity);
        int pageBg = dark ? 0xFF131314 : 0xFFF8F9FA;
        int cardBg = dark ? 0xFF1E1F22 : 0xFFFFFFFF;
        int cardStroke = dark ? 0xFF2E3136 : 0xFFE0E3E7;
        int primaryText = dark ? 0xFFE3E3E3 : 0xFF1F1F1F;
        int secondaryText = dark ? 0xFFA8C7FA : 0xFF5F6368;
        int helperText = dark ? 0xFF9AA0A6 : 0xFF5F6368;
        int accentColor = dark ? 0xFFA8C7FA : 0xFF0B57D0;
        int inputBg = dark ? 0xFF131314 : 0xFFF1F3F4;
        int inputStroke = dark ? 0xFF3C4043 : 0xFFDADCE0;
        int rippleColor = dark ? 0x33FFFFFF : 0x1F000000;

        final LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(pageBg);
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // --- Top Toolbar (Back Arrow + Title + Jason's Circular Reload Button) ---
        LinearLayout toolbar = new LinearLayout(activity);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(dp(activity, 8), dp(activity, 8), dp(activity, 8), dp(activity, 8));
        toolbar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(activity, 56)));

        View backButton = buildBackButton(activity, primaryText, rippleColor);
        backButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                activity.finish();
            }
        });
        toolbar.addView(backButton);

        TextView titleView = new TextView(activity);
        titleView.setText("Customization");
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setTextColor(primaryText);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleParams.leftMargin = dp(activity, 8);
        titleView.setLayoutParams(titleParams);
        toolbar.addView(titleView);

        View reloadButton = buildReloadButton(activity, accentColor, rippleColor);
        toolbar.addView(reloadButton);

        root.addView(toolbar);

        // --- Scrollable Full-Screen Content ---
        ScrollView scrollView = new ScrollView(activity);
        scrollView.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f));

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        int sidePad = dp(activity, 16);
        content.setPadding(sidePad, dp(activity, 8), sidePad, dp(activity, 28));
        scrollView.addView(content);
        root.addView(scrollView);

        // --- Card 1: Number Key Snippets (0-9) ---
        LinearLayout snippetsCard = createSectionCard(activity, cardBg, cardStroke);
        snippetsCard.addView(createSectionHeader(activity, "Number Key Snippets (0-9)", accentColor));
        snippetsCard.addView(createHelperText(
                activity,
                "Long-press 0-9 on the ?123 keyboard to insert. Leave blank to keep stock. Tap Reload after saving.",
                helperText));

        final EditText[] snippetInputs = new EditText[10];
        for (int i = 0; i < 10; i++) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            rowParams.topMargin = dp(activity, 10);
            row.setLayoutParams(rowParams);

            TextView badge = new TextView(activity);
            badge.setText(String.valueOf(i));
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setTextColor(secondaryText);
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
                    helperText,
                    inputBg,
                    inputStroke);
            input.setMaxLines(4);
            input.setLayoutParams(new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(input);

            snippetInputs[i] = input;
            snippetsCard.addView(row);
        }
        content.addView(snippetsCard);

        // --- Card 2: Gemini API Key ---
        LinearLayout apiCard = createSectionCard(activity, cardBg, cardStroke);
        apiCard.addView(createSectionHeader(activity, "Gemini API Key", accentColor));
        apiCard.addView(createHelperText(
                activity,
                "Stored privately on this device only.",
                helperText));

        LinearLayout apiRow = new LinearLayout(activity);
        apiRow.setOrientation(LinearLayout.HORIZONTAL);
        apiRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams apiRowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        apiRowParams.topMargin = dp(activity, 10);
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
                helperText,
                inputBg,
                inputStroke);
        apiKeyInput.setSingleLine(true);
        apiKeyInput.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        apiRow.addView(apiKeyInput);

        final Button toggleButton = createPillButton(activity, "Show", inputBg, primaryText, inputStroke);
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
        apiCard.addView(apiRow);
        content.addView(apiCard);

        // --- Card 3: Save & Quick Backup ---
        LinearLayout actionsCard = createSectionCard(activity, cardBg, cardStroke);
        actionsCard.addView(createSectionHeader(activity, "Save & Backup", accentColor));

        Button saveButton = createPillButton(
                activity,
                "Save Changes",
                accentColor,
                dark ? 0xFF062E6F : 0xFFFFFFFF,
                accentColor);
        LinearLayout.LayoutParams saveParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        saveParams.topMargin = dp(activity, 12);
        saveButton.setLayoutParams(saveParams);
        saveButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String[] updated = new String[10];
                for (int i = 0; i < 10; i++) {
                    updated[i] = snippetInputs[i].getText().toString();
                }
                saveAll(activity, updated, apiKeyInput.getText().toString());
                Toast.makeText(
                        activity,
                        "Saved. Tap Reload (top-right) to apply.",
                        Toast.LENGTH_SHORT).show();
            }
        });
        actionsCard.addView(saveButton);

        LinearLayout backupRow = new LinearLayout(activity);
        backupRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams backupRowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        backupRowParams.topMargin = dp(activity, 10);
        backupRow.setLayoutParams(backupRowParams);

        Button exportButton = createPillButton(activity, "Export JSON", inputBg, primaryText, inputStroke);
        exportButton.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        exportButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exportConfigToClipboard(activity, snippetInputs, apiKeyInput);
            }
        });
        backupRow.addView(exportButton);

        Button importButton = createPillButton(activity, "Import JSON", inputBg, primaryText, inputStroke);
        LinearLayout.LayoutParams importParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        importParams.leftMargin = dp(activity, 10);
        importButton.setLayoutParams(importParams);
        importButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                importConfigFromClipboard(activity, snippetInputs, apiKeyInput);
            }
        });
        backupRow.addView(importButton);
        actionsCard.addView(backupRow);
        content.addView(actionsCard);

        // Handle status bar & navigation bar insets cleanly.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
            root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    int top = insets.getSystemWindowInsetTop();
                    int bottom = insets.getSystemWindowInsetBottom();
                    int left = insets.getSystemWindowInsetLeft();
                    int right = insets.getSystemWindowInsetRight();
                    v.setPadding(left, top, right, bottom);
                    return insets;
                }
            });
        }

        activity.setContentView(root);
    }

    /**************************************************************************
     *               JASON-STYLE RELOAD BUTTON & COLD RESTART                 *
     **************************************************************************/

    private static View buildReloadButton(
            final Activity activity,
            final int iconColor,
            int rippleColor) {
        FrameLayout container = new FrameLayout(activity);
        container.setLayoutParams(new LinearLayout.LayoutParams(dp(activity, 48), dp(activity, 48)));

        final View iconView = new View(activity) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Path path = new Path();

            {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStrokeWidth(getResources().getDisplayMetrics().density * 1.8f);
            }

            @Override
            protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                float density = getResources().getDisplayMetrics().density;
                float iconSize = density * 24f;
                float left = (getWidth() - iconSize) / 2f;
                float top = (getHeight() - iconSize) / 2f;
                float scale = iconSize / 24f;

                paint.setColor(iconColor);
                path.reset();
                path.moveTo(left + (4.48f * scale), top + (14.5f * scale));
                path.cubicTo(
                        left + (5.6f * scale), top + (17.7f * scale),
                        left + (8.65f * scale), top + (20f * scale),
                        left + (12.25f * scale), top + (20f * scale));
                path.cubicTo(
                        left + (16.8f * scale), top + (20f * scale),
                        left + (20.5f * scale), top + (16.3f * scale),
                        left + (20.5f * scale), top + (11.75f * scale));
                path.cubicTo(
                        left + (20.5f * scale), top + (7.2f * scale),
                        left + (16.8f * scale), top + (3.5f * scale),
                        left + (12.25f * scale), top + (3.5f * scale));
                path.cubicTo(
                        left + (8.55f * scale), top + (3.5f * scale),
                        left + (5.55f * scale), top + (5.95f * scale),
                        left + (4.5f * scale), top + (9.5f * scale));
                canvas.drawPath(path, paint);

                path.reset();
                path.moveTo(left + (4.5f * scale), top + (4.5f * scale));
                path.lineTo(left + (4.5f * scale), top + (9.5f * scale));
                path.lineTo(left + (9.5f * scale), top + (9.5f * scale));
                canvas.drawPath(path, paint);
            }
        };
        iconView.setContentDescription("Restart Gboard");
        iconView.setBackground(buildCircleRipple(activity, rippleColor, dp(activity, 24)));
        iconView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestGboardRestart(activity, iconView);
            }
        });

        container.addView(iconView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        return container;
    }

    private static void requestGboardRestart(final Activity activity, View iconView) {
        try {
            ObjectAnimator anim = ObjectAnimator.ofFloat(iconView, "rotation", 0f, -360f);
            anim.setDuration(RESTART_ICON_ROTATION_MS);
            anim.setInterpolator(new AccelerateDecelerateInterpolator());
            anim.start();
        } catch (Throwable ignored) {
            // Animation is optional.
        }

        final Context app = activity.getApplicationContext() != null
                ? activity.getApplicationContext()
                : activity;

        // Prepare Jason's crash recovery guard if present.
        try {
            Class<?> guardClass = Class.forName(RESTART_GUARD_CLASS);
            Method prepareMethod = guardClass.getDeclaredMethod("prepare", Context.class);
            prepareMethod.setAccessible(true);
            prepareMethod.invoke(null, app);
        } catch (Throwable ignored) {
            // Proceed even if guard class is absent.
        }

        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    ComponentName component = new ComponentName(app, activity.getClass());
                    Intent restartIntent = Intent.makeRestartActivityTask(component);
                    restartIntent.setAction(ACTION_OPEN_CUSTOMIZATION);
                    restartIntent.setPackage(app.getPackageName());
                    app.startActivity(restartIntent);
                    System.exit(0);
                } catch (Throwable ignored) {
                    Toast.makeText(app, "Restart failed.", Toast.LENGTH_SHORT).show();
                }
            }
        }, RESTART_DELAY_MS);
    }

    private static View buildBackButton(
            Context context,
            final int iconColor,
            int rippleColor) {
        View backView = new View(context) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Path path = new Path();

            {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStrokeWidth(getResources().getDisplayMetrics().density * 2.0f);
            }

            @Override
            protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                float density = getResources().getDisplayMetrics().density;
                float iconSize = density * 24f;
                float left = (getWidth() - iconSize) / 2f;
                float top = (getHeight() - iconSize) / 2f;
                float scale = iconSize / 24f;

                paint.setColor(iconColor);
                path.reset();
                path.moveTo(left + (19f * scale), top + (12f * scale));
                path.lineTo(left + (5f * scale), top + (12f * scale));
                path.moveTo(left + (12f * scale), top + (5f * scale));
                path.lineTo(left + (5f * scale), top + (12f * scale));
                path.lineTo(left + (12f * scale), top + (19f * scale));
                canvas.drawPath(path, paint);
            }
        };
        backView.setLayoutParams(new LinearLayout.LayoutParams(dp(context, 48), dp(context, 48)));
        backView.setContentDescription("Navigate up");
        backView.setBackground(buildCircleRipple(context, rippleColor, dp(context, 24)));
        return backView;
    }

    /**************************************************************************
     *                       CLIPBOARD JSON BACKUP                            *
     **************************************************************************/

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
                cm.setPrimaryClip(ClipData.newPlainText(
                        "Gboard Customization Backup", root.toString(2)));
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
            Toast.makeText(context, "Imported. Tap Save Changes to apply.", Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
            Toast.makeText(context, "Clipboard does not contain valid JSON.", Toast.LENGTH_SHORT).show();
        }
    }

    /**************************************************************************
     *                              UI HELPERS                                *
     **************************************************************************/

    private static LinearLayout createSectionCard(Context context, int bgColor, int strokeColor) {
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(context, 16);
        card.setPadding(pad, pad, pad, pad);

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(context, 14);
        card.setLayoutParams(params);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(context, 18));
        bg.setStroke(dp(context, 1), strokeColor);
        card.setBackground(bg);
        return card;
    }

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
        bg.setCornerRadius(dp(context, 12));
        bg.setStroke(dp(context, 1), strokeColor);
        editText.setBackground(bg);

        return editText;
    }

    private static Button createPillButton(
            Context context,
            String label,
            int bgColor,
            int textColor,
            int strokeColor) {
        Button button = new Button(context);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(textColor);
        button.setMinHeight(dp(context, 42));
        button.setMinimumHeight(dp(context, 42));
        button.setPadding(dp(context, 16), dp(context, 8), dp(context, 16), dp(context, 8));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(context, 21));
        bg.setStroke(dp(context, 1), strokeColor);
        button.setBackground(bg);
        return button;
    }

    private static RippleDrawable buildCircleRipple(Context context, int rippleColor, int radiusPx) {
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(radiusPx);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), null, mask);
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
