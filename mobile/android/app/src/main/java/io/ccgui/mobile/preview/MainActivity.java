package io.ccgui.mobile.preview;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.method.PasswordTransformationMethod;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.textfield.TextInputLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String PREFERENCES = "connection";
    private static final String LAST_ORIGIN = "last_origin";
    private final ExecutorService setup = Executors.newSingleThreadExecutor(job -> new Thread(job, "ccgui-connect"));
    private final ConnectionFlow flow = new ConnectionFlow();
    private View form;
    private View session;
    private View feedback;
    private View progress;
    private View pasteLink;
    private View cancelConnection;
    private EditText link;
    private EditText authorization;
    private TextInputLayout linkField;
    private TextInputLayout authorizationField;
    private TextView connectionMessage;
    private TextView conversationConnectionNotice;
    private Button connectButton;
    private ImageButton connectionSettings;
    private DeviceCredentialStore credentials;
    private PhoneHistoryCache historyCache;
    private ChatPanel chat;
    private SettingsPanel settings;
    private RemoteAddress address;
    private String cacheScope;
    private String desktopVersion;
    private RemoteClient client;
    private StartupProfile.Destination destination;
    private ComposerOptions.Saved composerSelections = new ComposerOptions.Saved(null);
    private boolean authorized;
    private boolean refreshAfterReady;
    private boolean saveWarning;
    private boolean gzip;
    private int generation;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        View root = findViewById(R.id.root);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            getWindow().setStatusBarColor(Color.TRANSPARENT);
            getWindow().setNavigationBarColor(Color.TRANSPARENT);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets safeArea = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom);
                return WindowInsets.CONSUMED;
            });
            root.requestApplyInsets();
        }
        form = findViewById(R.id.connection_panel);
        session = findViewById(R.id.session_panel);
        feedback = findViewById(R.id.connection_feedback);
        progress = findViewById(R.id.connection_progress);
        pasteLink = findViewById(R.id.paste);
        cancelConnection = findViewById(R.id.cancel_connection);
        link = findViewById(R.id.link);
        authorization = findViewById(R.id.authorization_code);
        linkField = findViewById(R.id.link_field);
        authorizationField = findViewById(R.id.authorization_field);
        connectionMessage = findViewById(R.id.connection_message);
        conversationConnectionNotice = findViewById(R.id.conversation_connection_notice);
        connectButton = findViewById(R.id.connect);
        connectionSettings = findViewById(R.id.connection_settings);
        credentials = new DeviceCredentialStore(getApplicationContext());
        historyCache = new PhoneHistoryCache(this, credentials);
        chat = new ChatPanel(this);
        settings = new SettingsPanel(this, this::closeSettings, this::retryConnection, this::disconnect);

        link.setText(getSharedPreferences(PREFERENCES, MODE_PRIVATE).getString(LAST_ORIGIN, ""));
        link.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        authorization.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        TextWatcher clearErrors = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable text) {
                linkField.setError(null);
                authorizationField.setError(null);
            }
        };
        link.addTextChangedListener(clearErrors);
        authorization.addTextChangedListener(clearErrors);
        link.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_NEXT) return false;
            authorization.requestFocus();
            return true;
        });
        authorization.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_GO) return false;
            connect();
            return true;
        });
        pasteLink.setOnClickListener(view -> paste());
        connectButton.setOnClickListener(view -> connect());
        cancelConnection.setOnClickListener(view -> cancelAttempt());
        connectionSettings.setOnClickListener(view -> showConnectionSettings());
        conversationConnectionNotice.setOnClickListener(view -> showConnectionSettings());
        root.requestFocus();
        restoreStartup();
    }

    private void restoreStartup() {
        int ticket = generation;
        String initial = link.getText().toString();
        setup.execute(() -> {
            StartupProfile profile = credentials.loadStartup();
            if (profile == null) return;
            post(ticket, () -> {
                if (address == null && !link.hasFocus() && !authorization.hasFocus() && authorization.length() == 0
                        && initial.contentEquals(link.getText())) {
                    link.setText(profile.address.origin());
                    openConnection(profile.address, profile, null);
                }
            });
        });
    }

    private void paste() {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        ClipData clip = clipboard == null ? null : clipboard.getPrimaryClip();
        CharSequence text = clip == null || clip.getItemCount() == 0 ? null : clip.getItemAt(0).getText();
        if (text == null || text.toString().trim().isEmpty()) {
            showFeedback(R.string.error_clipboard, false, true);
            return;
        }
        link.setText(text.toString().trim());
        link.setSelection(link.length());
        hideAuthorization();
        authorization.setText("");
        feedback.setVisibility(View.GONE);
    }

    private void connect() {
        if (!flow.inForm() || flow.busy()) return;
        RemoteAddress.Form request;
        try {
            request = RemoteAddress.fromForm(link.getText().toString(), authorization.getText().toString());
        } catch (RemoteAddress.Invalid invalid) {
            feedback.setVisibility(View.GONE);
            switch (invalid.problem) {
                case CLEARTEXT: linkField.setError(getText(R.string.error_cleartext)); break;
                case TOKEN: authorizationField.setError(getText(R.string.error_token)); break;
                case PAIRING_CODE: authorizationField.setError(getText(R.string.error_pair_format)); break;
                default: linkField.setError(getText(R.string.error_address));
            }
            return;
        }
        openConnection(request.address, null, request.pairingCode);
    }

    private void openConnection(RemoteAddress selected, StartupProfile saved, String pairingCode) {
        boolean sameHost = address != null && pairingCode == null && address.reconnectUrl().equals(selected.reconnectUrl());
        refreshAfterReady = sameHost && (authorized || refreshAfterReady);
        disposeClient();
        if (!sameHost) {
            chat.reset();
            destination = saved == null ? null : saved.destination;
            composerSelections = new ComposerOptions.Saved(saved == null ? null : saved.composerSelections);
            desktopVersion = null;
            setCacheScope(saved == null ? null : saved.cacheScope);
        }
        address = selected;
        authorized = false;
        saveWarning = false;
        hideKeyboard();
        findViewById(R.id.root).requestFocus();
        flow.begin(saved != null);
        if (saved != null) chat.showLanding();
        startClient(pairingCode);
    }

    private void startClient(String pairingCode) {
        RemoteAddress selected = address;
        if (selected == null || client != null) return;
        int ticket = ++generation;
        renderStatus(RemoteClient.Status.CONNECTING, false);
        setup.execute(() -> {
            try {
                String remembered = selected.usesRelay() ? credentials.load(selected.origin()) : null;
                if (selected.usesRelay() && remembered == null && pairingCode == null) {
                    post(ticket, () -> renderStatus(RemoteClient.Status.PAIR, false));
                    return;
                }
                String agent = "CC-GUI-Mobile" + (settings.versionName.isEmpty() ? "" : "/" + settings.versionName) + " (Android)";
                RemoteClient fresh = new RemoteClient(selected, agent, remembered,
                        value -> credentials.save(selected.origin(), value), new RemoteClient.Listener() {
                    @Override public void status(RemoteClient.Status next, boolean gzip) {
                        post(ticket, () -> renderStatus(next, gzip));
                    }

                    @Override public void events(JSONArray events) {
                        post(ticket, () -> chat.events(events));
                    }

                    @Override public void resync() {
                        post(ticket, chat::resync);
                    }

                    @Override public void directoryChanged() {
                        post(ticket, chat::directoryChanged);
                    }

                    @Override public void hostVersion(String version) {
                        post(ticket, () -> {
                            desktopVersion = version;
                            updateSettings();
                        });
                    }
                });
                runOnUiThread(() -> {
                    if (generation != ticket) {
                        fresh.close();
                        return;
                    }
                    client = fresh;
                    client.connect(pairingCode);
                });
            } catch (RuntimeException unavailable) {
                post(ticket, () -> renderStatus(RemoteClient.Status.NETWORK_ERROR, false));
            }
        });
    }

    void invoke(String command, JSONObject args, RemoteClient.Reply reply) {
        if (client == null || flow.status() != RemoteClient.Status.READY) {
            reply.complete(null, null, false);
            return;
        }
        int ticket = generation;
        client.invoke(command, args, (value, error, uncertain) -> post(ticket, () -> reply.complete(value, error, uncertain)));
    }

    private void post(int ticket, Runnable action) {
        runOnUiThread(() -> { if (generation == ticket) action.run(); });
    }

    void rememberConversation(String name, Conversation conversation) {
        composerSelections.remember(conversation);
        destination = StartupProfile.Destination.forConversation(name, conversation);
        persistStartup();
    }

    void restoreComposer(Conversation conversation) { composerSelections.restore(conversation); }

    PhoneHistoryCache historyCache() { return historyCache; }

    String hostVersion() { return desktopVersion; }

    private void setCacheScope(String scope) {
        cacheScope = scope;
        historyCache.scope(scope);
        chat.workspaceScope(scope);
    }

    private void persistStartup() {
        if (!authorized || address == null) return;
        StartupProfile profile = new StartupProfile(address, destination, composerSelections.encode(), cacheScope);
        int ticket = generation;
        setup.execute(() -> {
            if (credentials.saveStartup(profile)) return;
            post(ticket, () -> {
                if (saveWarning) return;
                saveWarning = true;
                Toast.makeText(this, R.string.error_save_startup, Toast.LENGTH_LONG).show();
            });
        });
    }

    private void renderStatus(RemoteClient.Status next, boolean gzip) {
        this.gzip = gzip;
        flow.update(next);
        boolean ready = next == RemoteClient.Status.READY;
        if (ready && cacheScope == null) {
            setCacheScope(UUID.randomUUID().toString());
        } else if (next == RemoteClient.Status.AUTH_ERROR || next == RemoteClient.Status.PAIR) {
            setCacheScope(null);
            chat.discardCachedPreview();
        }
        chat.online(ready);
        if (ready) {
            link.setText(address.origin());
            authorization.setText("");
            getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit().putString(LAST_ORIGIN, address.origin()).apply();
            authorized = true;
            persistStartup();
            if (refreshAfterReady) {
                refreshAfterReady = false;
                chat.resync();
            }
        } else if (next == RemoteClient.Status.WAITING && authorization.length() > 0) {
            authorization.setText("");
        }
        displayConnection();
    }

    private void displayConnection() {
        boolean inForm = flow.inForm();
        boolean busy = flow.busy();
        RemoteClient.Status status = flow.status();
        if (inForm && settings.isOpen()) closeSettings();
        form.setVisibility(inForm ? View.VISIBLE : View.GONE);
        session.setVisibility(inForm ? View.GONE : View.VISIBLE);
        if (busy || !inForm) hideAuthorization();
        linkField.setEnabled(!busy);
        authorizationField.setEnabled(!busy);
        pasteLink.setEnabled(!busy);
        cancelConnection.setVisibility(inForm && busy ? View.VISIBLE : View.GONE);
        connectButton.setEnabled(!busy);
        connectButton.setText(status == null || status == RemoteClient.Status.PAIR || busy ? R.string.connect : R.string.retry);
        if (!inForm || status == null) {
            feedback.setVisibility(View.GONE);
        } else {
            showFeedback(messageFor(status), busy, !busy && status != RemoteClient.Status.PAIR);
        }
        int iconColor = status == RemoteClient.Status.READY ? R.color.accent : R.color.text_secondary;
        connectionSettings.setColorFilter(getColor(iconColor));
        connectionSettings.setContentDescription(getString(R.string.settings_description, getString(messageFor(status))));
        boolean showNotice = !inForm && status != RemoteClient.Status.READY;
        if (showNotice) conversationConnectionNotice.setText(messageFor(status));
        conversationConnectionNotice.setVisibility(showNotice ? View.VISIBLE : View.GONE);
        updateSettings();
    }

    private int messageFor(RemoteClient.Status status) {
        if (status == null) return R.string.not_connected;
        switch (status) {
            case READY: return gzip ? R.string.ready_gzip : R.string.ready_json;
            case CONNECTING: return R.string.connecting;
            case PAIR: return R.string.pair_help;
            case WAITING: return R.string.waiting_help;
            case KEY_REJECTED: return R.string.error_pair_key;
            case AUTH_ERROR: return R.string.error_access;
            case TLS_ERROR: return R.string.error_tls;
            case DNS_ERROR: return R.string.error_dns;
            case HOST_UNREACHABLE: return R.string.error_unreachable;
            case TIMEOUT: return R.string.error_timeout;
            case RELAY_UNAVAILABLE: return R.string.error_relay_unavailable;
            case ENDPOINT_ERROR: return R.string.error_endpoint;
            case PROTOCOL_ERROR: return R.string.error_protocol;
            default: return R.string.error_network;
        }
    }

    private void showFeedback(int message, boolean busy, boolean error) {
        connectionMessage.setText(message);
        connectionMessage.setTextColor(getColor(error ? R.color.error : R.color.text_secondary));
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
        feedback.setVisibility(View.VISIBLE);
    }

    private void showConnectionSettings() {
        if (address == null) return;
        hideKeyboard();
        session.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        updateSettings();
        settings.show();
    }

    private void closeSettings() {
        settings.close();
        session.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        if (!flow.inForm()) connectionSettings.requestFocus();
    }

    private void updateSettings() {
        settings.update(address, flow.status(), flow.busy(), gzip, desktopVersion, messageFor(flow.status()));
    }

    private void retryConnection() {
        if (address == null || flow.busy() || flow.status() == RemoteClient.Status.READY) return;
        if (client == null) startClient(null);
        else client.connect();
    }

    void hideKeyboard() {
        InputMethodManager manager = getSystemService(InputMethodManager.class);
        if (manager != null) manager.hideSoftInputFromWindow(link.getWindowToken(), 0);
    }

    private void hideAuthorization() {
        if (authorization.getTransformationMethod() instanceof PasswordTransformationMethod) return;
        authorizationField.setEndIconMode(TextInputLayout.END_ICON_NONE);
        authorizationField.setEndIconMode(TextInputLayout.END_ICON_PASSWORD_TOGGLE);
        authorizationField.setEndIconContentDescription(R.string.toggle_authorization_code);
    }

    private void cancelAttempt() {
        disposeClient();
        flow.reset();
        chat.online(false);
        displayConnection();
    }

    private void disconnect() {
        hideKeyboard();
        closeSettings();
        disposeClient();
        authorized = false;
        refreshAfterReady = false;
        destination = null;
        setCacheScope(null);
        setup.execute(credentials::clearStartup);
        address = null;
        desktopVersion = null;
        authorization.setText("");
        chat.reset();
        flow.reset();
        displayConnection();
        findViewById(R.id.root).requestFocus();
    }

    private void disposeClient() {
        generation++;
        if (client != null) {
            client.close();
            client = null;
        }
    }

    @Override
    public void onBackPressed() {
        switch (SessionNavigation.back(settings.isOpen(), flow, chat::back)) {
            case CLOSE_SETTINGS: closeSettings(); break;
            case CANCEL_CONNECTION: cancelAttempt(); break;
            case EXIT: finish(); break;
            case DRAWER_HANDLED: break;
        }
    }

    @Override
    protected void onDestroy() {
        disposeClient();
        chat.reset();
        historyCache.close();
        setup.shutdown();
        super.onDestroy();
    }
}
