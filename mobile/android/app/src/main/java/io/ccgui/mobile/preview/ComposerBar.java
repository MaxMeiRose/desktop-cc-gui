package io.ccgui.mobile.preview;

import android.app.AlertDialog;
import android.text.TextUtils;
import android.widget.TextView;

import java.util.List;
import java.util.Objects;

import org.json.JSONObject;

import io.ccgui.mobile.preview.ComposerOptions.Choice;
import io.ccgui.mobile.preview.ComposerOptions.Field;
import io.ccgui.mobile.preview.ComposerOptions.Selection;

final class ComposerBar {
    private final MainActivity activity;
    private final Runnable onChange;
    private final TextView cli;
    private final TextView model;
    private final TextView effort;
    private final TextView permission;
    private Conversation target;
    private String session;
    private boolean online;
    private ComposerOptions catalog;
    private ComposerOptions modelCatalog;
    private AlertDialog dialog;
    private Runnable loading;
    private int choiceRequest;
    private Selection rendered;
    private String renderedPermission;
    private boolean renderedEditable;

    ComposerBar(MainActivity activity, Runnable onChange) {
        this.activity = activity;
        this.onChange = onChange;
        cli = activity.findViewById(R.id.composer_cli);
        model = activity.findViewById(R.id.composer_model);
        effort = activity.findViewById(R.id.composer_effort);
        permission = activity.findViewById(R.id.composer_permission);
        model.setOnClickListener(view -> choose(Field.MODEL));
        effort.setOnClickListener(view -> choose(Field.EFFORT));
        permission.setOnClickListener(view -> choose(Field.PERMISSION));
    }

    void render(Conversation conversation, boolean connected) {
        String sessionId = conversation == null ? null : conversation.sessionId;
        if (target != conversation || online != connected || !Objects.equals(session, sessionId)) {
            dismissChoice();
            catalog = null;
            modelCatalog = null;
            rendered = null;
            target = conversation;
            session = sessionId;
            online = connected;
        }
        if (target == null) return;
        Selection selected = target.sendOptions();
        String mode = Conversation.first(selected.permission, target.mobilePermissionMode);
        boolean editable = online && !target.unbound;
        if (rendered == selected && Objects.equals(mode, renderedPermission) && renderedEditable == editable) return;
        rendered = selected;
        renderedPermission = mode;
        renderedEditable = editable;
        setLabel(cli, R.string.session_info_cli, ChatPanel.engineName(target.engine), R.string.session_info_cli);
        setLabel(model, R.string.session_info_model, label(Field.MODEL, selected.model, selected.model), R.string.session_info_model);
        setLabel(effort, R.string.session_info_effort, label(Field.EFFORT, selected.effort, selected.model), R.string.composer_effort_short);
        setLabel(permission, R.string.composer_permission_short, ChatPanel.permissionLabel(activity, mode), R.string.composer_permission_short);
        setEditable(model, editable);
        setEditable(effort, editable);
        setEditable(permission, editable);
    }

    private static void setEditable(TextView view, boolean editable) {
        view.setEnabled(editable);
        view.setAlpha(editable ? 1f : 0.65f);
    }

    private void setLabel(TextView view, int field, String value, int fallback) {
        String title = value == null ? activity.getString(fallback) : value;
        if (!TextUtils.equals(view.getText(), title) || view.getContentDescription() == null) {
            view.setText(title);
            view.setContentDescription(value == null ? activity.getString(field)
                    : activity.getString(R.string.composer_value, activity.getString(field), value));
        }
    }

    private String label(Field field, String id, String selectedModel) {
        if (field == Field.PERMISSION) return ChatPanel.permissionLabel(activity, id);
        ComposerOptions source = field == Field.MODEL ? modelCatalog : catalog;
        return source == null ? id : source.label(field, id, selectedModel);
    }

    private void choose(Field field) {
        choose(field, false);
    }

