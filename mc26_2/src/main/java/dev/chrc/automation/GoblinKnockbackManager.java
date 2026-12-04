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
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.lwjgl.system.windows.User32;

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
    private static volatile int timerKeyCode = GLFW.GLFW_KEY_UNKNOWN;

    /**
     * Live Polinex Gemstone Macro state, learned only from Polinex chat messages.
     * true  = Enabled / [Pause] Resumed
     * false = Disabled / [Pause] Gemstone Macro paused
     */
    private static volatile boolean gemstoneMacroEnabled = false;
    private static volatile boolean gemstoneMacroStateSeen = false;

    private static int pausedMacroKeyCode = GLFW.GLFW_KEY_UNKNOWN;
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
        if (macroKeyCode == GLFW.GLFW_KEY_UNKNOWN) {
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
        if (keyCode == GLFW.GLFW_KEY_UNKNOWN) {
            resetSequenceOnly();
            return;
        }

        toggleAttempts++;
        toggleInFlight = true;
        // Do not start confirmation timeout until PostMessage finishes executing,
        // preventing premature retries when PowerShell startup takes >1 second.
        toggleConfirmDeadlineTick = Integer.MAX_VALUE;

        // Always use Windows PostMessage only (no keybd_event, Robot, or KeyMapping fallback).
        final long targetHwnd = getWin32Hwnd(client);
        final int expectedToggleGen = toggleGeneration;

        // Serialize toggle sends so a retry cannot overlap a still-running key press,
        // and skip stale queued toggles if the state already changed/reset.
        pendingMacroToggle = pendingMacroToggle
                .handle((ignored, error) -> null)
                .thenCompose(ignored -> {
                    if (toggleGeneration != expectedToggleGen) {
                        return CompletableFuture.completedFuture(null);
                    }
                    return pressMacroToggleAsync(keyCode, targetHwnd);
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
        if (keyCode == GLFW.GLFW_KEY_UNKNOWN) {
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
        long hwnd = getWin32Hwnd(client);
        CompletableFuture.supplyAsync(() -> sendKeyUsingPostMessage(keyCode, hwnd))
                .thenAccept(success -> client.execute(() -> {
                    if (success) {
                        sendTimerChat(client, Component.literal("[CHRC] ").withStyle(ChatFormatting.AQUA)
                                .append(Component.literal("Timer: done! (PostMessage sent to hwnd=" + Long.toHexString(hwnd) + ")").withStyle(ChatFormatting.GREEN)));
                    } else {
                        sendTimerChat(client, Component.literal("[CHRC] ").withStyle(ChatFormatting.AQUA)
                                .append(Component.literal("Timer: failed! (hwnd=" + Long.toHexString(hwnd) + ")").withStyle(ChatFormatting.RED)));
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
                && ConfigManager.get().goblinKnockbackMacroKey != GLFW.GLFW_KEY_UNKNOWN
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

    private static CompletableFuture<Void> pressMacroToggleAsync(int keyCode, long hwnd) {
        if (keyCode == GLFW.GLFW_KEY_UNKNOWN) return CompletableFuture.completedFuture(null);
        return CompletableFuture.runAsync(() -> sendKeyUsingPostMessage(keyCode, hwnd));
    }

    private static long getWin32Hwnd(Minecraft client) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) return 0L;
        try {
            long glfwHandle = getGlfwWindowHandle(client);
            if (glfwHandle == 0L) return 0L;
            return GLFWNativeWin32.glfwGetWin32Window(glfwHandle);
        } catch (RuntimeException | LinkageError ignored) {
            return 0L;
        }
    }

    /**
     * Resolve GLFW window handle across Minecraft mapping revisions.
     * Recent mappings no longer expose Window#getWindow(), so avoid a hard
     * compile-time dependency on that accessor.
     */
    private static long getGlfwWindowHandle(Minecraft client) {
        if (client == null || client.getWindow() == null) return 0L;
        Object window = client.getWindow();
        for (String methodName : new String[] {"getHandle", "handle", "getWindow"}) {
            try {
                java.lang.reflect.Method getter = window.getClass().getMethod(methodName);
                Object result = getter.invoke(window);
                if (result instanceof Number) return ((Number) result).longValue();
            } catch (ReflectiveOperationException | SecurityException ignored) {
                // Try the next known Minecraft mapping name.
            }
        }
        return 0L;
    }

    /**
     * Native Win32 PostMessage directly via LWJGL User32 (<1 ms, no PowerShell/WScript).
     * Success only means WM_KEYDOWN and WM_KEYUP were queued to Minecraft's HWND.
     */
    private static boolean sendKeyUsingPostMessage(int glfwKeyCode, long hwnd) {
        if (hwnd == 0L) return false;
        int virtualKey = toWindowsVirtualKey(glfwKeyCode);
        if (virtualKey < 0 || virtualKey > 255) return false;

        int scanCode = 0;
        try {
            int sc = GLFW.glfwGetKeyScancode(glfwKeyCode);
            if (sc > 0) scanCode = sc & 0xFF;
        } catch (RuntimeException | LinkageError ignored) {}

        long scanBits = ((long) scanCode) << 16;
        long lParamDown = scanBits | 0x00000001L;
        long lParamUp = scanBits | 0xC0000001L;

        try {
            if (!User32.PostMessage(null, hwnd, User32.WM_KEYDOWN, virtualKey, lParamDown)) {
                return false;
            }
            Thread.sleep(NATIVE_KEY_HOLD_MS);
            return User32.PostMessage(null, hwnd, User32.WM_KEYUP, virtualKey, lParamUp);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            try {
                User32.PostMessage(null, hwnd, User32.WM_KEYUP, virtualKey, lParamUp);
            } catch (RuntimeException | LinkageError ignored) {}
            return false;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    private static int toWindowsVirtualKey(int glfwKey) {
        if (glfwKey >= GLFW.GLFW_KEY_A && glfwKey <= GLFW.GLFW_KEY_Z) {
            return 0x41 + (glfwKey - GLFW.GLFW_KEY_A);
        }
        if (glfwKey >= GLFW.GLFW_KEY_0 && glfwKey <= GLFW.GLFW_KEY_9) {
            return 0x30 + (glfwKey - GLFW.GLFW_KEY_0);
        }
        if (glfwKey >= GLFW.GLFW_KEY_F1 && glfwKey <= GLFW.GLFW_KEY_F24) {
            return 0x70 + (glfwKey - GLFW.GLFW_KEY_F1);
        }
        if (glfwKey >= GLFW.GLFW_KEY_KP_0 && glfwKey <= GLFW.GLFW_KEY_KP_9) {
            return 0x60 + (glfwKey - GLFW.GLFW_KEY_KP_0);
        }

        return switch (glfwKey) {
            case GLFW.GLFW_KEY_BACKSPACE -> 0x08;
            case GLFW.GLFW_KEY_TAB -> 0x09;
            case GLFW.GLFW_KEY_ENTER, GLFW.GLFW_KEY_KP_ENTER -> 0x0D;
            case GLFW.GLFW_KEY_LEFT_SHIFT, GLFW.GLFW_KEY_RIGHT_SHIFT -> 0x10;
            case GLFW.GLFW_KEY_LEFT_CONTROL, GLFW.GLFW_KEY_RIGHT_CONTROL -> 0x11;
            case GLFW.GLFW_KEY_LEFT_ALT, GLFW.GLFW_KEY_RIGHT_ALT -> 0x12;
            case GLFW.GLFW_KEY_PAUSE -> 0x13;
            case GLFW.GLFW_KEY_CAPS_LOCK -> 0x14;
            case GLFW.GLFW_KEY_ESCAPE -> 0x1B;
            case GLFW.GLFW_KEY_SPACE -> 0x20;
            case GLFW.GLFW_KEY_PAGE_UP -> 0x21;
            case GLFW.GLFW_KEY_PAGE_DOWN -> 0x22;
            case GLFW.GLFW_KEY_END -> 0x23;
            case GLFW.GLFW_KEY_HOME -> 0x24;
            case GLFW.GLFW_KEY_LEFT -> 0x25;
            case GLFW.GLFW_KEY_UP -> 0x26;
            case GLFW.GLFW_KEY_RIGHT -> 0x27;
            case GLFW.GLFW_KEY_DOWN -> 0x28;
            case GLFW.GLFW_KEY_PRINT_SCREEN -> 0x2C;
            case GLFW.GLFW_KEY_INSERT -> 0x2D;
            case GLFW.GLFW_KEY_DELETE -> 0x2E;
            case GLFW.GLFW_KEY_LEFT_SUPER, GLFW.GLFW_KEY_RIGHT_SUPER -> 0x5B;
            case GLFW.GLFW_KEY_MENU -> 0x5D;
            case GLFW.GLFW_KEY_KP_MULTIPLY -> 0x6A;
            case GLFW.GLFW_KEY_KP_ADD -> 0x6B;
            case GLFW.GLFW_KEY_KP_SUBTRACT -> 0x6D;
            case GLFW.GLFW_KEY_KP_DECIMAL -> 0x6E;
            case GLFW.GLFW_KEY_KP_DIVIDE -> 0x6F;
            case GLFW.GLFW_KEY_NUM_LOCK -> 0x90;
            case GLFW.GLFW_KEY_SCROLL_LOCK -> 0x91;
            case GLFW.GLFW_KEY_SEMICOLON -> 0xBA;
            case GLFW.GLFW_KEY_EQUAL -> 0xBB;
            case GLFW.GLFW_KEY_COMMA -> 0xBC;
            case GLFW.GLFW_KEY_MINUS -> 0xBD;
            case GLFW.GLFW_KEY_PERIOD -> 0xBE;
            case GLFW.GLFW_KEY_SLASH -> 0xBF;
            case GLFW.GLFW_KEY_GRAVE_ACCENT -> 0xC0;
            case GLFW.GLFW_KEY_LEFT_BRACKET -> 0xDB;
            case GLFW.GLFW_KEY_BACKSLASH -> 0xDC;
            case GLFW.GLFW_KEY_RIGHT_BRACKET -> 0xDD;
            case GLFW.GLFW_KEY_APOSTROPHE -> 0xDE;
            default -> -1;
        };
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
        pausedMacroKeyCode = GLFW.GLFW_KEY_UNKNOWN;
        toggleAttempts = 0;
        toggleConfirmDeadlineTick = 0;
    }
}
