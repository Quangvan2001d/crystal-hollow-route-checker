package dev.chrc.automation;

import com.mojang.blaze3d.platform.InputConstants;
import dev.chrc.config.ConfigManager;
import dev.chrc.hypixel.TabAreaDetector;
import dev.chrc.mixin.AccessorKeyMapping;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.player.Player;
import org.lwjgl.sdl.SDLEvents;
import org.lwjgl.sdl.SDLKeyboard;
import org.lwjgl.sdl.SDLScancode;
import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.system.MemoryStack;

/**
 * Temporarily pauses an externally-bound mining macro when a Crystal Hollows mob
 * occupies the same block as the local player, then sends short attack bursts until
 * the mob leaves that block.
 */
public final class GoblinKnockbackManager {
    private static final int CHECK_INTERVAL_TICKS = 5;
    private static final int CLICK_DELAY_MIN_MS = 180;
    private static final int CLICK_DELAY_MAX_MS = 220;
    private static final int NATIVE_KEY_HOLD_MS = 55;
    private static final int TOGGLE_CONFIRM_TIMEOUT_TICKS = 20;
    private static final int MAX_TOGGLE_ATTEMPTS = 3;

    // Hypixel can represent a visible mob with stacked/offset entities. Keep the X/Z
    // obstruction check narrow, and use one shared vertical band for every candidate.
    // Vertical detection starts at the block immediately below the player's feet and
    // extends upward for exactly four blocks. Using the entity's feet/origin Y prevents
    // a tall mob on the floor below from being counted just because its AABB reaches up.
    // Scan cylinder size comes from config: goblinScanRadius (X/Z) and goblinScanHeight (Y).

    // Golden Goblins on Hypixel can be built from multiple stacked/custom entities.
    // The named-entity fallback must stay inside the player's CURRENT X/Z block.
    // A wider radius caused a Golden Goblin landing beside the player to pause the
    // mining macro forever because every re-check still treated it as an obstruction.

    private enum State {
        IDLE,
        WAITING_FOR_MACRO_PAUSE,
        ATTACK_BURST,
        WAITING_RECHECK,
        WAITING_FOR_MACRO_RESUME
    }

    private static State state = State.IDLE;

    // ─── /chrc timer <seconds> test state ─────────────────────────────────
    private static volatile boolean timerActive = false;
    private static volatile long timerTargetMs = 0L;
    private static volatile int timerLastReportedSec = -1;
    private static volatile int timerKeyCode = SDLScancode.SDL_SCANCODE_UNKNOWN;

    /**
     * Live Polinex Gemstone Macro state, learned only from Polinex chat messages.
     * true  = Enabled / [Pause] Resumed
     * false = Disabled / [Pause] Gemstone Macro paused
     */
    private static volatile boolean gemstoneMacroEnabled = false;
    private static volatile boolean gemstoneMacroStateSeen = false;

    private static int pausedMacroKeyCode = SDLScancode.SDL_SCANCODE_UNKNOWN;
    private static int toggleAttempts = 0;
    private static int toggleConfirmDeadlineTick = 0;
    private static int generation = 0;
    private static volatile int toggleGeneration = 0;
    private static volatile boolean toggleInFlight = false;
    private static CompletableFuture<Void> pendingMacroToggle = CompletableFuture.completedFuture(null);

    private GoblinKnockbackManager() {}

