package io.ccgui.mobile.preview;

final class RemoteAddressTest {
    private static int checks;

    public static void main(String[] args) {
        RemoteAddress lan = RemoteAddress.fromInput(" http://192.168.1.15:7316/?token=sample%2Bkey#chat ");
        check(lan.url().endsWith("?token=sample%2Bkey#chat"), "initial request keeps the desktop link");
        check(lan.origin().equals("http://192.168.1.15:7316"), "remember only the LAN origin");
        check(lan.authority().equals("192.168.1.15:7316"), "toolbar shows host and port only");
        check(!lan.isHttps(), "LAN link uses cleartext on a private address");

        RemoteAddress relay = RemoteAddress.fromInput("HTTPS://Relay.Example:443/?private=value#draft");
        check(relay.isHttps(), "accept HTTPS relay");
        check(relay.origin().equals("https://relay.example"), "remove path, query, fragment and default port");
        check(RemoteAddress.fromInput("https://relay.example:8443/other").origin().equals("https://relay.example:8443"), "retain a non-default HTTPS port");
        reject("intent://relay.example/", RemoteAddress.Problem.FORMAT);
        reject("file:///sdcard/private.txt", RemoteAddress.Problem.FORMAT);

        acceptHttp("10.0.2.2");
        acceptHttp("172.16.0.4");
        acceptHttp("172.31.255.254");
        acceptHttp("127.0.0.1");
        acceptHttp("localhost");
        acceptHttp("[::1]");
        acceptHttp("100.64.0.1");
        acceptHttp("100.127.255.254");
        reject("http://172.32.0.1/?token=sample", RemoteAddress.Problem.CLEARTEXT);
        reject("http://100.128.0.1/?token=sample", RemoteAddress.Problem.CLEARTEXT);
        reject("http://8.8.8.8/?token=sample", RemoteAddress.Problem.CLEARTEXT);
        reject("http://relay.example/?token=sample", RemoteAddress.Problem.CLEARTEXT);
        reject("http://010.0.0.1/?token=sample", RemoteAddress.Problem.CLEARTEXT);
        reject("http://192.168.1.9/?other=token", RemoteAddress.Problem.TOKEN);
        reject("http://192.168.1.9/?token=&token=sample", RemoteAddress.Problem.TOKEN);
        reject("https://account:secret@relay.example/", RemoteAddress.Problem.FORMAT);
        reject("https://relay.example:/", RemoteAddress.Problem.FORMAT);
        reject("https://relay.example:0/", RemoteAddress.Problem.FORMAT);
        reject("https://relay.example:65536/", RemoteAddress.Problem.FORMAT);
        reject("https://relay.example\\@elsewhere.example/", RemoteAddress.Problem.FORMAT);
        reject("relay.example", RemoteAddress.Problem.FORMAT);
        reject("content://relay.example/", RemoteAddress.Problem.FORMAT);
        System.out.println("RemoteAddress: " + checks + " checks passed");
    }

    private static void acceptHttp(String host) {
        RemoteAddress address = RemoteAddress.fromInput("http://" + host + ":7316/?token=sample");
        check(address.origin().equals("http://" + host + ":7316"), "accept local address " + host);
    }

    private static void reject(String url, RemoteAddress.Problem expected) {
        try {
            RemoteAddress.fromInput(url);
        } catch (RemoteAddress.Invalid error) {
            check(error.problem == expected, "use expected validation error for " + url);
            return;
        }
        throw new AssertionError("address unexpectedly accepted: " + url);
    }

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
        checks++;
    }
}
