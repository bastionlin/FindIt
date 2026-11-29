package org.neocedrus.findit;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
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
    static final int BACKGROUND = Color.rgb(17, 21, 29);
    static final int SURFACE = Color.rgb(27, 34, 46);
    static final int BORDER = Color.rgb(87, 102, 126);
    static final int TEXT = Color.rgb(249, 250, 253);
    static final int MUTED = Color.rgb(190, 200, 216);
    static final int GREEN = Color.rgb(201, 245, 110);
    static final int AMBER = Color.rgb(255, 209, 102);
    static final int CYAN = Color.rgb(92, 225, 230);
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
    private final TextView status;
    private final TextView detail;
    private final TextView off;

    FindItView(Context context) {
        root = new ScrollView(context);
        root.setFillViewport(true);
        root.setBackgroundColor(BACKGROUND);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            var safe = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime());
            root.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        LinearLayout page = column(context);
        page.setPadding(dp(context, 18), dp(context, 14), dp(context, 18), dp(context, 24));
        page.setFocusableInTouchMode(true);
        root.addView(page, new ScrollView.LayoutParams(-1, -2));

        LinearLayout header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(context);
        logo.setImageResource(R.drawable.ic_findit);
        logo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        header.addView(logo, new LinearLayout.LayoutParams(dp(context, 38), dp(context, 38)));
        LinearLayout brand = column(context);
        brand.setPadding(dp(context, 10), 0, 0, 0);
        TextView title = label(context, "FindIt", 24, TEXT, true);
        markHeading(title);
        TextView tagline = label(context, "EVERYDAY OBJECT FINDER", 11, MUTED, true);
        tagline.setLetterSpacing(0.08f);
        add(brand, title, 0);
        add(brand, tagline, 1);
        header.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));

        modeBadge = compactButton(context, "Auto");
        modeBadge.setContentDescription("Detection mode: Auto");
        var modeLp = new LinearLayout.LayoutParams(-2, -2);
        modeLp.rightMargin = dp(context, 8);
        header.addView(modeBadge, modeLp);

        connection = compactButton(context, "Settings");
        connection.setContentDescription("FindIt settings");
        header.addView(connection);
        add(page, header, 0);

        TextView statusLabel = sectionLabel(context, "SEARCH STATUS");
        status = label(context, "", 22, TEXT, true);
        markHeading(status);
        detail = label(context, "", 14, MUTED, false);
        detail.setLineSpacing(dp(context, 2), 1f);
        LinearLayout feedback = column(context);
        int inset = dp(context, 15);
        feedback.setPadding(inset, dp(context, 12), inset, dp(context, 13));
        feedback.setBackground(card(context, SURFACE, 18, BORDER));
        add(feedback, statusLabel, 0);
        add(feedback, status, 4);
        add(feedback, detail, 3);
        add(page, feedback, 12);

        LinearLayout searchCard = column(context);
        searchCard.setPadding(dp(context, 14), dp(context, 13), dp(context, 14), dp(context, 14));
        searchCard.setBackground(card(context, SURFACE, 20, BORDER));
        TextView searchTitle = label(context, "Find something", 20, TEXT, true);
        markHeading(searchTitle);
        add(searchCard, searchTitle, 0);
        add(searchCard, label(context, "Type an item or start with your voice.", 14, MUTED, false), 3);

        LinearLayout inputRow = new LinearLayout(context);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        target = new EditText(context);
        target.setId(View.generateViewId());
        searchTitle.setLabelFor(target.getId());
        target.setSingleLine(true);
        target.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        target.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        target.setFilters(new InputFilter[]{new InputFilter.LengthFilter(100)});
        target.setTextSize(17);
        target.setTextColor(TEXT);
        target.setHintTextColor(MUTED);
        target.setHint("e.g. keys or a black wallet");
        target.setPadding(dp(context, 13), 0, dp(context, 13), 0);
        target.setMinHeight(dp(context, 52));
        target.setBackground(card(context, CAMERA, 14, BORDER));
        var targetLp = new LinearLayout.LayoutParams(0, -2, 1);
        targetLp.rightMargin = dp(context, 8);
        inputRow.addView(target, targetLp);

        pinPreset = compactButton(context, "+ Pin");
        pinPreset.setContentDescription("Pin current item to quick picks");
        inputRow.addView(pinPreset, new LinearLayout.LayoutParams(-2, -2));
        add(searchCard, inputRow, 12);

        voice = button(context, "Voice search", true);
        voice.setContentDescription("Start voice search");
        add(searchCard, voice, 11);

        find = button(context, "Search by text", false);
        stop = button(context, "Stop search", false);
        add(searchCard, rowOf(context, find, stop), 8);
        add(page, searchCard, 10);

        FrameLayout camera = new FrameLayout(context);
        camera.setBackground(card(context, CAMERA, 18, BORDER));
        camera.setClipToOutline(true);
        preview = new PreviewView(context);
        preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        preview.setScaleType(PreviewView.ScaleType.FIT_CENTER);
        preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        camera.addView(preview, new FrameLayout.LayoutParams(-1, -1));

        overlay = new OverlayView(context);
        overlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        camera.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

        off = label(context, "Camera turns on when you search", 14, MUTED, false);
        off.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        off.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8));
        off.setBackground(card(context, SURFACE, 12, BORDER));
        var cameraLabel = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        camera.addView(off, cameraLabel);

        TextView cameraHeading = sectionLabel(context, "CAMERA VIEW");
        cameraHeading.setPadding(dp(context, 9), dp(context, 6), dp(context, 9), dp(context, 6));
        cameraHeading.setBackground(card(context, SURFACE, 10, BORDER));
        cameraHeading.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        var cameraHeadingLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        cameraHeadingLp.topMargin = dp(context, 9);
        cameraHeadingLp.leftMargin = dp(context, 9);
        camera.addView(cameraHeading, cameraHeadingLp);

        zoomButton = compactButton(context, "1.0×");
        zoomButton.setContentDescription("Toggle camera zoom");
        zoomButton.setVisibility(View.GONE);
        var zoomLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        zoomLp.topMargin = dp(context, 9);
        zoomLp.rightMargin = dp(context, 9);
        camera.addView(zoomButton, zoomLp);

        var cameraSize = new LinearLayout.LayoutParams(-1, dp(context, 232));
        cameraSize.topMargin = dp(context, 12);
        page.addView(camera, cameraSize);

        enrollBar = new LinearLayout(context);
        enrollBar.setVisibility(View.GONE);
        captureRef = button(context, "Capture reference", true);
        cancelEnroll = button(context, "Cancel", false);
        var capLp = new LinearLayout.LayoutParams(0, -2, 1);
        capLp.rightMargin = dp(context, 8);
        enrollBar.addView(captureRef, capLp);
        enrollBar.addView(cancelEnroll, new LinearLayout.LayoutParams(0, -2, 1));
        add(page, enrollBar, 10);

        TextView picksTitle = label(context, "Quick picks", 17, TEXT, true);
        markHeading(picksTitle);
        add(page, picksTitle, 15);
        TextView picksHint = label(context, "Tap a pick to search; use its options for more.", 13, MUTED, false);
        add(page, picksHint, 2);
        HorizontalScrollView presetsScroll = new HorizontalScrollView(context);
        presetsScroll.setHorizontalScrollBarEnabled(false);
        presetsScroll.setClipToPadding(false);
        presetsRow = new LinearLayout(context);
        presetsRow.setOrientation(LinearLayout.HORIZONTAL);
        presetsScroll.addView(presetsRow);
        add(page, presetsScroll, 8);

        TextView toolsTitle = label(context, "More tools", 17, TEXT, true);
        markHeading(toolsTitle);
        add(page, toolsTitle, 18);
        add(page, label(context, "Scan a room or revisit saved finds.", 13, MUTED, false), 2);

        sweep = button(context, "Sweep room", false);
        lastSeen = button(context, "Last seen", false);
        add(page, rowOf(context, sweep, lastSeen), 8);

        savedItems = button(context, "Saved items", false);
        enroll = button(context, "Enroll item", false);
        add(page, rowOf(context, savedItems, enroll), 8);

        page.requestFocus();
    }

    private static LinearLayout rowOf(Context context, View left, View right) {
        LinearLayout row = new LinearLayout(context);
        var leftLp = new LinearLayout.LayoutParams(0, -2, 1);
        leftLp.rightMargin = dp(context, 8);
        row.addView(left, leftLp);
        row.addView(right, new LinearLayout.LayoutParams(0, -2, 1));
        return row;
    }

    void setPresets(List<String> presets, Set<String> enrolledNames, PresetListener listener) {
        presetsRow.removeAllViews();
        Context context = presetsRow.getContext();
        for (int i = 0; i < presets.size(); i++) {
            String item = presets.get(i);
            boolean enrolled = enrolledNames.contains(item.toLowerCase(Locale.ROOT));
            Button chip = compactButton(context, enrolled ? "★ " + item : item);
            if (enrolled) {
                chip.setTextColor(GREEN);
                chip.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44FFFFFF),
                        card(context, Color.rgb(35, 46, 38), 12, GREEN), null));
            }
            chip.setContentDescription(enrolled ? "Enrolled preset " + item : "Quick search " + item);
            chip.setOnClickListener(v -> listener.onSelect(item));
            chip.setOnLongClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                listener.onLongPress(item);
                return true;
            });
            LinearLayout preset = new LinearLayout(context);
            preset.setGravity(Gravity.CENTER_VERTICAL);
            preset.addView(chip, new LinearLayout.LayoutParams(-2, -2));
            Button options = compactButton(context, "⋯");
            options.setTextSize(20);
            options.setContentDescription("Options for " + item);
            options.setOnClickListener(v -> listener.onLongPress(item));
            var optionsLp = new LinearLayout.LayoutParams(-2, -2);
            optionsLp.leftMargin = dp(context, 4);
            preset.addView(options, optionsLp);
            var lp = new LinearLayout.LayoutParams(-2, -2);
            if (i > 0) lp.leftMargin = dp(context, 8);
            presetsRow.addView(preset, lp);
        }
    }

    void feedback(String heading, String body, boolean announceText) {
        int liveRegion = announceText ? View.ACCESSIBILITY_LIVE_REGION_POLITE : View.ACCESSIBILITY_LIVE_REGION_NONE;
        status.setAccessibilityLiveRegion(liveRegion);
        detail.setAccessibilityLiveRegion(liveRegion);
        if (!heading.contentEquals(status.getText())) status.setText(heading);
        if (!body.contentEquals(detail.getText())) detail.setText(body);
    }

    void searching(boolean active, boolean cameraReady) {
        off.setText(active ? "Starting camera…" : "Camera turns on when you search");
        off.setVisibility(cameraReady ? View.GONE : View.VISIBLE);
        stop.setEnabled(active);
        find.setText(active ? "Restart search" : "Search by text");
        if (!active) {
            zoomButton.setVisibility(View.GONE);
            clearOverlay();
        }
    }

    void enrolling(boolean active) {
        enrollBar.setVisibility(active ? View.VISIBLE : View.GONE);
        stop.setEnabled(active);
    }

    void setZoom(boolean visible, float ratio) {
        zoomButton.setVisibility(visible ? View.VISIBLE : View.GONE);
        String label = String.format(Locale.US, "%.1f×", ratio);
        zoomButton.setText(label);
        zoomButton.setContentDescription("Camera zoom " + label + ". Tap to switch zoom.");
    }

    void setModeBadge(String label, String description) {
        modeBadge.setText(label);
        modeBadge.setContentDescription(description);
    }

    void setOverlay(List<OverlayBox> boxes, int frameWidth, int frameHeight, boolean enabled) {
        overlay.update(enabled ? boxes : List.of(), frameWidth, frameHeight);
    }

    void clearOverlay() {
        overlay.update(List.of(), 0, 0);
    }

    void listening(boolean active) {
        voice.setText(active ? "Listening · tap to cancel" : "Voice search");
        voice.setContentDescription(active ? "Stop voice listening" : "Start voice search");
    }

    static void markHeading(TextView text) {
        if (Build.VERSION.SDK_INT >= 28) text.setAccessibilityHeading(true);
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
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    static TextView sectionLabel(Context context, String text) {
        TextView view = label(context, text, 11, GREEN, true);
        view.setLetterSpacing(0.08f);
        return view;
    }

    static Button button(Context context, String title, boolean primary) {
        Button button = new Button(context);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextSize(primary ? 18 : 15);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        int foreground = primary ? BACKGROUND : TEXT;
        button.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{MUTED, foreground}));
        button.setMinimumHeight(dp(context, 50));
        button.setMinHeight(dp(context, 50));
        button.setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8));
        button.setStateListAnimator(null);
        button.setGravity(Gravity.CENTER);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44FFFFFF),
                card(context, primary ? GREEN : SURFACE, 13, primary ? GREEN : BORDER), null));
        return button;
    }

    static Button compactButton(Context context, String title) {
        Button button = new Button(context);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setTextColor(TEXT);
        button.setMinimumHeight(dp(context, 48));
        button.setMinHeight(dp(context, 48));
        button.setMinimumWidth(dp(context, 48));
        button.setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 6));
        button.setStateListAnimator(null);
        button.setGravity(Gravity.CENTER);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44FFFFFF),
                card(context, SURFACE, 12, BORDER), null));
        return button;
    }

    static GradientDrawable card(Context context, int color, int radius, int border) {
        var shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(context, radius));
        shape.setStroke(dp(context, 1), border);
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
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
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

            textPaint.setColor(TEXT);
            textPaint.setTextSize(dp(context, 13));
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