    /**
     * Track Polinex's Gemstone Macro state from chat for the whole play session.
     *
     * These are the only messages that change the state:
     *   true  <- "[Polinex] » Gemstone Macro: Enabled"
     *            "[Polinex] » [Pause] Resumed Gemstone Macro."
     *   false <- "[Polinex] » Gemstone Macro: Disabled"
     *            "[Polinex] » [Pause] Gemstone Macro paused — ..."
     */
    public static void onChatMessage(Component message) {
        if (message == null) return;

        String lower = normalizePolinexMessage(message.getString()).toLowerCase(Locale.ROOT);
        if (!lower.contains("[polinex]")) return;

        boolean enabledMessage = lower.contains("gemstone macro: enabled");
        boolean resumedMessage = lower.contains("[pause] resumed gemstone macro");
        boolean disabledMessage = lower.contains("gemstone macro: disabled");
        boolean pausedMessage = lower.contains("[pause]")
                && lower.contains("gemstone macro paused");

        if (enabledMessage || resumedMessage) {
            gemstoneMacroEnabled = true;
            gemstoneMacroStateSeen = true;
        } else if (disabledMessage || pausedMessage) {
            gemstoneMacroEnabled = false;
            gemstoneMacroStateSeen = true;
        }
    }

    public static void tick(Minecraft client) {
        if (client == null || client.player == null || client.level == null) {
            resetSequenceOnly();
            gemstoneMacroEnabled = false;
            gemstoneMacroStateSeen = false;
            return;
        }

        if (!ConfigManager.get().goblinKnockbackEnabled) {
            resetSequenceOnly();
            return;
        }

        int macroKeyCode = ConfigManager.get().goblinKnockbackMacroKey;
        if (macroKeyCode == SDLScancode.SDL_SCANCODE_UNKNOWN) {
            resetSequenceOnly();
            return;
        }

        // While CHRC owns a pause/attack sequence, inspect the player's block EVERY tick.
        // Waiting for the attack burst or the 5-tick idle poll must not delay resume.
        if (state == State.IDLE && client.player.tickCount % CHECK_INTERVAL_TICKS != 0) return;

        if (!TabAreaDetector.isCrystalHollows(client)) {
            resetSequenceOnly();
            return;
        }

        // Keep tracking Polinex chat even while a GUI is open, but do not generate
        // combat/toggle input until the GUI has closed.
        if (client.gui.screen() != null) return;

        boolean mobOnPlayer = hasMobOnPlayerBlock(client);

        // Highest priority in every active phase: when the obstruction has left the
        // player's block, cancel pending attack clicks and resume without waiting
        // for the burst to finish or for WAITING_RECHECK.
        if (state != State.IDLE && !mobOnPlayer) {
            resumeIfObstructionCleared(client);
            // WAITING_FOR_MACRO_RESUME may still need confirmation/retry below.
            if (state != State.WAITING_FOR_MACRO_RESUME) return;
        }

        switch (state) {
            case IDLE -> {
                if (!mobOnPlayer) return;

                // Goblin Killer may START only while Polinex has explicitly confirmed that
                // Gemstone Macro is currently running. If the macro is manually disabled or
                // paused, seeing a goblin must not generate any toggle/attack input.
                //
                // Once we start the sequence, CHRC itself pauses the macro; the later states
                // are therefore allowed to continue while gemstoneMacroEnabled == false.
                if (!gemstoneMacroStateSeen || !gemstoneMacroEnabled) return;

                pausedMacroKeyCode = macroKeyCode;
                beginPauseConfirmation(client);
            }

            case WAITING_FOR_MACRO_PAUSE -> {
                if (!mobOnPlayer) {
                    // The goblin moved away before pause confirmation arrived.
                    if (gemstoneMacroStateSeen && !gemstoneMacroEnabled) {
                        beginResumeConfirmation(client);
                    } else {
                        resetSequenceOnly();
                    }
                    return;
                }

                // Never attack until Polinex itself confirms the macro is no longer running.
                if (gemstoneMacroStateSeen && !gemstoneMacroEnabled) {
                    startAttackBurst(client);
                    return;
                }

                if (!toggleInFlight && client.player.tickCount >= toggleConfirmDeadlineTick) {
                    if (toggleAttempts < MAX_TOGGLE_ATTEMPTS) {
                        requestMacroToggleAttempt(client);
                    } else {
                        // Three key presses without a Disabled/Paused confirmation:
                        // abort instead of attacking while the mining macro may still be on.
                        resetSequenceOnly();
                    }
                }
            }

            case ATTACK_BURST -> {
                // The two click pulses are time-based so their spacing stays 180-220 ms.
                // performAttackClick() also verifies the chat-tracked macro state is false.
            }

            case WAITING_RECHECK -> {
                if (mobOnPlayer) {
                    if (!gemstoneMacroStateSeen) {
                        resetSequenceOnly();
                    } else if (gemstoneMacroEnabled) {
                        // The macro somehow resumed while the goblin is still here.
                        // Pause it again and wait for chat confirmation before more attacks.
                        pausedMacroKeyCode = macroKeyCode;
                        beginPauseConfirmation(client);
                    } else {
                        startAttackBurst(client);
                    }
                } else {
                    beginResumeConfirmation(client);
                }
            }

            case WAITING_FOR_MACRO_RESUME -> {
                // Finish only after Polinex confirms Enabled/Resumed.
                if (gemstoneMacroStateSeen && gemstoneMacroEnabled) {
                    resetSequenceOnly();
                    return;
                }

                // If the goblin comes back while we are trying to resume, stop trying to
                // resume and return to combat logic. Any attack still requires macro=false.
                if (mobOnPlayer) {
                    if (!gemstoneMacroStateSeen) {
                        resetSequenceOnly();
                    } else if (gemstoneMacroEnabled) {
                        pausedMacroKeyCode = macroKeyCode;
                        beginPauseConfirmation(client);
                    } else {
                        startAttackBurst(client);
                    }
                    return;
                }

                if (!toggleInFlight && client.player.tickCount >= toggleConfirmDeadlineTick) {
                    if (toggleAttempts < MAX_TOGGLE_ATTEMPTS) {
                        requestMacroToggleAttempt(client);
                    } else {
                        // User requested a hard stop after at most three toggle presses.
                        resetSequenceOnly();
                    }
                }
            }
        }
    }