    private void choose(Field field, boolean refresh) {
        if (target == null || !online || target.unbound) return;
        dismissChoice();
        Conversation requested = target;
        int ticket = choiceRequest;
        loading = () -> {
            loading = null;
            dialog = new AlertDialog.Builder(activity).setTitle(title(field)).setMessage(R.string.composer_loading)
                    .setNegativeButton(android.R.string.cancel, (picker, action) -> dismissChoice()).show();
            dialog.setOnCancelListener(picker -> dismissChoice());
        };
        model.postDelayed(loading, 150);
        ComposerCache cache = activity.historyCache().composer();
        String key = ComposerCache.key(requested, activity.hostVersion(), field == Field.MODEL ? "models" : "options");
        cache.load(key, refresh ? 0 : ComposerCache.CATALOG_AGE,
                reply -> ComposerOptions.request(activity::invoke, requested, field,
                        (options, error, uncertain) -> reply.complete(options == null ? null : options.data, error, uncertain)),
                (data, error, uncertain) -> {
                    if (ticket != choiceRequest) return;
                    dismissChoice();
                    if (!(data instanceof JSONObject)) {
                        int message = uncertain ? R.string.composer_connection_error : ComposerOptions.unsupported(error)
                                ? R.string.composer_unavailable : R.string.composer_host_error;
                        dialog = new AlertDialog.Builder(activity).setTitle(title(field))
                                .setMessage(message).setPositiveButton(android.R.string.ok, null).show();
                        return;
                    }
                    catalog = new ComposerOptions((JSONObject) data);
                    if (field == Field.MODEL) modelCatalog = catalog;
                    requested.mobilePermissionMode = Conversation.first(catalog.defaultPermission, requested.mobilePermissionMode);
                    rendered = null;
                    render(requested, online);
                    showChoices(requested, field);
                });
    }

    private void dismissChoice() {
        choiceRequest++;
        if (loading != null) model.removeCallbacks(loading);
        loading = null;
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    private void showChoices(Conversation requested, Field field) {
        Selection selected = requested.sendOptions();
        List<Choice> choices = catalog.choices(field, selected.model);
        String current = field == Field.MODEL ? selected.model : field == Field.EFFORT ? selected.effort : selected.permission;
        if (choices.isEmpty() && current == null) {
            dialog = new AlertDialog.Builder(activity).setTitle(title(field)).setMessage(R.string.composer_not_supported)
                    .setNeutralButton(R.string.composer_refresh, (picker, action) -> choose(field, true))
                    .setPositiveButton(android.R.string.ok, null).show();
            return;
        }
        String[] names = new String[choices.size() + 1];
        names[0] = activity.getString(field == Field.MODEL ? R.string.composer_keep
                : field == Field.EFFORT ? R.string.composer_default_effort : R.string.composer_default_permission);
        int checked = current == null ? 0 : -1;
        for (int index = 0; index < choices.size(); index++) {
            Choice choice = choices.get(index);
            names[index + 1] = field == Field.PERMISSION ? ChatPanel.permissionLabel(activity, choice.id) : choice.label;
            if (choice.id.equals(current)) checked = index + 1;
        }
        dialog = new AlertDialog.Builder(activity).setTitle(title(field))
                .setSingleChoiceItems(names, checked, (picker, index) -> {
                    picker.dismiss();
                    String value = index == 0 ? null : choices.get(index - 1).id;
                    if (field == Field.PERMISSION && "bypass".equals(value) && !value.equals(current)) {
                        dialog = new AlertDialog.Builder(activity).setTitle(R.string.session_permission_bypass)
                                .setMessage(R.string.composer_bypass_prompt).setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(android.R.string.ok, (confirmation, action) -> select(requested, field, value)).show();
                    } else select(requested, field, value);
                }).setNeutralButton(R.string.composer_refresh, (picker, action) -> choose(field, true))
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void select(Conversation requested, Field field, String value) {
        if (target != requested || !online || target.unbound) return;
        requested.chooseOption(field, value);
        render(requested, online);
        onChange.run();
    }

    private int title(Field field) {
        switch (field) {
            case MODEL: return R.string.session_info_model;
            case EFFORT: return R.string.session_info_effort;
            case PERMISSION: return R.string.composer_permission_short;
            default: throw new AssertionError(field);
        }
    }
}
