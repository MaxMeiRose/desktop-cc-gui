package io.ccgui.mobile.preview;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.json.JSONArray;
import org.json.JSONObject;

final class ComposerOptions {
    private static final String MODERN = "get_mobile_composer_options";
    private static final String ENGINES = "list_engines";
    private static final String MODELS = "list_engine_models";

    enum Field { MODEL, EFFORT, PERMISSION }

    interface Transport { void invoke(String command, JSONObject args, RemoteClient.Reply reply); }

    interface CatalogReply { void complete(ComposerOptions options, String error, boolean uncertain); }

    static void request(Transport transport, Conversation session, Field field, CatalogReply reply) {
        transport.invoke(MODERN, RemoteClient.object("engine", session.engine, "sessionId", session.sessionId,
                "workspacePath", session.workspace, "providerId", session.provider, "includeModels", field == Field.MODEL),
                (data, error, uncertain) -> {
                    if (data instanceof JSONObject && !uncertain && error == null) {
                        reply.complete(new ComposerOptions((JSONObject) data), null, false);
                    } else if (!uncertain && missing(error, MODERN)) {
                        requestLegacy(transport, session, field, reply);
                    } else reply.complete(null, error, uncertain);
                });
    }

    static boolean unsupported(String error) {
        return missing(error, MODERN) || missing(error, ENGINES) || missing(error, MODELS);
    }

    private static boolean missing(String error, String command) {
        return ("unknown command: " + command).equals(error);
    }

    private static void requestLegacy(Transport transport, Conversation session, Field field, CatalogReply reply) {
        if (field == Field.MODEL) {
            transport.invoke(MODELS, RemoteClient.object("engine", session.engine, "workspace", session.workspace),
                    (data, error, uncertain) -> {
                        JSONArray models = data instanceof JSONObject ? ((JSONObject) data).optJSONArray("models") : null;
                        if (models == null || uncertain || error != null) {
                            reply.complete(null, error, uncertain);
                            return;
                        }
                        JSONArray choices = new JSONArray();
                        for (int index = 0; index < models.length(); index++) {
                            JSONObject model = models.optJSONObject(index);
                            if (model == null) continue;
                            choices.put(RemoteClient.object("id", Conversation.text(model, "id"), "label", Conversation.text(model, "name"),
                                    "efforts", model.optJSONArray("efforts")));
                        }
                        reply.complete(new ComposerOptions(RemoteClient.object("models", choices)), null, false);
                    });
            return;
        }
        transport.invoke(ENGINES, RemoteClient.object(), (data, error, uncertain) -> {
            if (!(data instanceof JSONArray) || uncertain || error != null) {
                reply.complete(null, error, uncertain);
                return;
            }
            JSONArray engines = (JSONArray) data;
            for (int index = 0; index < engines.length(); index++) {
                JSONObject engine = engines.optJSONObject(index);
                if (engine == null || !session.engine.equals(engine.optString("id")) || !engine.optBoolean("enabled", true)) continue;
                JSONArray reported = engine.optJSONArray("permissions");
                JSONArray permissions = new JSONArray();
                JSONObject plan = engine.optJSONObject("plan");
                for (int mode = 0; reported != null && mode < reported.length(); mode++) {
                    Object item = reported.opt(mode);
                    if (!(item instanceof String)) continue;
                    String permission = (String) item;
                    if ("plan".equals(permission) && (plan == null || "unavailable".equals(plan.optString("kind"))
                            || ("omp".equals(session.engine) && session.sessionId != null))) continue;
                    if (!permission.isEmpty()) permissions.put(permission);
                }
                JSONArray efforts = new JSONArray();
                if (engine.optBoolean("supportsEffort")) {
                    for (String effort : new String[]{"low", "medium", "high", "xhigh", "max", "ultra"}) efforts.put(effort);
                }
                reply.complete(new ComposerOptions(RemoteClient.object("efforts", efforts, "permissions", permissions)), null, false);
                return;
            }
            reply.complete(null, null, false);
        });
    }

    static final class Choice {
        final String id;
        final String label;
        final List<Choice> efforts;

        Choice(String id, String label, List<Choice> efforts) {
            this.id = id;
            this.label = label;
            this.efforts = efforts;
        }
    }

    static final class Selection {
        final String model;
        final String effort;
        final String permission;
        private final boolean modelOverride;
        private final boolean effortOverride;

        Selection(String model, String effort, String permission) {
            this(model, effort, permission, false, false);
        }

        private Selection(String model, String effort, String permission, boolean modelOverride, boolean effortOverride) {
            this.model = model;
            this.effort = effort;
            this.permission = permission;
            this.modelOverride = modelOverride;
            this.effortOverride = effortOverride;
        }