    /** Called by the settings UI when the feature is turned off or reset. */
    public static void onDisabled(Minecraft client) {
        // Disabling this CHRC feature means stop generating input immediately.
        // Macro state tracking continues independently through onChatMessage().
        resetSequenceOnly();
    }

    private static void beginPauseConfirmation(Minecraft client) {
        state = State.WAITING_FOR_MACRO_PAUSE;
        toggleAttempts = 0;
        ++toggleGeneration;
        requestMacroToggleAttempt(client);
    }

    private static void beginResumeConfirmation(Minecraft client) {
        if (!gemstoneMacroStateSeen) {
            resetSequenceOnly();
            return;
        }

        if (gemstoneMacroEnabled) {
            resetSequenceOnly();
            return;
        }

        state = State.WAITING_FOR_MACRO_RESUME;
        toggleAttempts = 0;
        ++toggleGeneration;
        requestMacroToggleAttempt(client);
    }

    private static void requestMacroToggleAttempt(Minecraft client) {
        if (client == null || client.player == null) {
            resetSequenceOnly();
            return;
        }

        int keyCode = pausedMacroKeyCode;
        if (keyCode == SDLScancode.SDL_SCANCODE_UNKNOWN) {
            resetSequenceOnly();
            return;
        }

        toggleAttempts++;
        toggleInFlight = true;
        // Do not start confirmation timeout until PostMessage finishes executing,
        // preventing premature retries when PowerShell startup takes >1 second.
        toggleConfirmDeadlineTick = Integer.MAX_VALUE;

        // Always use SDL_PushEvent so key presses reach Minecraft even when alt-tabbed.
        final int windowId = getSdlWindowId(client);
        final int sdlKeycode = getSdlKeycode(keyCode);
        final int expectedToggleGen = toggleGeneration;

        // Serialize toggle sends so a retry cannot overlap a still-running key press,
        // and skip stale queued toggles if the state already changed/reset.
        pendingMacroToggle = pendingMacroToggle
                .handle((ignored, error) -> null)
                .thenCompose(ignored -> {
                    if (toggleGeneration != expectedToggleGen) {
                        return CompletableFuture.completedFuture(null);
                    }
                    return pressMacroToggleAsync(keyCode, sdlKeycode, windowId);
                })
                .whenComplete((ignored, error) -> client.execute(() -> {
                    if (toggleGeneration == expectedToggleGen) {
                        toggleInFlight = false;
                        if (client.player != null) {
                            toggleConfirmDeadlineTick = client.player.tickCount + TOGGLE_CONFIRM_TIMEOUT_TICKS;
                        }
                    }
                }));
    }

