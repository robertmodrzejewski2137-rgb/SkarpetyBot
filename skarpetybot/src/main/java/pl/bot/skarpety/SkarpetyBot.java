package pl.bot.skarpety;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.DeathScreen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

public class SkarpetyBot implements ClientModInitializer {

    // ===================== USTAWIENIA =====================
    static final int EAT_BELOW = 14;              // je gdy glod <= 14 (z 20)
    static final int EAT_UNTIL = 20;              // przestaje gdy glod >= 20
    static final double SEARCH_RADIUS = 24;       // jak daleko szuka mobow
    static final double ATTACK_RANGE = 3.2;       // zasieg bicia
    static final String ENDER_COMMAND = "";       // "" = uzywa skrzyni z bloku; wpisz np. "ec" zeby uzyc komendy zamiast tego
    static final String SOCK_NAME_PART = "skarpet"; // fragment nazwy itemu (wielkosc liter bez znaczenia)
    static final int RESPAWN_WAIT_TICKS = 60;     // czekanie po respawnie
    static final double CHEST_REACH = 3.5;        // z jakiej odleglosci klika skrzynie
    static final int WALK_TIMEOUT = 900;          // max ticki na dojscie do skrzyni (45 s)
    static final String SPAWN_COMMAND = "spawn";  // komenda gdy bot utknie (bez /)
    static final int STUCK_TICKS = 300;           // tyle ticków bez ruchu (15 s) = utknal
    static final double STUCK_MOVE = 1.5;         // ruch mniejszy niz tyle blokow = brak postepu
    static final int SPAWN_COOLDOWN = 400;        // przerwa po /spawn (20 s), zeby nie spamowal
    // =======================================================

    enum State { FARM, WAIT_AFTER_RESPAWN, WALK_TO_CHEST, WAIT_CONTAINER, DEPOSIT }

    private static final Path CHEST_FILE = Path.of("config", "skarpetybot_chest.txt");

