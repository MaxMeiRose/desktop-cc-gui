package io.ccgui.mobile.preview;

import android.app.AlertDialog;
import android.graphics.Typeface;
import android.graphics.drawable.InsetDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

final class SessionTabs {
    private final MainActivity activity;
    private final View strip;
    private final View overview;
    private final HorizontalScrollView viewport;
    private final LinearLayout list;
    private final Consumer<Conversation> select;
    private final ArrayList<Conversation> sessions = new ArrayList<>();
    private final ArrayList<Tab> tabs = new ArrayList<>();
    private Conversation selected;
    private boolean online;

    SessionTabs(MainActivity activity, View root, Consumer<Conversation> select) {
        this.activity = activity;
        this.select = select;
        strip = root.findViewById(R.id.session_strip);
        overview = root.findViewById(R.id.open_sessions);
        viewport = root.findViewById(R.id.session_switcher);
        list = root.findViewById(R.id.session_tab_list);
        overview.setOnClickListener(view -> showOverview());
    }

    void render(List<Conversation> open, Conversation current, boolean online) {
        if (!sessions.equals(open)) {
            sessions.clear();
            sessions.addAll(open);
            tabs.clear();
            list.removeAllViews();
            for (Conversation item : open) tabs.add(new Tab(item));
        }
        this.online = online;
        strip.setVisibility(current != null && open.size() > 1 ? View.VISIBLE : View.GONE);
        overview.setVisibility(open.size() > 1 ? View.VISIBLE : View.GONE);
        Tab activeTab = null;
        for (Tab tab : tabs) {
            tab.bind(tab.session == current, online);
            if (tab.session == current) activeTab = tab;
        }
        boolean changed = selected != current;
        selected = current;
        if (changed && activeTab != null) {
            View target = activeTab.root;
            viewport.post(() -> {
                if (selected != current || strip.getVisibility() != View.VISIBLE || target.getParent() != list) return;
                int left = target.getLeft();
                int visibleStart = viewport.getScrollX();
                int visibleEnd = visibleStart + viewport.getWidth();
                if (left < visibleStart || target.getRight() > visibleEnd) {
                    viewport.smoothScrollTo(left - (viewport.getWidth() - target.getWidth()) / 3, 0);
                }
            });
        }
    }

    private void showOverview() {
        List<Conversation> snapshot = new ArrayList<>(sessions);
        if (snapshot.size() < 2) return;
        CharSequence[] labels = new CharSequence[snapshot.size()];
        for (int index = 0; index < snapshot.size(); index++) {
            Conversation item = snapshot.get(index);
            labels[index] = ChatPanel.conversationName(item) + "\n" + activity.getString(R.string.conversation_subtitle,
                    detail(item, online), ChatPanel.engineName(item.engine));
        }
        new AlertDialog.Builder(activity).setTitle(R.string.open_sessions)
                .setSingleChoiceItems(labels, snapshot.indexOf(selected), (dialog, index) -> {
                    dialog.dismiss();
                    Conversation item = snapshot.get(index);
                    if (sessions.contains(item)) select.accept(item);
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private String detail(Conversation item, boolean connected) {
        String workspace = ChatPanel.workspaceName(item);
        return connected && item.active != null ? activity.getString(R.string.session_working_label, workspace) : workspace;
    }

    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }

    private final class Tab {
        final Conversation session;
        final LinearLayout root = new LinearLayout(activity);
        final TextView title = new TextView(activity);
        final TextView subtitle = new TextView(activity);
        Boolean wasSelected;

        Tab(Conversation session) {
            this.session = session;
            root.setOrientation(LinearLayout.VERTICAL);
            root.setGravity(Gravity.CENTER_VERTICAL);
            root.setMinimumHeight(dp(48));
            root.setFocusable(true);
            root.setOnClickListener(view -> select.accept(session));
            title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            title.setTextSize(12);
            subtitle.setTextSize(11);
            for (TextView text : new TextView[] {title, subtitle}) {
                text.setSingleLine(true);
                text.setEllipsize(TextUtils.TruncateAt.END);
                text.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                root.addView(text, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(dp(116), ViewGroup.LayoutParams.WRAP_CONTENT);
            placement.setMarginEnd(dp(7));
            list.addView(root, placement);
        }

        void bind(boolean selected, boolean online) {
            if (wasSelected == null || wasSelected != selected) {
                wasSelected = selected;
                int background = selected ? R.drawable.bg_session_tab_selected : R.drawable.bg_session_tab;
                root.setBackground(new InsetDrawable(activity.getDrawable(background), 0, dp(4), 0, dp(4)));
                root.setPaddingRelative(dp(8), dp(5), dp(8), dp(5));
                root.setSelected(selected);
                title.setTextColor(activity.getColor(selected ? R.color.accent : R.color.text_primary));
            }
            String sessionLabel = ChatPanel.conversationName(session);
            boolean running = online && session.active != null;
            String detail = detail(session, online);
            if (!TextUtils.equals(title.getText(), sessionLabel)) title.setText(sessionLabel);
            if (!TextUtils.equals(subtitle.getText(), detail)) {
                subtitle.setText(detail);
                subtitle.setTextColor(activity.getColor(running ? R.color.accent : R.color.text_secondary));
            }
            String description = activity.getString(R.string.conversation_subtitle, sessionLabel, detail);
            if (!TextUtils.equals(root.getContentDescription(), description)) root.setContentDescription(description);
        }
    }
}
