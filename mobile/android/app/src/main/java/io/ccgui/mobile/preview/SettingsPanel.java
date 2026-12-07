package io.ccgui.mobile.preview;

import android.app.AlertDialog;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;
import java.util.function.Consumer;

final class SettingsPanel {
    private final MainActivity activity;
    private final View panel;
    private final View back;
    private final ScrollView scroll;
    private final LinearLayout content;
    private final TextView state;
    private final TextView host;
    private final TextView transport;
    private final TextView encoding;
    private final TextView desktop;
    private final TextView warning;
    private final Button retry;
    private final TextView cacheUsage;
    private final TextView cacheLimit;
    private final ImageButton changeCache;
    private final ImageButton clearCache;
    private boolean changingCache;
    private int cacheRequest;
    final String versionName;

    SettingsPanel(MainActivity activity, Runnable close, Runnable reconnect, Runnable disconnect) {
        this.activity = activity;
        panel = activity.findViewById(R.id.settings_panel);
        back = activity.findViewById(R.id.settings_back);
        scroll = activity.findViewById(R.id.settings_scroll);
        content = activity.findViewById(R.id.settings_content);
        back.setOnClickListener(view -> close.run());

        LinearLayout device = card(R.string.settings_device);
        row(device, R.string.settings_model).setText(deviceName());
        row(device, R.string.settings_os).setText(activity.getString(R.string.settings_os_value, Build.VERSION.RELEASE, Build.VERSION.SDK_INT));

        LinearLayout connection = card(R.string.settings_connection);
        state = row(connection, R.string.settings_status);
        host = row(connection, R.string.settings_address);
        transport = row(connection, R.string.settings_transport);
        encoding = row(connection, R.string.settings_encoding);
        desktop = row(connection, R.string.settings_desktop_version);
        warning = note(connection, "");
        retry = action(connection, R.string.retry, reconnect);

        LinearLayout storage = card(R.string.settings_cache);
        clearCache = cacheAction(R.drawable.ic_cache_clear, R.string.settings_cache_clear, this::confirmClearCache);
        changeCache = cacheAction(R.drawable.ic_cache_limit, R.string.settings_cache_change, this::chooseCacheLimit);
        cacheUsage = row(storage, R.string.settings_cache_usage, clearCache);
        cacheLimit = row(storage, R.string.settings_cache_limit, changeCache);

        PackageInfo info = packageInfo();
        versionName = info == null || info.versionName == null ? "" : info.versionName;
        LinearLayout app = card(R.string.settings_app);
        if (info != null) {
            long build = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            row(app, R.string.settings_app_version).setText(activity.getString(R.string.settings_version_value, versionName, build));
        } else row(app, R.string.settings_app_version).setText(R.string.settings_unavailable);
        row(app, R.string.settings_package).setText(activity.getPackageName());

        LinearLayout updates = card(R.string.settings_updates);
        row(updates, R.string.settings_release_channel).setText(R.string.settings_preview);
        note(updates, activity.getString(R.string.settings_update_help));
        action(content, R.string.disconnect, () -> new AlertDialog.Builder(activity)
                .setTitle(R.string.disconnect).setMessage(R.string.settings_disconnect_help)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.disconnect, (dialog, which) -> disconnect.run()).show());
    }

    boolean isOpen() { return panel.getVisibility() == View.VISIBLE; }

    void show() {
        panel.setVisibility(View.VISIBLE);
        scroll.scrollTo(0, 0);
        back.requestFocus();
        if (!changingCache) cacheOperation(false, activity.historyCache()::usage);
    }

    void close() { panel.setVisibility(View.GONE); }

    private String cacheLimitLabel(int megabytes) {
        return activity.getString(megabytes == 0 ? R.string.settings_cache_disabled : R.string.settings_cache_mb, megabytes);
    }

    private void chooseCacheLimit() {
        int selected = -1;
        int[] limits = HistoryCache.LIMITS_MB;
        String[] labels = new String[limits.length];
        for (int index = 0; index < limits.length; index++) {
            labels[index] = cacheLimitLabel(limits[index]);
            if (limits[index] == activity.historyCache().limit()) selected = index;
        }
        new AlertDialog.Builder(activity).setTitle(R.string.settings_cache_limit).setSingleChoiceItems(labels, selected, (dialog, index) -> {
            dialog.dismiss();
            if (limits[index] != activity.historyCache().limit()) {
                cacheOperation(true, reply -> activity.historyCache().resize(limits[index], reply));
            }
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void confirmClearCache() {
        new AlertDialog.Builder(activity).setTitle(R.string.settings_cache_clear)
                .setMessage(R.string.settings_cache_clear_help).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.settings_cache_clear, (dialog, which) -> cacheOperation(true, activity.historyCache()::clear))
                .show();
    }

    private void cacheOperation(boolean change, Consumer<Consumer<Long>> operation) {
        int ticket = ++cacheRequest;
        changingCache = change;
        setCacheActionsEnabled(!change);
        cacheLimit.setText(cacheLimitLabel(activity.historyCache().limit()));
        cacheUsage.setText(R.string.settings_cache_measuring);
        operation.accept(bytes -> {
            if (cacheRequest != ticket) return;
            changingCache = false;
            cacheLimit.setText(cacheLimitLabel(activity.historyCache().limit()));
            cacheUsage.setText(bytes != null ? Formatter.formatFileSize(activity, bytes)
                    : activity.getString(change ? R.string.settings_cache_failed : R.string.settings_unavailable));
            setCacheActionsEnabled(true);
        });
    }

    private void setCacheActionsEnabled(boolean enabled) {
        changeCache.setEnabled(enabled);
        clearCache.setEnabled(enabled);
        changeCache.setAlpha(enabled ? 1f : 0.5f);
        clearCache.setAlpha(enabled ? 1f : 0.5f);
    }

    void update(RemoteAddress address, RemoteClient.Status status, boolean busy, boolean gzip, String desktopVersion, int message) {
        boolean connected = status == RemoteClient.Status.READY;
        state.setText(connected ? R.string.settings_connected : busy ? R.string.settings_connecting : R.string.not_connected);
        state.setTextColor(activity.getColor(connected ? R.color.accent : R.color.text_primary));
        host.setText(address == null ? activity.getString(R.string.settings_unavailable) : address.origin());
        transport.setText(address == null ? R.string.settings_unavailable
                : address.usesRelay() ? R.string.settings_relay : R.string.settings_direct);
        encoding.setText(connected ? gzip ? R.string.settings_gzip : R.string.settings_json : R.string.settings_unavailable);
        desktop.setText(desktopVersion == null ? activity.getString(R.string.settings_unavailable) : desktopVersion);
        boolean showWarning = !connected && !busy && status != null;
        warning.setVisibility(showWarning ? View.VISIBLE : View.GONE);
        if (showWarning) warning.setText(message);
        retry.setVisibility(address != null && !connected && !busy ? View.VISIBLE : View.GONE);
    }

    private LinearLayout card(int title) {
        TextView heading = label(14, R.color.text_primary);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        heading.setText(title);
        heading.setPaddingRelative(dp(2), dp(5), 0, dp(7));
        content.addView(heading, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPaddingRelative(dp(13), dp(4), dp(13), dp(4));
        card.setBackgroundResource(R.drawable.bg_settings_card);
        LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        placement.bottomMargin = dp(13);
        content.addView(card, placement);
        return card;
    }

    private TextView row(LinearLayout card, int name) {
        return row(card, name, null);
    }

    private TextView row(LinearLayout card, int name, ImageButton action) {
        if (card.getChildCount() != 0) {
            View divider = new View(activity);
            divider.setBackgroundColor(activity.getColor(R.color.border));
            card.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        }
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(43));
        int verticalPadding = dp(action == null ? 8 : 2);
        row.setPadding(0, verticalPadding, 0, verticalPadding);
        card.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView label = label(13, R.color.text_secondary);
        label.setText(name);
        row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 40));
        TextView value = label(13, R.color.text_primary);
        value.setGravity(Gravity.END);
        value.setTextIsSelectable(true);
        LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 60);
        placement.setMarginStart(dp(12));
        row.addView(value, placement);
        if (action != null) {
            LinearLayout.LayoutParams iconPlacement = new LinearLayout.LayoutParams(dp(40), dp(40));
            iconPlacement.setMarginStart(dp(3));
            row.addView(action, iconPlacement);
        }
        return value;
    }

    private ImageButton cacheAction(int icon, int title, Runnable action) {
        ImageButton button = new ImageButton(activity, null, 0, R.style.IconAction_Inline);
        button.setImageResource(icon);
        CharSequence label = activity.getText(title);
        button.setContentDescription(label);
        button.setTooltipText(label);
        button.setPadding(dp(11), dp(11), dp(11), dp(11));
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private TextView note(LinearLayout card, String text) {
        TextView note = label(13, R.color.text_secondary);
        note.setText(text);
        note.setPadding(0, dp(8), 0, dp(10));
        card.addView(note, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return note;
    }

    private Button action(LinearLayout card, int title, Runnable action) {
        Button button = new Button(activity, null, 0, R.style.ActionButton);
        button.setText(title);
        button.setOnClickListener(view -> action.run());
        LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        placement.topMargin = dp(4);
        placement.bottomMargin = dp(5);
        card.addView(button, placement);
        return button;
    }

    private TextView label(int size, int color) {
        TextView label = new TextView(activity);
        label.setTextSize(size);
        label.setTextColor(activity.getColor(color));
        return label;
    }

    private PackageInfo packageInfo() {
        try {
            return activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
        } catch (PackageManager.NameNotFoundException unknown) {
            return null;
        }
    }

    private static String deviceName() {
        String model = Build.MODEL;
        String brand = Build.MANUFACTURER;
        return model.toLowerCase(Locale.ROOT).startsWith(brand.toLowerCase(Locale.ROOT)) ? model : brand + " " + model;
    }

    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
}