    private KeyBinding toggleKey, chestKey;
    private boolean enabled = false;
    private State state = State.FARM;
    private int timer = 0;
    private int depositSlot = 0;
    private boolean eating = false;
    private BlockPos chestPos = null;
    private final Random rnd = new Random();
    private float wanderYaw = 0;
    private int wanderTimer = 0;
    private int stuckTicks = 0;
    private Vec3d lastPos = null;
    private int spawnCooldown = 0;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.skarpetybot.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_R, "category.skarpetybot"));
        chestKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.skarpetybot.chest", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_H, "category.skarpetybot"));
        loadChest();
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void msg(ClientPlayerEntity p, String s) {
        p.sendMessage(Text.literal("SkarpetyBot: " + s), true);
    }

    private void tick(MinecraftClient mc) {
        ClientPlayerEntity p = mc.player;
        if (p == null || mc.world == null || mc.interactionManager == null) return;

        // ---- ustawianie skrzyni: patrz na skrzynie i nacisnij H ----
        while (chestKey.wasPressed()) {
            if (mc.crosshairTarget instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
                chestPos = bhr.getBlockPos();
                saveChest();
                msg(p, "skrzynia ustawiona: " + chestPos.getX() + " " + chestPos.getY() + " " + chestPos.getZ());
            } else msg(p, "patrz na skrzynie i nacisnij H");
        }

        while (toggleKey.wasPressed()) {
            enabled = !enabled;
            if (!enabled) releaseKeys(mc);
            state = State.FARM;
            msg(p, enabled ? "ON" : "OFF");
        }
        if (!enabled) return;

        // ---- smierc ----
        if (p.isDead() || mc.currentScreen instanceof DeathScreen) {
            releaseKeys(mc);
            state = State.WAIT_AFTER_RESPAWN;
            timer = RESPAWN_WAIT_TICKS;
            p.requestRespawn();
            return;
        }

        switch (state) {
            case WAIT_AFTER_RESPAWN -> {
                if (--timer > 0) return;
                if (!ENDER_COMMAND.isEmpty()) {
                    p.networkHandler.sendChatCommand(ENDER_COMMAND);
                    state = State.WAIT_CONTAINER;
                    timer = 80;
                } else if (chestPos != null) {
                    state = State.WALK_TO_CHEST;
                    timer = WALK_TIMEOUT;
                } else {
                    msg(p, "nie ustawiono skrzyni (H) - pomijam odkladanie");
                    state = State.FARM;
                }
            }
            case WALK_TO_CHEST -> {
                Vec3d c = Vec3d.ofCenter(chestPos);
                if (p.getEyePos().distanceTo(c) <= CHEST_REACH) {
                    releaseKeys(mc);
                    lookAt(p, c);
                    BlockHitResult hit = new BlockHitResult(c, Direction.UP, chestPos, false);
                    mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
                    p.swingHand(Hand.MAIN_HAND);
                    state = State.WAIT_CONTAINER;
                    timer = 60;
                    return;
                }
                if (--timer <= 0) {
                    releaseKeys(mc);
                    msg(p, "nie doszedl do skrzyni");
                    state = State.FARM;
                    return;
                }
                lookAt(p, new Vec3d(c.x, p.getEyeY(), c.z));
                mc.options.forwardKey.setPressed(true);
                mc.options.sprintKey.setPressed(true);
                mc.options.jumpKey.setPressed(p.horizontalCollision);
            }
            case WAIT_CONTAINER -> {
                if (mc.currentScreen instanceof GenericContainerScreen) {
                    state = State.DEPOSIT;
                    depositSlot = 0;
                    timer = 5;
                } else if (--timer <= 0) {
                    msg(p, "skrzynia sie nie otworzyla");
                    state = State.FARM;
                }
            }
            case DEPOSIT -> {
                if (!(mc.currentScreen instanceof GenericContainerScreen gcs)) { state = State.FARM; return; }
                if (--timer > 0) return;
                GenericContainerScreenHandler h = gcs.getScreenHandler();
                int chestSlots = h.getRows() * 9;
                if (depositSlot < chestSlots) depositSlot = chestSlots;
                while (depositSlot < h.slots.size()) {
                    int i = depositSlot++;
                    ItemStack st = h.getSlot(i).getStack();
                    if (isSock(st)) {
                        mc.interactionManager.clickSlot(h.syncId, i, 0, SlotActionType.QUICK_MOVE, p);
                        timer = 2;
                        return;
                    }
                }
                p.closeHandledScreen();
                state = State.FARM;
                msg(p, "skarpety odlozone");
            }
            case FARM -> farm(mc, p);
        }
    }

    private void farm(MinecraftClient mc, ClientPlayerEntity p) {
        if (mc.currentScreen != null) return;
        if (spawnCooldown > 0) spawnCooldown--;

        List<HostileEntity> mobs = mc.world.getEntitiesByClass(HostileEntity.class,
                p.getBoundingBox().expand(SEARCH_RADIUS), e -> e.isAlive());
        HostileEntity target = mobs.stream().min(Comparator.comparingDouble(p::squaredDistanceTo)).orElse(null);
        double dist = target == null ? 999 : Math.sqrt(p.squaredDistanceTo(target));

        int food = p.getHungerManager().getFoodLevel();
        if (eating) {
            if (food >= EAT_UNTIL || dist < 4 || findFoodSlot(p) < 0) {
                eating = false;
                mc.options.useKey.setPressed(false);
            } else {
                mc.options.forwardKey.setPressed(false);
                mc.options.useKey.setPressed(true);
                trackStuck(mc, p, false);
                return;
            }
        } else if (food <= EAT_BELOW && dist > 5) {
            int slot = findFoodSlot(p);
            if (slot >= 0) {
                p.getInventory().selectedSlot = slot;
                eating = true;
                return;
            }
        }

        if (target != null) {
            int weapon = findWeaponSlot(p);
            if (weapon >= 0) p.getInventory().selectedSlot = weapon;
            lookAt(p, target.getEyePos().add(0, -0.3, 0));
            if (dist <= ATTACK_RANGE) {
                mc.options.forwardKey.setPressed(false);
                if (p.getAttackCooldownProgress(0.5f) >= 0.95f) {
                    mc.interactionManager.attackEntity(p, target);
                    p.swingHand(Hand.MAIN_HAND);
                }
                trackStuck(mc, p, false);
            } else {
                mc.options.forwardKey.setPressed(true);
                mc.options.jumpKey.setPressed(p.horizontalCollision);
                trackStuck(mc, p, true);
            }
            return;
        }

        if (--wanderTimer <= 0) {
            wanderYaw = rnd.nextFloat() * 360f - 180f;
            wanderTimer = 40 + rnd.nextInt(80);
        }
        p.setYaw(MathHelper.lerpAngleDegrees(0.15f, p.getYaw(), wanderYaw));
        p.setPitch(0);
        mc.options.forwardKey.setPressed(true);
        mc.options.jumpKey.setPressed(p.horizontalCollision);
        trackStuck(mc, p, true);
    }

    // Gdy bot chce sie ruszac, ale od 15 s prawie nie zmienia pozycji (np. wpadl do dziury) -> /spawn
    private void trackStuck(MinecraftClient mc, ClientPlayerEntity p, boolean wantsToMove) {
        if (!wantsToMove || spawnCooldown > 0) { stuckTicks = 0; lastPos = null; return; }
        Vec3d pos = p.getPos();
        if (lastPos == null || pos.distanceTo(lastPos) > STUCK_MOVE) {
            lastPos = pos;
            stuckTicks = 0;
            return;
        }
        if (++stuckTicks >= STUCK_TICKS) {
            releaseKeys(mc);
            p.networkHandler.sendChatCommand(SPAWN_COMMAND);
            msg(p, "utknal - /" + SPAWN_COMMAND);
            spawnCooldown = SPAWN_COOLDOWN;
            stuckTicks = 0;
            lastPos = null;
        }
    }

    private boolean isSock(ItemStack st) {
        if (st.isEmpty()) return false;
        String name = st.getName().getString().toLowerCase();
        String id = Registries.ITEM.getId(st.getItem()).getPath();
        return name.contains(SOCK_NAME_PART) || id.contains(SOCK_NAME_PART);
    }

    private int findFoodSlot(ClientPlayerEntity p) {
        for (int i = 0; i < 9; i++) {
            ItemStack st = p.getInventory().getStack(i);
            if (!st.isEmpty() && st.get(DataComponentTypes.FOOD) != null) return i;
        }
        return -1;
    }

    private int findWeaponSlot(ClientPlayerEntity p) {
        for (String suf : new String[]{"_sword", "_axe"})
            for (int i = 0; i < 9; i++)
                if (Registries.ITEM.getId(p.getInventory().getStack(i).getItem()).getPath().endsWith(suf)) return i;
        return -1;
    }

    private void lookAt(ClientPlayerEntity p, Vec3d to) {
        Vec3d d = to.subtract(p.getEyePos());
        double h = Math.sqrt(d.x * d.x + d.z * d.z);
        p.setYaw((float) (MathHelper.atan2(d.z, d.x) * 180.0 / Math.PI) - 90f);
        p.setPitch((float) -(MathHelper.atan2(d.y, h) * 180.0 / Math.PI));
    }

    private void releaseKeys(MinecraftClient mc) {
        eating = false;
        mc.options.forwardKey.setPressed(false);
        mc.options.jumpKey.setPressed(false);
        mc.options.useKey.setPressed(false);
        mc.options.sprintKey.setPressed(false);
    }

    private void saveChest() {
        try {
            Files.createDirectories(CHEST_FILE.getParent());
            Files.writeString(CHEST_FILE, chestPos.getX() + " " + chestPos.getY() + " " + chestPos.getZ());
        } catch (Exception ignored) {}
    }

    private void loadChest() {
        try {
            if (!Files.exists(CHEST_FILE)) return;
            String[] a = Files.readString(CHEST_FILE).trim().split(" ");
            chestPos = new BlockPos(Integer.parseInt(a[0]), Integer.parseInt(a[1]), Integer.parseInt(a[2]));
        } catch (Exception ignored) {}
    }
}
