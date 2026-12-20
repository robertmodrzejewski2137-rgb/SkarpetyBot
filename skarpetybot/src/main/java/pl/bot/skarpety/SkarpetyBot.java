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
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.Comparator;
import java.util.List;
import java.util.Random;

public class SkarpetyBot implements ClientModInitializer {

    // ===================== USTAWIENIA =====================
    static final int EAT_BELOW = 14;              // je gdy glod <= 14 (z 20)
    static final int EAT_UNTIL = 20;              // przestaje gdy glod >= 20
    static final double SEARCH_RADIUS = 24;       // jak daleko szuka mobow
    static final double ATTACK_RANGE = 3.2;       // zasieg bicia
    static final String ENDER_COMMAND = "ec";     // komenda otwierajaca enderchest (bez /); "" = szuka bloku
    static final String SOCK_NAME_PART = "skarpet"; // fragment nazwy itemu (wielkosc liter bez znaczenia)
    static final int RESPAWN_WAIT_TICKS = 60;     // czekanie po respawnie zanim wpisze komende
    // =======================================================

    enum State { FARM, WAIT_AFTER_RESPAWN, WAIT_CONTAINER, DEPOSIT }

    private KeyBinding toggleKey;
    private boolean enabled = false;
    private State state = State.FARM;
    private boolean pendingDeposit = false;
    private int timer = 0;
    private int depositSlot = 0;
    private boolean eating = false;
    private final Random rnd = new Random();
    private float wanderYaw = 0;
    private int wanderTimer = 0;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.skarpetybot.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_R, "category.skarpetybot"));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(MinecraftClient mc) {
        while (toggleKey.wasPressed()) {
            enabled = !enabled;
            if (!enabled) releaseKeys(mc);
            state = State.FARM;
            pendingDeposit = false;
            if (mc.player != null) mc.player.sendMessage(Text.literal("SkarpetyBot: " + (enabled ? "ON" : "OFF")), true);
        }
        if (!enabled || mc.player == null || mc.world == null || mc.interactionManager == null) return;
        ClientPlayerEntity p = mc.player;

        // ---- smierc ----
        if (p.isDead() || mc.currentScreen instanceof DeathScreen) {
            releaseKeys(mc);
            pendingDeposit = true;
            state = State.WAIT_AFTER_RESPAWN;
            timer = RESPAWN_WAIT_TICKS;
            p.requestRespawn();
            return;
        }

        switch (state) {
            case WAIT_AFTER_RESPAWN -> {
                if (--timer > 0) return;
                if (!ENDER_COMMAND.isEmpty()) p.networkHandler.sendChatCommand(ENDER_COMMAND);
                else openNearbyEnderChest(mc, p);
                state = State.WAIT_CONTAINER;
                timer = 80;
            }
            case WAIT_CONTAINER -> {
                if (mc.currentScreen instanceof GenericContainerScreen) {
                    state = State.DEPOSIT;
                    depositSlot = 0;
                    timer = 5;
                } else if (--timer <= 0) {
                    // nie udalo sie otworzyc - wracamy do farmienia, sprobuje po nastepnej smierci
                    state = State.FARM;
                }
            }
            case DEPOSIT -> {
                if (!(mc.currentScreen instanceof GenericContainerScreen gcs)) { state = State.FARM; return; }
                if (--timer > 0) return;
                GenericContainerScreenHandler h = gcs.getScreenHandler();
                int chestSlots = h.getRows() * 9;
                while (depositSlot < h.slots.size()) {
                    int i = depositSlot++;
                    if (i < chestSlots) { depositSlot = chestSlots; i = depositSlot++; }
                    ItemStack st = h.getSlot(i).getStack();
                    if (isSock(st)) {
                        mc.interactionManager.clickSlot(h.syncId, i, 0, SlotActionType.QUICK_MOVE, p);
                        timer = 2; // male opoznienie miedzy klikami
                        return;
                    }
                }
                p.closeHandledScreen();
                pendingDeposit = false;
                state = State.FARM;
                p.sendMessage(Text.literal("SkarpetyBot: skarpety odlozone"), true);
            }
            case FARM -> farm(mc, p);
        }
    }

    private void farm(MinecraftClient mc, ClientPlayerEntity p) {
        if (mc.currentScreen != null) return;

        List<HostileEntity> mobs = mc.world.getEntitiesByClass(HostileEntity.class,
                p.getBoundingBox().expand(SEARCH_RADIUS), e -> e.isAlive());
        HostileEntity target = mobs.stream().min(Comparator.comparingDouble(p::squaredDistanceTo)).orElse(null);
        double dist = target == null ? 999 : Math.sqrt(p.squaredDistanceTo(target));

        // ---- jedzenie (tylko gdy nic nie bije w poblizu) ----
        int food = p.getHungerManager().getFoodLevel();
        if (eating) {
            if (food >= EAT_UNTIL || dist < 4 || findFoodSlot(p) < 0) {
                eating = false;
                mc.options.useKey.setPressed(false);
            } else {
                mc.options.forwardKey.setPressed(false);
                mc.options.useKey.setPressed(true);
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

        // ---- walka ----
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
            } else {
                mc.options.forwardKey.setPressed(true);
                mc.options.jumpKey.setPressed(p.horizontalCollision);
            }
            return;
        }

        // ---- wedrowka ----
        if (--wanderTimer <= 0) {
            wanderYaw = rnd.nextFloat() * 360f - 180f;
            wanderTimer = 40 + rnd.nextInt(80);
        }
        p.setYaw(MathHelper.lerpAngleDegrees(0.15f, p.getYaw(), wanderYaw));
        p.setPitch(0);
        mc.options.forwardKey.setPressed(true);
        mc.options.jumpKey.setPressed(p.horizontalCollision);
    }

    private void openNearbyEnderChest(MinecraftClient mc, ClientPlayerEntity p) {
        var base = p.getBlockPos();
        for (int dx = -4; dx <= 4; dx++) for (int dy = -3; dy <= 3; dy++) for (int dz = -4; dz <= 4; dz++) {
            var pos = base.add(dx, dy, dz);
            if (mc.world.getBlockState(pos).isOf(net.minecraft.block.Blocks.ENDER_CHEST)) {
                var hit = new net.minecraft.util.hit.BlockHitResult(Vec3d.ofCenter(pos),
                        net.minecraft.util.math.Direction.UP, pos, false);
                lookAt(p, Vec3d.ofCenter(pos));
                mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
                return;
            }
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
        for (int i = 0; i < 9; i++) {
            String id = Registries.ITEM.getId(p.getInventory().getStack(i).getItem()).getPath();
            if (id.endsWith("_sword")) return i;
        }
        for (int i = 0; i < 9; i++) {
            String id = Registries.ITEM.getId(p.getInventory().getStack(i).getItem()).getPath();
            if (id.endsWith("_axe")) return i;
        }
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
    }
}
