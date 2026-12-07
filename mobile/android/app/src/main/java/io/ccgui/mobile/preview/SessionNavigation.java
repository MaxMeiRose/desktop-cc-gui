package io.ccgui.mobile.preview;

import java.util.function.BooleanSupplier;

final class SessionNavigation {
    enum Back { CLOSE_SETTINGS, CANCEL_CONNECTION, DRAWER_HANDLED, EXIT }

    static Back back(boolean settingsOpen, ConnectionFlow flow, BooleanSupplier drawerBack) {
        if (settingsOpen) return Back.CLOSE_SETTINGS;
        if (flow.inForm()) return flow.busy() ? Back.CANCEL_CONNECTION : Back.EXIT;
        return drawerBack.getAsBoolean() ? Back.DRAWER_HANDLED : Back.EXIT;
    }
}
