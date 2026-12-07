package io.ccgui.mobile.preview;

import io.ccgui.mobile.preview.RemoteClient.Status;
import io.ccgui.mobile.preview.SessionNavigation.Back;
import okhttp3.HttpUrl;

import java.util.function.BooleanSupplier;

final class ConnectionFormTest {
    private static int checks;

    public static void main(String[] args) {
        localTokenAndFullLink();
        relayCodeStaysSeparate();
        invalidInput();
        formWaitsForAnAuthorizedSession();
        chatRemainsOpenDuringReconnect();
        backFromChatExitsDirectly();
        backClosesOverlaysBeforeExiting();
        backCancelsPendingPairing();
        System.out.println("ConnectionForm: " + checks + " checks passed");
    }

    private static void localTokenAndFullLink() {
        RemoteAddress.Form separate = RemoteAddress.fromForm("http://192.168.1.15:7316", "  local+&=token  ");
        check(!separate.address.usesRelay() && separate.pairingCode == null, "LAN uses only a WebSocket token");
        check(HttpUrl.get(separate.address.url()).queryParameter("token").equals("local+&=token"), "LAN token is escaped once");
        RemoteAddress.Form embedded = RemoteAddress.fromForm("http://192.168.1.15:7316/?token=existing%2Bcode", "");
        check(HttpUrl.get(embedded.address.url()).queryParameter("token").equals("existing+code"), "full LAN links continue to work");
        RemoteAddress.Form corrected = RemoteAddress.fromForm(embedded.address.url(), "replacement");
        check(HttpUrl.get(corrected.address.url()).queryParameter("token").equals("replacement"), "a typed LAN token replaces the embedded token");
        RemoteAddress.Form https = RemoteAddress.fromForm("https://desktop.example/?token=direct", "");
        check(!https.address.usesRelay() && https.pairingCode == null, "an explicitly tokenized HTTPS link remains direct");
    }

    private static void relayCodeStaysSeparate() {
        RemoteAddress.Form relay = RemoteAddress.fromForm("https://relay.example/", " a1b2c3d4 ");
        check(relay.address.usesRelay(), "ordinary HTTPS links use relay authorization");
        check(relay.address.reconnectUrl().equals("https://relay.example"), "do not store the relay code in the address");
        check("A1B2C3D4".equals(relay.pairingCode), "normalize an eight-character code");
        check(RemoteAddress.fromForm("https://relay.example", "").pairingCode == null, "an approved device can reconnect without a new code");
    }

    private static void invalidInput() {
        invalid("http://192.168.1.15:7316", "", RemoteAddress.Problem.TOKEN);
        invalid("http://relay.example", "secret", RemoteAddress.Problem.CLEARTEXT);
        invalid("https://relay.example", "not a code", RemoteAddress.Problem.PAIRING_CODE);
        invalid("https://some-user@relay.example", "A1B2C3D4", RemoteAddress.Problem.FORMAT);
    }

    private static void formWaitsForAnAuthorizedSession() {
        ConnectionFlow flow = new ConnectionFlow();
        check(flow.inForm() && !flow.busy(), "first launch starts in the editable form");
        flow.begin(false);
        check(flow.inForm() && flow.busy(), "first connection keeps progress in the form");
        flow.update(Status.RELAY_UNAVAILABLE);
        check(flow.inForm() && !flow.busy(), "failed relay stays in the editable form");
        flow.begin(false);
        flow.update(Status.WAITING);
        check(flow.inForm() && flow.busy(), "waiting for desktop approval stays in the form");
        flow.update(Status.KEY_REJECTED);
        check(flow.inForm() && !flow.busy(), "a rejected code can be corrected in place");
        flow.begin(false);
        flow.update(Status.READY);
        check(!flow.inForm() && !flow.busy(), "only an authorized session changes to the workspace");
        flow.reset();
        check(flow.inForm() && !flow.busy() && flow.status() == null, "cancellation returns to the editable form");
    }

    private static void chatRemainsOpenDuringReconnect() {
        ConnectionFlow flow = new ConnectionFlow();
        flow.begin(true);
        check(!flow.inForm() && flow.busy(), "keep the chat visible during automatic reconnect");
        flow.update(Status.TIMEOUT);
        check(!flow.inForm() && !flow.busy(), "network failure does not reopen the connection form");
        flow.update(Status.PAIR);
        check(flow.inForm() && !flow.busy(), "expired authorization returns to the same input form");
        flow.update(Status.READY);
        check(!flow.inForm(), "successful reauthorization returns to the conversation");
    }

    private static void backFromChatExitsDirectly() {
        check(SessionNavigation.back(false, connectedFlow(), () -> false) == Back.EXIT,
                "one Back exits the chat when no overlay is open");
    }

    private static void backClosesOverlaysBeforeExiting() {
        ConnectionFlow flow = connectedFlow();
        int[] drawerDepth = {2};
        BooleanSupplier drawerBack = () -> {
            if (drawerDepth[0] == 0) return false;
            drawerDepth[0]--;
            return true;
        };
        check(SessionNavigation.back(true, flow, drawerBack) == Back.CLOSE_SETTINGS && drawerDepth[0] == 2,
                "settings close before either drawer layer is touched");
        check(SessionNavigation.back(false, flow, drawerBack) == Back.DRAWER_HANDLED && drawerDepth[0] == 1,
                "the drawer handles Back from its workspace detail");
        check(SessionNavigation.back(false, flow, drawerBack) == Back.DRAWER_HANDLED && drawerDepth[0] == 0,
                "the drawer handles Back from its overview");
        check(SessionNavigation.back(false, flow, drawerBack) == Back.EXIT, "an empty drawer does not intercept Back");
    }

    private static void backCancelsPendingPairing() {
        ConnectionFlow flow = new ConnectionFlow();
        flow.begin(false);
        flow.update(Status.WAITING);
        BooleanSupplier drawerBack = () -> { throw new AssertionError("the connection form must not consult the drawer"); };
        check(SessionNavigation.back(true, flow, drawerBack) == Back.CLOSE_SETTINGS, "settings take priority over pending pairing");
        check(SessionNavigation.back(false, flow, drawerBack) == Back.CANCEL_CONNECTION,
                "Back cancels pairing while waiting for desktop approval");
        flow.reset();
        check(SessionNavigation.back(false, flow, drawerBack) == Back.EXIT, "Back from the idle connection form exits");
    }

    private static ConnectionFlow connectedFlow() {
        ConnectionFlow flow = new ConnectionFlow();
        flow.begin(false);
        flow.update(Status.READY);
        return flow;
    }

    private static void invalid(String address, String authorization, RemoteAddress.Problem problem) {
        try {
            RemoteAddress.fromForm(address, authorization);
            throw new AssertionError("expected " + problem);
        } catch (RemoteAddress.Invalid invalid) {
            check(invalid.problem == problem, "input error " + problem);
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
    }
}
