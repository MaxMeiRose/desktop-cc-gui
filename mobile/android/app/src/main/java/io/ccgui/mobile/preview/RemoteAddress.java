package io.ccgui.mobile.preview;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

import okhttp3.HttpUrl;

final class RemoteAddress {
    enum Problem { FORMAT, CLEARTEXT, TOKEN, PAIRING_CODE }

    static final class Invalid extends IllegalArgumentException {
        final Problem problem;

        Invalid(Problem problem) {
            super(problem.name());
            this.problem = problem;
        }
    }

    private final URI uri;

    private RemoteAddress(URI uri) {
        this.uri = uri;
    }

    static final class Form {
        final RemoteAddress address;
        final String pairingCode;

        Form(RemoteAddress address, String pairingCode) {
            this.address = address;
            this.pairingCode = pairingCode;
        }
    }

    static Form fromForm(String address, String authorization) {
        URI parsed = parse(address.trim());
        if (parsed == null) throw new Invalid(Problem.FORMAT);
        String code = authorization.trim();
        String origin = originOf(parsed);
        boolean cleartext = "http".equalsIgnoreCase(parsed.getScheme());
        if (cleartext && !allowsLocalHttp(parsed.getHost())) throw new Invalid(Problem.CLEARTEXT);
        if (cleartext || rawToken(parsed.getRawQuery()) != null) {
            if (code.isEmpty()) return new Form(fromInput(address), null);
            String withToken = HttpUrl.get(origin).newBuilder().addQueryParameter("token", code).build().toString();
            return new Form(fromInput(withToken), null);
        }
        if (!code.isEmpty() && !code.matches("[a-zA-Z0-9]{8}")) throw new Invalid(Problem.PAIRING_CODE);
        return new Form(fromInput(origin), code.isEmpty() ? null : code.toUpperCase(Locale.ROOT));
    }

    static RemoteAddress fromInput(String input) {
        URI uri = parse(input.trim());
        if (uri == null) throw new Invalid(Problem.FORMAT);
        if ("http".equalsIgnoreCase(uri.getScheme())) {
            if (!allowsLocalHttp(uri.getHost())) throw new Invalid(Problem.CLEARTEXT);
            if (rawToken(uri.getRawQuery()) == null) throw new Invalid(Problem.TOKEN);
        }
        return new RemoteAddress(uri);
    }

    String url() {
        return uri.toASCIIString();
    }

    String reconnectUrl() {
        String token = rawToken(URI.create(url()).getRawQuery());
        return token == null ? origin() : origin() + "/?token=" + token;
    }

    boolean isHttps() {
        return "https".equalsIgnoreCase(uri.getScheme());
    }

    boolean usesRelay() {
        return isHttps() && rawToken(uri.getRawQuery()) == null;
    }

    String origin() {
        return originOf(uri);
    }

    String authority() {
        return authorityOf(uri);
    }

    private static URI parse(String input) {
        if (input == null) return null;
        try {
            URI uri = new URI(input);
            String scheme = uri.getScheme();
            if (!("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawAuthority().endsWith(":")
                    || uri.getPort() == 0 || uri.getPort() > 65535) return null;
            return uri;
        } catch (URISyntaxException error) {
            return null;
        }
    }

    private static String originOf(URI uri) {
        return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + authorityOf(uri);
    }

    private static String authorityOf(URI uri) {
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        return port == -1 || port == defaultPort(uri) ? host : host + ":" + port;
    }

    private static int defaultPort(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static String rawToken(String query) {
        if (query == null) return null;
        for (String parameter : query.split("&")) {
            if ("token".equals(parameter)) return null;
            if (parameter.startsWith("token=")) {
                return parameter.length() > "token=".length() ? parameter.substring("token=".length()) : null;
            }
        }
        return null;
    }

    private static boolean allowsLocalHttp(String host) {
        if ("localhost".equalsIgnoreCase(host) || "[::1]".equals(host)) return true;
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        int[] octets = new int[4];
        for (int index = 0; index < parts.length; index++) {
            if (!parts[index].matches("0|[1-9][0-9]{0,2}")) return false;
            octets[index] = Integer.parseInt(parts[index]);
            if (octets[index] > 255) return false;
        }
        int first = octets[0];
        int second = octets[1];
        return first == 10 || first == 127
                || (first == 172 && second >= 16 && second <= 31)
                || (first == 192 && second == 168)
                || (first == 100 && second >= 64 && second <= 127);
    }
}
