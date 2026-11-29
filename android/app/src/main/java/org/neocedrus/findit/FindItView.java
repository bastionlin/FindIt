package org.neocedrus.findit;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.camera.view.PreviewView;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class FindItView {
    static final int SURFACE = R.color.surface;
    static final int BORDER = R.color.outline;
    static final int TEXT = R.color.ink;
    static final int MUTED = R.color.muted;
    private static final int GREEN = 0xFFC9F56E;
    private static final int AMBER = 0xFFFFD166;
    private static final int CYAN = 0xFF5CE1E6;
    private static final int CAMERA = Color.rgb(11, 15, 22);

    record OverlayBox(float[] rect, String label, boolean primary, boolean centered, float confidence) {}

    interface PresetListener {
        void onSelect(String target);
        void onLongPress(String target);
    }

    final ScrollView root;
    final EditText target;
    final Button pinPreset;
    final Button voice;
    final Button readStatus;
    final Button find;
    final Button stop;
    final Button sweep;
    final Button lastSeen;
    final Button savedItems;
    final Button enroll;
    final Button connection;
    final Button modeBadge;
    final Button zoomButton;
    final Button captureRef;
    final Button cancelEnroll;
    final LinearLayout enrollBar;
    final LinearLayout presetsRow;
    final PreviewView preview;
    private final OverlayView overlay;
    private final LinearLayout cameraPanel;
    private final LinearLayout feedback;
    private final TextView status;
    private final TextView detail;
    private final TextView voiceStatus;
    private final TextView off;

    FindItView(Context context) {
        root = new ScrollView(context);
        root.setFillViewport(true);
        root.setBackgroundColor(context.getColor(R.color.page));
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            var safe = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime());
            root.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        FrameLayout body = new FrameLayout(context);
        body.setFocusableInTouchMode(true);
        body.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(body, new ScrollView.LayoutParams(-1, -2));
        LinearLayout page = new LinearLayout(context) {
            @Override protected void onMeasure(int width, int height) {
                int contentWidth = Math.min(MeasureSpec.getSize(width), dp(context, 720));
                super.onMeasure(MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY), height);
            }
        };
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(context, 20), dp(context, 18), dp(context, 20), dp(context, 36));
        body.addView(page, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL));

        LinearLayout header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(context);
        logo.setImageResource(R.drawable.ic_findit);
        logo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        header.addView(logo, new LinearLayout.LayoutParams(dp(context, 38), dp(context, 38)));
        LinearLayout brand = column(context);
        brand.setPadding(dp(context, 10), 0, 0, 0);
        TextView title = label(context, "FindIt", 28, TEXT, true);
        markHeading(title);
        add(brand, title, 0);
        header.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));

        connection = compactButton(context, "Settings");
        header.addView(connection);
        add(page, header, 0);

        TextView statusLabel = sectionLabel(context, "Search status");
        markHeading(statusLabel);
        status = label(context, "", 22, TEXT, true);
        detail = label(context, "", 16, MUTED, false);
        detail.setLineSpacing(dp(context, 2), 1f);
        LinearLayout statusCard = panel(context, R.color.panel);
        add(statusCard, statusLabel, 0);
        feedback = column(context);
        add(feedback, status, 0);
        add(feedback, detail, 4);
        add(statusCard, feedback, 6);
        readStatus = compactButton(context, "Read status aloud");
        readStatus.setVisibility(View.GONE);
        stop = button(context, "Stop search", false);
        stop.setVisibility(View.GONE);
        add(statusCard, rowOf(context, readStatus, stop), 12);
        add(page, statusCard, 20);

        LinearLayout searchCard = panel(context, SURFACE);
        TextView searchTitle = label(context, "Find something", 23, TEXT, true);
        markHeading(searchTitle);
        add(searchCard, searchTitle, 0);

        voice = button(context, "Voice command", true);
        add(searchCard, voice, 14);
        voiceStatus = label(context, "", 16, MUTED, false);
        voiceStatus.setVisibility(View.GONE);
        add(searchCard, voiceStatus, 8);

        target = new EditText(context);
        target.setId(View.generateViewId());
        TextView targetLabel = label(context, "Item name", 16, TEXT, true);
        targetLabel.setLabelFor(target.getId());
        add(searchCard, targetLabel, 18);
        target.setInputType(InputType.TYPE_CLASS_TEXT);
        target.setMaxLines(4);
        target.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        target.setFilters(new InputFilter[]{new InputFilter.LengthFilter(100)});
        target.setTextSize(17);
        target.setTextColor(context.getColor(TEXT));
        target.setHintTextColor(context.getColor(MUTED));
        target.setHint("Keys, wallet, glasses…");
        target.setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12));
        target.setMinHeight(dp(context, 56));
        target.setBackground(focusBackground(context, R.color.page, BORDER, 14));
        add(searchCard, target, 6);
        find = button(context, "Start search", false);
        add(searchCard, find, 10);

        cameraPanel = column(context);
        TextView cameraHeading = label(context, "Camera view", 20, TEXT, true);
        markHeading(cameraHeading);
        add(cameraPanel, cameraHeading, 0);
        FrameLayout camera = new FrameLayout(context);
        camera.setBackground(rounded(context, CAMERA, 18, CAMERA, 1));
        camera.setClipToOutline(true);
        preview = new PreviewView(context);
        preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        preview.setScaleType(PreviewView.ScaleType.FIT_CENTER);
        preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        camera.addView(preview, new FrameLayout.LayoutParams(-1, -1));

        overlay = new OverlayView(context);
        overlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        camera.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

        off = label(context, "Starting camera…", 16, TEXT, true);
        off.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        off.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8));
        off.setBackground(card(context, SURFACE, 12, BORDER));
        camera.addView(off, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        var cameraSize = new LinearLayout.LayoutParams(-1, dp(context, 232));
        cameraSize.topMargin = dp(context, 12);
        cameraPanel.addView(camera, cameraSize);

        zoomButton = compactButton(context, "Camera zoom");
        add(cameraPanel, zoomButton, 10);

        enrollBar = column(context);
        enrollBar.setVisibility(View.GONE);
        captureRef = button(context, "Capture reference", true);
        cancelEnroll = button(context, "Cancel enrollment", false);
        add(enrollBar, captureRef, 0);
        add(enrollBar, cancelEnroll, 8);
        add(cameraPanel, enrollBar, 12);
        add(page, cameraPanel, 20);
        add(page, searchCard, 16);

        TextView picksTitle = label(context, "Quick picks", 20, TEXT, true);
        markHeading(picksTitle);
        add(page, picksTitle, 24);
        presetsRow = column(context);
        add(page, presetsRow, 10);
        pinPreset = compactButton(context, "Pin item to quick picks");
        add(page, pinPreset, 10);

        TextView toolsTitle = label(context, "More tools", 20, TEXT, true);
        markHeading(toolsTitle);
        add(page, toolsTitle, 26);

        sweep = button(context, "Sweep room", false);
        lastSeen = button(context, "Last seen", false);
        add(page, rowOf(context, sweep, lastSeen), 8);

        savedItems = button(context, "Saved items", false);
        enroll = button(context, "Enroll photo", false);
        add(page, rowOf(context, savedItems, enroll), 8);
        modeBadge = compactButton(context, "Detection mode");
        add(page, modeBadge, 10);
        body.requestFocus();
    }

    private static LinearLayout rowOf(Context context, View left, View right) {
        var configuration = context.getResources().getConfiguration();
        LinearLayout row = column(context);
        if (configuration.fontScale >= 1.3f || configuration.screenWidthDp < 360) {
            add(row, left, 0);
            add(row, right, 8);
            return row;
        }
        row.setOrientation(LinearLayout.HORIZONTAL);
        var leftLp = new LinearLayout.LayoutParams(0, -2, 1);
        leftLp.setMarginEnd(dp(context, 10));
        row.addView(left, leftLp);
        row.addView(right, new LinearLayout.LayoutParams(0, -2, 1));
        return row;
    }

    void setPresets(List<String> presets, Set<String> enrolledNames, PresetListener listener) {
        presetsRow.removeAllViews();
        Context context = presetsRow.getContext();
        for (String item : presets) {
            boolean enrolled = enrolledNames.contains(item.toLowerCase(Locale.ROOT));
            Button chip = compactButton(context, enrolled ? "★ " + item : item);
            chip.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            chip.setContentDescription(item + (enrolled ? ", enrolled. Start search" : ". Start search"));
            chip.setOnClickListener(v -> listener.onSelect(item));
            chip.setOnLongClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                listener.onLongPress(item);
                return true;
            });
            LinearLayout preset = new LinearLayout(context);
            preset.setGravity(Gravity.CENTER_VERTICAL);
            preset.addView(chip, new LinearLayout.LayoutParams(0, -2, 1));
            Button options = compactButton(context, "⋯");
            options.setTextSize(20);
            options.setContentDescription("Options for " + item);
            options.setOnClickListener(v -> listener.onLongPress(item));
            var optionsLp = new LinearLayout.LayoutParams(-2, -2);
            optionsLp.setMarginStart(dp(context, 8));
            preset.addView(options, optionsLp);
            add(presetsRow, preset, presetsRow.getChildCount() == 0 ? 0 : 8);
        }
    }

    void feedback(String heading, String body, boolean announceText) {
        int liveRegion = announceText ? View.ACCESSIBILITY_LIVE_REGION_POLITE : View.ACCESSIBILITY_LIVE_REGION_NONE;
        feedback.setAccessibilityLiveRegion(liveRegion);
        if (!heading.contentEquals(status.getText())) status.setText(heading);
        if (!body.contentEquals(detail.getText())) detail.setText(body);
    }

    void searching(boolean active, boolean cameraReady) {
        cameraPanel.setVisibility(active ? View.VISIBLE : View.GONE);
        off.setVisibility(cameraReady ? View.GONE : View.VISIBLE);
        stop.setVisibility(active && enrollBar.getVisibility() != View.VISIBLE ? View.VISIBLE : View.GONE);
        find.setText(active ? "Restart search" : "Start search");
        if (!active) {
            zoomButton.setVisibility(View.GONE);
            clearOverlay();
        }
    }

    void enrolling(boolean active) {
        enrollBar.setVisibility(active ? View.VISIBLE : View.GONE);
        if (active) stop.setVisibility(View.GONE);
    }

    void revealSearch() {
        root.post(() -> root.smoothScrollTo(0, 0));
    }

    void setZoom(boolean visible, float ratio) {
        zoomButton.setVisibility(visible ? View.VISIBLE : View.GONE);
        String label = String.format(Locale.US, "%.1f×", ratio);
        zoomButton.setText("Change zoom · " + label);
    }

    void setModeBadge(String label) {
        modeBadge.setText("Detection mode · " + label);
    }

    void setOverlay(List<OverlayBox> boxes, int frameWidth, int frameHeight, boolean enabled) {
        overlay.update(enabled ? boxes : List.of(), frameWidth, frameHeight);
    }

    void clearOverlay() {
        overlay.update(List.of(), 0, 0);
    }

    void listening(String phase) {
        boolean active = phase != null;
        voice.setText(active ? "Cancel voice command" : "Voice command");
        voiceStatus.setVisibility(active ? View.VISIBLE : View.GONE);
        voiceStatus.setText(phase);
    }

    static void markHeading(TextView text) {
        ViewCompat.setAccessibilityHeading(text, true);
    }

    static LinearLayout column(Context context) {
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    static void add(LinearLayout column, View child, int gap) {
        var size = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        size.topMargin = dp(column.getContext(), gap);
        column.addView(child, size);
    }

    static TextView label(Context context, String text, int size, int color, boolean bold) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(context.getColor(color));
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    static TextView sectionLabel(Context context, String text) {
        return label(context, text, 14, R.color.accent, true);
    }

    static Button button(Context context, String title, boolean primary) {
        Button button = new Button(context);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextSize(primary ? 18 : 15);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        int foreground = context.getColor(primary ? R.color.on_accent : TEXT);
        button.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{context.getColor(MUTED), foreground}));
        button.setMinimumHeight(dp(context, 52));
        button.setMinHeight(dp(context, 52));
        button.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10));
        button.setStateListAnimator(null);
        button.setGravity(Gravity.CENTER);
        button.setBackground(focusBackground(context, primary ? R.color.accent : SURFACE,
                primary ? R.color.accent : BORDER, 14));
        return button;
    }

    static Button compactButton(Context context, String title) {
        Button button = button(context, title, false);
        button.setMinimumHeight(dp(context, 48));
        button.setMinHeight(dp(context, 48));
        button.setMinimumWidth(dp(context, 48));
        return button;
    }

    private static LinearLayout panel(Context context, int color) {
        LinearLayout panel = column(context);
        int padding = dp(context, 18);
        panel.setPadding(padding, padding, padding, padding);
        panel.setBackground(card(context, color, 22, BORDER));
        return panel;
    }

    static Drawable focusBackground(Context context, int color, int border, int radius) {
        var states = new StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled}, card(context, R.color.panel, radius, BORDER));
        states.addState(new int[]{android.R.attr.state_focused}, rounded(context, context.getColor(color),
                radius, context.getColor(R.color.focus), 3));
        states.addState(new int[]{}, card(context, color, radius, border));
        return new RippleDrawable(ColorStateList.valueOf(0x33008060), states, null);
    }

    static GradientDrawable card(Context context, int color, int radius, int border) {
        return rounded(context, context.getColor(color), radius, context.getColor(border), 1);
    }

    private static GradientDrawable rounded(Context context, int color, int radius, int border, int stroke) {
        var shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(context, radius));
        shape.setStroke(dp(context, stroke), border);
        return shape;
    }

    static int dp(Context context, float size) {
        return Math.round(size * context.getResources().getDisplayMetrics().density);
    }

    private static final class OverlayView extends View {
        private final Paint reticlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint guidePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.text.TextPaint textPaint = new android.text.TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final RectF contentRect = new RectF();
        private final RectF boxRect = new RectF();
        private final RectF pillRect = new RectF();
        private List<OverlayBox> boxes = new ArrayList<>();
        private int frameW;
        private int frameH;

        OverlayView(Context context) {
            super(context);
            reticlePaint.setColor(GREEN);
            reticlePaint.setAlpha(185);
            reticlePaint.setStrokeWidth(dp(context, 2));
            reticlePaint.setStrokeCap(Paint.Cap.ROUND);

            haloPaint.setStyle(Paint.Style.STROKE);
            haloPaint.setColor(Color.argb(210, 11, 15, 22));
            haloPaint.setStrokeWidth(dp(context, 6.5f));

            boxPaint.setStyle(Paint.Style.STROKE);
            boxPaint.setStrokeWidth(dp(context, 3.2f));

            guidePaint.setStyle(Paint.Style.STROKE);
            guidePaint.setStrokeWidth(dp(context, 2.2f));
            guidePaint.setStrokeCap(Paint.Cap.ROUND);

            pillPaint.setStyle(Paint.Style.FILL);
            pillPaint.setColor(Color.argb(225, 17, 21, 29));

            textPaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                    14, context.getResources().getDisplayMetrics()));
            textPaint.setTypeface(Typeface.DEFAULT_BOLD);
        }

        void update(List<OverlayBox> nextBoxes, int width, int height) {
            boxes = new ArrayList<>(nextBoxes);
            frameW = width;
            frameH = height;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float viewW = getWidth();
            float viewH = getHeight();
            if (viewW <= 0 || viewH <= 0) return;

            float cx = viewW / 2f;
            float cy = viewH / 2f;
            float r = dp(getContext(), 19);
            float arm = dp(getContext(), 9);
            reticlePaint.setAlpha(boxes.isEmpty() ? 185 : 125);
            for (int dx : new int[]{-1, 1}) {
                for (int dy : new int[]{-1, 1}) {
                    float left = cx + dx * r;
                    float top = cy + dy * r;
                    canvas.drawLine(left, top, left - dx * arm, top, reticlePaint);
                    canvas.drawLine(left, top, left, top - dy * arm, reticlePaint);
                }
            }

            if (boxes.isEmpty()) return;
            computeFitCenterRect(viewW, viewH);

            float corner = dp(getContext(), 10);
            float padX = dp(getContext(), 8);
            float padY = dp(getContext(), 4);
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float textH = fm.descent - fm.ascent;

            for (OverlayBox item : boxes) {
                float[] norm = item.rect();
                if (norm == null || norm.length != 4) continue;
                float left = contentRect.left + norm[0] * contentRect.width();
                float top = contentRect.top + norm[1] * contentRect.height();
                float right = contentRect.left + norm[2] * contentRect.width();
                float bottom = contentRect.top + norm[3] * contentRect.height();
                boxRect.set(left, top, right, bottom);

                int accent = item.primary() ? (item.centered() ? GREEN : AMBER) : CYAN;
                boxPaint.setColor(accent);
                canvas.drawRoundRect(boxRect, corner, corner, haloPaint);
                canvas.drawRoundRect(boxRect, corner, corner, boxPaint);

                if (item.primary() && !item.centered()) {
                    guidePaint.setColor(AMBER);
                    guidePaint.setAlpha(180);
                    canvas.drawLine(cx, cy, boxRect.centerX(), boxRect.centerY(), guidePaint);
                }

                String label = item.label() == null ? "" : item.label().trim();
                if (!label.isEmpty()) {
                    label = TextUtils.ellipsize(label, textPaint, Math.max(0, viewW - 2 * (padX + dp(getContext(), 4))),
                            TextUtils.TruncateAt.END).toString();
                    float textW = textPaint.measureText(label);
                    float pillW = textW + padX * 2f;
                    float pillH = textH + padY * 2f;
                    float pillLeft = Math.max(dp(getContext(), 4), Math.min(viewW - pillW - dp(getContext(), 4), left));
                    float pillTop = top - pillH - dp(getContext(), 4);
                    if (pillTop < dp(getContext(), 4)) {
                        pillTop = Math.min(viewH - pillH - dp(getContext(), 4), top + dp(getContext(), 4));
                    }
                    pillRect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH);
                    canvas.drawRoundRect(pillRect, dp(getContext(), 8), dp(getContext(), 8), pillPaint);
                    textPaint.setColor(accent);
                    canvas.drawText(label, pillLeft + padX, pillTop + padY - fm.ascent, textPaint);
                }
            }
        }

        private void computeFitCenterRect(float viewW, float viewH) {
            if (frameW <= 0 || frameH <= 0) {
                contentRect.set(0f, 0f, viewW, viewH);
                return;
            }
            float scale = Math.min(viewW / frameW, viewH / frameH);
            float drawW = frameW * scale;
            float drawH = frameH * scale;
            float left = (viewW - drawW) / 2f;
            float top = (viewH - drawH) / 2f;
            contentRect.set(left, top, left + drawW, top + drawH);
        }
    }
}