        Selection select(Field field, String value, String initialModel, String initialEffort) {
            switch (field) {
                case MODEL:
                    if (value == null) {
                        return Objects.equals(model, initialModel)
                                ? new Selection(initialModel, effort, permission, false, effortOverride)
                                : new Selection(initialModel, initialEffort, permission);
                    }
                    boolean sameModel = Objects.equals(value, model);
                    return new Selection(value, sameModel ? effort : null, permission, true, !sameModel || effortOverride);
                case EFFORT: return new Selection(model, value, permission, modelOverride, true);
                case PERMISSION: return new Selection(model, effort, value, modelOverride, effortOverride);
                default: throw new AssertionError(field);
            }
        }

        private boolean hasOverrides() { return modelOverride || effortOverride || permission != null; }

        private Selection withDefaults(Selection initial) {
            String inheritedEffort = modelOverride && !Objects.equals(model, initial.model) ? null : initial.effort;
            return new Selection(modelOverride ? model : initial.model, effortOverride ? effort : inheritedEffort,
                    permission, modelOverride, effortOverride);
        }

        JSONObject encode() {
            return RemoteClient.object("model", modelOverride ? model : null, "effort", effortOverride ? effort : null,
                    "effortOverride", effortOverride ? true : null, "permission", permission);
        }

        static Selection decode(JSONObject row) {
            if (row == null) return null;
            String model = Conversation.text(row, "model");
            return new Selection(model, Conversation.text(row, "effort"), Conversation.text(row, "permission"),
                    model != null, row.optBoolean("effortOverride"));
        }
    }

    static final class Saved {
        private static final int LIMIT = 32;
        private final LinkedHashMap<String, Selection> sessions = new LinkedHashMap<>();

        Saved(JSONObject data) {
            if (data == null) return;
            Iterator<String> keys = data.keys();
            while (keys.hasNext() && sessions.size() < LIMIT) {
                String key = keys.next();
                Selection selection = Selection.decode(data.optJSONObject(key));
                if (selection != null) sessions.put(key, selection);
            }
        }

        void restore(Conversation conversation) {
            if (conversation.sessionId != null && conversation.composerSelection == null) {
                Selection saved = sessions.get(key(conversation));
                if (saved != null) conversation.composerSelection = saved.withDefaults(conversation.sendOptions());
            }
        }

        void remember(Conversation conversation) {
            if (conversation.sessionId == null || conversation.composerSelection == null) return;
            String key = key(conversation);
            sessions.remove(key);
            if (!conversation.composerSelection.hasOverrides()) return;
            sessions.put(key, conversation.composerSelection);
            if (sessions.size() > LIMIT) sessions.remove(sessions.keySet().iterator().next());
        }

        JSONObject encode() {
            Map<String, JSONObject> data = new LinkedHashMap<>();
            sessions.forEach((key, value) -> data.put(key, value.encode()));
            return new JSONObject(data);
        }

        private static String key(Conversation session) { return session.engine + ":" + session.sessionId; }
    }

    final String defaultPermission;
    final JSONObject data;
    private final List<Choice> models;
    private final List<Choice> efforts;
    private final List<Choice> permissions;

    ComposerOptions(JSONObject data) {
        this.data = data;
        defaultPermission = Conversation.text(data, "mobilePermissionMode");
        models = parse(data.optJSONArray("models"));
        efforts = parse(data.optJSONArray("efforts"));
        permissions = parse(data.optJSONArray("permissions"));
    }

    List<Choice> choices(Field field, String model) {
        switch (field) {
            case MODEL: return models;
            case EFFORT:
                Choice selected = find(models, model);
                return selected != null && selected.efforts != null ? selected.efforts : efforts;
            case PERMISSION: return permissions;
            default: throw new AssertionError(field);
        }
    }

    String label(Field field, String value, String model) {
        Choice choice = find(choices(field, model), value);
        return choice == null ? value : choice.label;
    }

    private static Choice find(List<Choice> choices, String id) {
        if (id == null) return null;
        for (Choice choice : choices) if (id.equals(choice.id)) return choice;
        return null;
    }

    private static List<Choice> parse(JSONArray source) {
        if (source == null) return Collections.emptyList();
        ArrayList<Choice> choices = new ArrayList<>(source.length());
        for (int index = 0; index < source.length(); index++) {
            JSONObject row = source.optJSONObject(index);
            String id = row == null ? source.optString(index, "") : Conversation.text(row, "id");
            if (id == null || id.isEmpty() || find(choices, id) != null) continue;
            String label = row == null ? id : Conversation.first(Conversation.text(row, "label"), id);
            JSONArray levels = row == null ? null : row.optJSONArray("efforts");
            choices.add(new Choice(id, label, levels == null ? null : parse(levels)));
        }
        return choices;
    }
}
