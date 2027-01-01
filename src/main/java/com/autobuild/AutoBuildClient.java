package com.autobuild;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class AutoBuildClient implements ClientModInitializer {
    private final Builder builder = new Builder();

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(mc -> builder.tick());
        ClientCommandRegistrationCallback.EVENT.register((d, r) -> d.register(literal("xay")
            .then(literal("start").executes(c -> { builder.start(); return 1; }))
            .then(literal("stop").executes(c -> { builder.stop("stopped"); return 1; }))
            .then(literal("pha").executes(c -> { builder.toggleBreak(); return 1; }))
            .then(literal("boqua").executes(c -> { builder.skipLayer(); return 1; }))));
    }
}
