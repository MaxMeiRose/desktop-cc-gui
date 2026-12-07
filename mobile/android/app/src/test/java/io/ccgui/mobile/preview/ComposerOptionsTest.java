package io.ccgui.mobile.preview;

import org.json.JSONArray;
import org.json.JSONObject;

import io.ccgui.mobile.preview.ComposerOptions.Field;

public final class ComposerOptionsTest {
    private static int checks;

    public static void main(String[] args) throws Exception {
        Conversation target = conversation("codex", "first");
        Conversation other = conversation("codex", "second");
        target.chooseOption(Field.MODEL, "new-model");
        check(target.sendOptions().effort == null, "switching model clears the previous reasoning level");
        target.chooseOption(Field.EFFORT, "max");
        target.chooseOption(Field.PERMISSION, "manual");
        JSONObject sent = target.sendArgs("run", "continue");
        check("first".equals(sent.getString("sessionId")) && "codex".equals(sent.getString("engine"))
                && "local-channel".equals(sent.getString("providerId")), "settings keep the existing session, CLI and channel");
        check("new-model".equals(sent.getString("model")) && "max".equals(sent.getString("effort"))
                && "manual".equals(sent.getString("permission")), "send contains all selected options");
        check(other.sendOptions().permission == null && "initial-model".equals(other.sendOptions().model), "other conversations keep their own options");

        ComposerOptions.Saved saved = new ComposerOptions.Saved(null);
        saved.remember(target);
        other.chooseOption(Field.PERMISSION, "auto");
        saved.remember(other);
        StartupProfile profile = new StartupProfile(RemoteAddress.fromInput("http://192.168.1.7:8000/?token=sample-token"), null, saved.encode());
        ComposerOptions.Saved restored = new ComposerOptions.Saved(StartupProfile.decode(profile.encode()).composerSelections);
        Conversation reopened = conversation("codex", "first");
        restored.restore(reopened);
        check("new-model".equals(reopened.sendOptions().model) && "manual".equals(reopened.sendOptions().permission),
                "the same session restores selections after restarting");
        Conversation changedOnDesktop = new Conversation("codex", "D:/workspace", "second", null,
                "local-channel", "desktop-model", "medium", null);
        restored.restore(changedOnDesktop);
        check("desktop-model".equals(changedOnDesktop.sendOptions().model) && "medium".equals(changedOnDesktop.sendOptions().effort)
                && "auto".equals(changedOnDesktop.sendOptions().permission), "permission-only changes do not freeze inherited settings");
        Conversation differentCli = conversation("claude", "first");
        restored.restore(differentCli);
        check(differentCli.sendOptions().permission == null, "matching session ids on different CLIs cannot share settings");

        target.chooseOption(Field.MODEL, null);
        target.chooseOption(Field.PERMISSION, null);
        check("initial-model".equals(target.sendOptions().model) && "high".equals(target.sendOptions().effort)
                && !target.sendArgs("another-run", "more").has("mobileComposer"), "defaults restore the original send options");
        saved.remember(target);
        check(!saved.encode().has("codex:first"), "restoring defaults clears persisted overrides");
        check("new-model".equals(sent.getString("model")) && "manual".equals(sent.getString("permission")),
                "editing settings never modifies a sent turn");

        JSONObject options = RemoteClient.object("models", new JSONArray()
                        .put(RemoteClient.object("id", "specific", "label", "Specific", "efforts", new JSONArray().put("high")))
                        .put(RemoteClient.object("id", "unsupported", "efforts", new JSONArray())),
                "efforts", new JSONArray().put("low").put("medium"), "permissions", new JSONArray().put("auto"));
        ComposerOptions catalog = new ComposerOptions(options);
        check(catalog.choices(Field.EFFORT, "specific").size() == 1
                && "high".equals(catalog.choices(Field.EFFORT, "specific").get(0).id), "model-specific effort choices take precedence");
        check(catalog.choices(Field.EFFORT, "unsupported").isEmpty(), "unsupported models do not inherit effort choices");
        check(catalog.choices(Field.EFFORT, null).size() == 2, "CLI effort choices are available for defaults");

        target.loaded = true;
        check(target.canSend() && !target.canStop(), "ready conversation offers send");
        Conversation.Run running = target.begin("running", "prompt");
        check(!target.canSend() && target.canStop(), "an active phone run offers stop");
        running.stopRequested = true;
        check(!target.canSend() && !target.canStop(), "a stop request disables duplicate submissions");
        other.loaded = true;
        other.begin("other-run", null);
        check(!other.canSend() && !other.canStop(), "another device's active run does not grant control");
        System.out.println("ComposerOptions: " + checks + " checks passed");
    }

    private static Conversation conversation(String engine, String session) {
        return new Conversation(engine, "D:/workspace", session, null, "local-channel", "initial-model", "high", null);
    }

    private static void check(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
        checks++;
    }
}
