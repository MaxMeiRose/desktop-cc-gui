package io.ccgui.mobile.preview;

import io.ccgui.mobile.preview.RemoteClient.Status;

final class ConnectionFlow {
    private boolean showForm = true;
    private Status status;

    void begin(boolean restoringConnection) {
        showForm = !restoringConnection;
        status = Status.CONNECTING;
    }

    void update(Status next) {
        status = next;
        switch (next) {
            case READY:
                showForm = false;
                break;
            case PAIR:
            case WAITING:
            case KEY_REJECTED:
            case AUTH_ERROR:
                showForm = true;
                break;
            default:
                break;
        }
    }

    void reset() {
        showForm = true;
        status = null;
    }

    boolean inForm() { return showForm; }

    boolean busy() { return status == Status.CONNECTING || status == Status.WAITING; }

    Status status() { return status; }
}