    // ─── /chrc timer <seconds> test ───────────────────────────────────────

    public static void startPostMessageTimer(Minecraft client, int seconds) {
        if (client == null) return;
        int keyCode = ConfigManager.get().goblinKnockbackMacroKey;
        if (keyCode == SDLScancode.SDL_SCANCODE_UNKNOWN) {
            sendTimerChat(client, Component.literal("[CHRC] ").withStyle(ChatFormatting.AQUA)
                    .append(Component.literal("Macro toggle key is not bound! Set it in /chrc -> Goblin.").withStyle(ChatFormatting.RED)));
            return;
        }
        timerKeyCode = keyCode;
        timerTargetMs = System.currentTimeMillis() + seconds * 1000L;
        timerLastReportedSec = seconds + 1;
        timerActive = true;
        sendTimerChat(client, Component.literal("[CHRC] ").withStyle(ChatFormatting.AQUA)
                .append(Component.literal("Timer started: " + seconds + "s (alt-tab out now to test PostMessage)...").withStyle(ChatFormatting.YELLOW)));
    }

    public static void tickTimer(Minecraft client) {
        if (!timerActive || client == null) return;
        long remainingMs = timerTargetMs - System.currentTimeMillis();
        if (remainingMs > 0L) {
            int remainingSec = (int) Math.ceil(remainingMs / 1000.0);
            if (remainingSec < timerLastReportedSec && remainingSec > 0) {
                timerLastReportedSec = remainingSec;
                sendTimerChat(client, Component.literal("[CHRC] ").withStyle(ChatFormatting.AQUA)
                        .append(Component.literal("Timer: " + remainingSec + "s...").withStyle(ChatFormatting.GRAY)));
            }
            return;
        }

        timerActive = false;
        int keyCode = timerKeyCode;
        int windowId = getSdlWindowId(client);
        int sdlKeycode = getSdlKeycode(keyCode);
        CompletableFuture.supplyAsync(() -> sendKeyViaSdlEvent(keyCode, sdlKeycode, windowId))
                .thenAccept(success -> client.execute(() -> {
                    if (success) {
                        sendTimerChat(client, Component.literal("[CHRC] ").withStyle(ChatFormatting.AQUA)
                                .append(Component.literal("Timer: done! (SDL_PushEvent sent to windowId=" + windowId + ")").withStyle(ChatFormatting.GREEN)));
                    } else {
                        sendTimerChat(client, Component.literal("[CHRC] ").withStyle(ChatFormatting.AQUA)
                                .append(Component.literal("Timer: failed! (windowId=" + windowId + ")").withStyle(ChatFormatting.RED)));
                    }
                }));
    }

    private static void sendTimerChat(Minecraft client, Component message) {
        if (client != null && client.gui != null) {
            client.gui.hud.getChat().addClientSystemMessage(message);
        }
    }

    private static String normalizePolinexMessage(String text) {
        if (text == null) return "";
        return text
                .replace('\u00A0', ' ')
                .replace('\u2014', '-')
                .replace('\u2013', '-')
                .trim()
                .replaceAll("\\s+", " ");
    }

    /** Stop outstanding clicks immediately when the target leaves the player's block. */
    private static void resumeIfObstructionCleared(Minecraft client) {
        if (state == State.IDLE) return;
        if (state == State.WAITING_FOR_MACRO_RESUME) {
            if (gemstoneMacroStateSeen && gemstoneMacroEnabled) resetSequenceOnly();
            return;
        }
        ++generation; // invalidate ALL delayed attack callbacks
        if (gemstoneMacroStateSeen && !gemstoneMacroEnabled) {
            beginResumeConfirmation(client);
        } else {
            // Macro is already on, or its state is unknown: never toggle blindly.
            resetSequenceOnly();
        }
    }

    private static void startAttackBurst(Minecraft client) {
        // Check again immediately before entering attack state, even if the earlier
        // tick/pause-confirmation check detected an obstruction.
        if (!hasMobOnPlayerBlock(client)) {
            resumeIfObstructionCleared(client);
            return;
        }
        state = State.ATTACK_BURST;
        ++toggleGeneration;
        toggleInFlight = false;
        int myGeneration = ++generation;
        int firstDelay = randomClickDelayMs();
        int secondDelay = randomClickDelayMs();

        schedule(client, myGeneration, firstDelay, () -> performAttackClick(client));
        schedule(client, myGeneration, firstDelay + secondDelay, () -> {
            performAttackClick(client);
            if (generation == myGeneration && state == State.ATTACK_BURST) {
                state = State.WAITING_RECHECK;
            }
        });
    }

    private static void performAttackClick(Minecraft client) {
        if (!isSequenceStillAllowed(client)) return;

        // Recheck at the exact moment each queued click is about to fire.
        // If the goblin moved away even just after attack was activated, cancel
        // the rest of the burst and request macro resume immediately.
        if (!hasMobOnPlayerBlock(client)) {
            resumeIfObstructionCleared(client);
            return;
        }
        // Attack only after Polinex has confirmed the macro is paused.
        if (!gemstoneMacroStateSeen || gemstoneMacroEnabled) return;

        InputConstants.Key attackKey = ((AccessorKeyMapping) (Object) client.options.keyAttack).chrc$getKey();
        if (attackKey != null && attackKey != InputConstants.UNKNOWN) {
            KeyMapping.click(attackKey);
        }
    }

    private static boolean isSequenceStillAllowed(Minecraft client) {
        return client != null
                && client.player != null
                && client.level != null
                && client.gui.screen() == null
                && ConfigManager.get().goblinKnockbackEnabled
                && ConfigManager.get().goblinKnockbackMacroKey != SDLScancode.SDL_SCANCODE_UNKNOWN
                && TabAreaDetector.isCrystalHollows(client);
    }

    private static void schedule(Minecraft client, int expectedGeneration, int delayMs, Runnable action) {
        java.util.concurrent.CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS).execute(() ->
                client.execute(() -> {
                    if (generation != expectedGeneration) return;
                    action.run();
                }));
    }

    private static int randomClickDelayMs() {
        return ThreadLocalRandom.current().nextInt(CLICK_DELAY_MIN_MS, CLICK_DELAY_MAX_MS + 1);
    }

    private static CompletableFuture<Void> pressMacroToggleAsync(int scancode, int keycode, int windowId) {
        if (scancode == SDLScancode.SDL_SCANCODE_UNKNOWN) return CompletableFuture.completedFuture(null);
        return CompletableFuture.runAsync(() -> sendKeyViaSdlEvent(scancode, keycode, windowId));
    }

    private static int getSdlWindowId(Minecraft client) {
        try {
            if (client == null || client.getWindow() == null) return 0;
            long sdlWindow = client.getWindow().handle();
            return sdlWindow == 0L ? 0 : SDLVideo.SDL_GetWindowID(sdlWindow);
        } catch (RuntimeException | LinkageError ignored) {
            return 0;
        }
    }

    private static int getSdlKeycode(int sdlScancode) {
        if (sdlScancode == SDLScancode.SDL_SCANCODE_UNKNOWN) return 0;
        try {
            return SDLKeyboard.SDL_GetKeyFromScancode(sdlScancode, (short) 0, false);
        } catch (RuntimeException | LinkageError ignored) {
            return 0;
        }
    }

    /**
     * Push SDL_EVENT_KEY_DOWN / SDL_EVENT_KEY_UP directly into SDL3's event queue.
     * Unlike Win32 PostMessage(WM_KEYDOWN), SDL_PushEvent is not dropped when the
     * Minecraft window is unfocused / alt-tabbed.
     */
    private static boolean sendKeyViaSdlEvent(int sdlScancode, int sdlKeycode, int windowId) {
        if (windowId == 0 || sdlScancode == SDLScancode.SDL_SCANCODE_UNKNOWN) return false;

        try {
            if (!pushSdlKeyEvent(windowId, sdlScancode, sdlKeycode, true)) return false;
            Thread.sleep(NATIVE_KEY_HOLD_MS);
            return pushSdlKeyEvent(windowId, sdlScancode, sdlKeycode, false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            try {
                pushSdlKeyEvent(windowId, sdlScancode, sdlKeycode, false);
            } catch (RuntimeException | LinkageError ignored) {}
            return false;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    private static boolean pushSdlKeyEvent(int windowId, int scancode, int keycode, boolean down) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            SDL_Event event = SDL_Event.calloc(stack);
            event.type(down ? SDLEvents.SDL_EVENT_KEY_DOWN : SDLEvents.SDL_EVENT_KEY_UP);
            event.key()
                    .windowID(windowId)
                    .scancode(scancode)
                    .key(keycode)
                    .mod((short) 0)
                    .down(down)
                    .repeat(false);
            return SDLEvents.SDL_PushEvent(event);
        }
    }

    /**
     * Detect an entity that can actually be targeted by an attack and is overlapping the
     * player's horizontal space. Hypixel may build a visible Goblin from stacked/offset
     * entities, so requiring `instanceof Mob` or an exact integer Y match is too strict.
     *
     * The Y window intentionally tolerates entities whose logical origin floats above the
     * ground while their visible model/hitbox is effectively on top of the player.
     */
    private static boolean hasMobOnPlayerBlock(Minecraft client) {
        Entity player = client.player;
        var playerBox = player.getBoundingBox();

        // Always start exactly one full block below the block containing the player feet.
        // Example: feet Y=64.0 or Y=64.4 -> minY=63.
        // Valid entity feet/origin Y is [63, 67): exactly four vertical blocks.
        double minY = Math.floor(player.getY()) - 1;
        double maxY = minY + ConfigManager.get().goblinScanHeight;
        double radiusSq = ConfigManager.get().goblinScanRadius * ConfigManager.get().goblinScanRadius;

        for (Entity entity : client.level.entitiesForRendering()) {
            // Never treat any player (local or remote) as a Goblin/mob target.
            if (entity instanceof Player || !entity.isAlive()) continue;

            // Magma Cubes and Iron Golems are intentionally ignored by Goblin Killer.
            // They must never pause the gemstone macro or start an attack burst even
            // when they are inside the normal four-block detection column.
            if (entity.getType() == EntityTypes.MAGMA_CUBE
                    || entity.getType() == EntityTypes.IRON_GOLEM) {
                continue;
            }

            var box = entity.getBoundingBox();

            // Hypixel's Golden Goblin may use an ArmorStand/display/passenger for the
            // visible model/name while the real collision/attack entity is offset above
            // it.  Such helper entities are not guaranteed to be pickable, so detect the
            // named Goblin first using a narrow X/Z column around the player.
            if (isGoblinNamedEntity(entity)
                    && isInsideGoblinFallbackColumn(playerBox, box, entity.getY(), minY, maxY)) {
                return true;
            }

            // Generic mobs still use the stricter rule: they must be pickable and overlap
            // the player's X/Z obstruction area. Y is intentionally checked from the
            // entity's feet/origin rather than AABB overlap so a mob one floor below
            // cannot trigger merely because its head/hitbox reaches upward.
            if (!entity.isPickable()) continue;

            double playerCenterX = (playerBox.minX + playerBox.maxX) * 0.5;
            double playerCenterZ = (playerBox.minZ + playerBox.maxZ) * 0.5;
            double entityCenterX = (box.minX + box.maxX) * 0.5;
            double entityCenterZ = (box.minZ + box.maxZ) * 0.5;
            double dx = entityCenterX - playerCenterX;
            double dz = entityCenterZ - playerCenterZ;
            if (dx * dx + dz * dz > radiusSq) continue;

            double entityY = entity.getY();
            if (entityY >= minY && entityY < maxY) return true;
        }
        return false;
    }

    /** Draws the goblin scan cylinder around the player when "Show scan range" is on. */
    public static void emitScanRangeGizmo(Minecraft client) {
        if (client == null || client.player == null || client.level == null) return;
        var config = ConfigManager.get();
        if (!config.goblinKnockbackEnabled || !config.goblinShowScanRange) return;

        Entity player = client.player;
        double x = player.getX();
        double z = player.getZ();
        double minY = Math.floor(player.getY()) - 1; // same band as hasMobOnPlayerBlock
        double maxY = minY + config.goblinScanHeight;
        float radius = (float) config.goblinScanRadius;
        int color = 0xFFFFAA00;
        // shortcut: per-tick gizmo follows the player at 20 Hz (lags up to 1 tick while moving); move to a per-frame render hook if it looks jumpy.
        try {
            var style = net.minecraft.gizmos.GizmoStyle.stroke(color);
            net.minecraft.gizmos.Gizmos.circle(new net.minecraft.world.phys.Vec3(x, minY, z), radius, style);
            net.minecraft.gizmos.Gizmos.circle(new net.minecraft.world.phys.Vec3(x, maxY, z), radius, style);
            for (int i = 0; i < 4; i++) {
                double angle = i * Math.PI / 2;
                double dx = Math.cos(angle) * radius;
                double dz = Math.sin(angle) * radius;
                net.minecraft.gizmos.Gizmos.line(
                        new net.minecraft.world.phys.Vec3(x + dx, minY, z + dz),
                        new net.minecraft.world.phys.Vec3(x + dx, maxY, z + dz),
                        color);
            }
        } catch (IllegalStateException ignored) {
            // No GizmoCollector on this call path; skip the overlay instead of crashing.
        }
    }

    private static boolean isGoblinNamedEntity(Entity entity) {
        String name = entity.getName().getString();
        if (name != null && name.toLowerCase(Locale.ROOT).contains("goblin")) {
            return true;
        }

        Component customName = entity.getCustomName();
        return customName != null
                && customName.getString().toLowerCase(Locale.ROOT).contains("goblin");
    }

    private static boolean isInsideGoblinFallbackColumn(
            net.minecraft.world.phys.AABB playerBox,
            net.minecraft.world.phys.AABB entityBox,
            double entityY,
            double minY,
            double maxY) {
        double playerCenterX = (playerBox.minX + playerBox.maxX) * 0.5;
        double playerCenterZ = (playerBox.minZ + playerBox.maxZ) * 0.5;

        double entityCenterX = (entityBox.minX + entityBox.maxX) * 0.5;
        double entityCenterZ = (entityBox.minZ + entityBox.maxZ) * 0.5;

        double dx = entityCenterX - playerCenterX;
        double dz = entityCenterZ - playerCenterZ;
        double radius = ConfigManager.get().goblinScanRadius;
        if (dx * dx + dz * dz > radius * radius) {
            return false;
        }

        // Use the same exact four-block vertical band as the generic detector.
        // Do not use AABB Y overlap here: a helper/hitbox from the floor below can be
        // tall enough to cross the band even though its actual origin is below it.
        return entityY >= minY && entityY < maxY;
    }

    private static void resetSequenceOnly() {
        ++generation;
        ++toggleGeneration;
        toggleInFlight = false;
        state = State.IDLE;
        pausedMacroKeyCode = SDLScancode.SDL_SCANCODE_UNKNOWN;
        toggleAttempts = 0;
        toggleConfirmDeadlineTick = 0;
    }
}
