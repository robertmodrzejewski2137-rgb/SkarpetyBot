package pl.bot.skarpety;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.DeathScreen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.FluidTags;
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
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.RaycastContext;
import org.lwjgl.glfw.GLFW;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.UUID;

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
    static final int STUCK_TICKS = 300;           // tyle tickow bez ruchu (15 s) = utknal
    static final double STUCK_MOVE = 1.5;         // ruch mniejszy niz tyle blokow = brak postepu
    static final int SPAWN_COOLDOWN = 400;        // przerwa po /spawn (20 s), zeby nie spamowal

    // --- odkladanie do skrzyni ---
    static final boolean DEPOSIT_ALL = true;       // true = odklada WSZYSTKO oprocz jedzenia i miecza/siekiery; false = tylko skarpety
    static final boolean DEPOSIT_WHEN_FULL = true; // odloz skarpety tez gdy ekwipunek sie zapelnia (nie tylko po smierci)
    static final int FULL_FREE_SLOTS = 4;          // "prawie pelny" = zostalo <= tyle wolnych slotow
    static final int DEPOSIT_EVERY_TICKS = 6000;   // co ile tickow odklada nawet gdy ekwipunek nie jest pelny (5 min)
    static final int DEPOSIT_COOLDOWN = 1200;      // min. przerwa miedzy odkladaniami (60 s)
    static final int OPEN_TRIES = 3;               // ile razy probuje otworzyc skrzynie
    static final int SOCK_DEPOSIT_MIN = 1;         // skarpety (item z nazwa zawierajaca SOCK_NAME_PART) sa odkladane zawsze, gdy ma ich chociaz tyle sztuk (1 = kazda ilosc)
    static final double LOCK_RADIUS = SEARCH_RADIUS + 8; // zablokowany cel jest porzucany dopiero gdy ucieknie dalej niz to

    // --- omijanie scian (pathfinding) ---
    static final int NAV_MAX_NODES = 3000;         // limit przeszukiwania A* na jedno wyszukanie
    static final int NAV_REPATH_TICKS = 15;        // co ile tickow przelicza trase
    static final int MAX_DROP = 3;                 // maks. wysokosc zeskoku (bloki)
    static final int CHASE_GIVE_UP = 600;          // po tylu tickach pogoni za jednym mobem odpuszcza (30 s)
    static final int IGNORE_TICKS = 300;           // na tak dlugo ignoruje moba, do ktorego sie nie da dojsc
    // =======================================================

    enum State { FARM, WAIT_AFTER_RESPAWN, WALK_TO_CHEST, WAIT_CONTAINER, DEPOSIT }
    enum Nav { MOVING, ARRIVED, FAILED }

    private static final Path CHEST_FILE = Path.of("config", "skarpetybot_chest.txt");

    private KeyBinding toggleKey, chestKey, depositKey;
    private int sinceDeposit = 0;
    private int depositWait = 0;
    private boolean enabled = false;
    private State state = State.FARM;
    private int timer = 0;
    private int depositSlot = 0;
    private int depositPass = 0;
    private int openTries = 0;
    private int pendingSlot = -1;   // slot, ktory przed chwila kliknieto i czekamy na potwierdzenie serwera
    private int pendingWait = 0;
    private int depositFails = 0;
    private int depositCooldown = 0;
    private boolean eating = false;
    private BlockPos chestPos = null;
    private final Random rnd = new Random();
    private float wanderYaw = 0;
    private int blindTimer = 0;
    private int wanderTimer = 0;
    private Vec3d wanderGoal = null;
    private int stuckTicks = 0;
    private Vec3d lastPos = null;
    private int spawnCooldown = 0;

    // pogon / nawigacja
    private HostileEntity chaseTarget = null;
    private int chaseTicks = 0;
    private final Map<UUID, Integer> ignored = new HashMap<>();
    private List<BlockPos> path = List.of();
    private int pathIdx = 0;
    private boolean pathReached = false;
    private Vec3d navGoal = null;
    private int repathTimer = 0;
    private Vec3d progressPos = null;
    private int progressTimer = 0;
    private int noProgress = 0;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.skarpetybot.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_R, "category.skarpetybot"));
        chestKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.skarpetybot.chest", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_H, "category.skarpetybot"));
        depositKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.skarpetybot.deposit", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_G, "category.skarpetybot"));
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
                String kind = mc.world.getBlockState(chestPos).isOf(Blocks.ENDER_CHEST) ? "enderchest" : "UWAGA: to nie enderchest";
                msg(p, "skrzynia ustawiona (" + kind + "): " + chestPos.getX() + " " + chestPos.getY() + " " + chestPos.getZ());
            } else msg(p, "patrz na skrzynie i nacisnij H");
        }

        // ---- reczne odlozenie: klawisz G (dziala gdy bot jest wlaczony) ----
        while (depositKey.wasPressed()) {
            if (!enabled) { msg(p, "najpierw wlacz bota (R)"); continue; }
            releaseKeys(mc);
            state = State.FARM;
            depositCooldown = DEPOSIT_COOLDOWN;
            msg(p, "reczne odkladanie");
            startDeposit(p);
        }

        while (toggleKey.wasPressed()) {
            enabled = !enabled;
            if (!enabled) releaseKeys(mc);
            state = State.FARM;
            resetNav();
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
                startDeposit(p);
            }
            case WALK_TO_CHEST -> {
                if (!resolveChest(mc)) {
                    releaseKeys(mc);
                    msg(p, "w zapisanym miejscu nie ma enderchesta - ustaw go ponownie (H)");
                    state = State.FARM;
                    depositCooldown = DEPOSIT_COOLDOWN * 5;
                    return;
                }
                Vec3d c = Vec3d.ofCenter(chestPos);
                if (p.getEyePos().distanceTo(c) <= CHEST_REACH) {
                    // klikamy TYLKO gdy prawdziwy raycast z oczu trafia w enderchest (nic po drodze nie zaslania)
                    BlockHitResult hit = findChestHit(mc, p);
                    if (hit != null) {
                        releaseKeys(mc);
                        lookAt(p, hit.getPos());
                        mc.interactionManager.interactBlock(p, Hand.MAIN_HAND, hit);
                        p.swingHand(Hand.MAIN_HAND);
                        state = State.WAIT_CONTAINER;
                        timer = 40;
                        return;
                    }
                    // brak czystej linii - idziemy dalej, niczego innego nie klikamy
                }
                if (--timer <= 0) {
                    releaseKeys(mc);
                    msg(p, "nie doszedl do skrzyni");
                    state = State.FARM;
                    depositCooldown = DEPOSIT_COOLDOWN;
                    return;
                }
                Nav nav = navigate(mc, p, c, CHEST_REACH - 0.6, 1.62);
                if (nav != Nav.MOVING) directWalk(mc, p, c); // awaryjnie: prosto na skrzynie
                trackStuck(mc, p, true);
            }
            case WAIT_CONTAINER -> {
                if (mc.currentScreen instanceof GenericContainerScreen) {
                    state = State.DEPOSIT;
                    depositSlot = 0;
                    depositPass = 0;
                    pendingSlot = -1;
                    pendingWait = 0;
                    depositFails = 0;
                    timer = 5;
                } else if (--timer <= 0) {
                    if (++openTries < OPEN_TRIES) {
                        // ponow probe: komenda albo podejdz i kliknij jeszcze raz
                        if (!ENDER_COMMAND.isEmpty()) {
                            p.networkHandler.sendChatCommand(ENDER_COMMAND);
                            timer = 80;
                        } else {
                            state = State.WALK_TO_CHEST;
                            timer = 300;
                            resetNav();
                        }
                    } else {
                        msg(p, "skrzynia sie nie otworzyla");
                        state = State.FARM;
                        depositCooldown = DEPOSIT_COOLDOWN;
                    }
                }
            }
            case DEPOSIT -> {
                if (!(mc.currentScreen instanceof GenericContainerScreen gcs)) {
                    state = State.FARM;
                    depositCooldown = DEPOSIT_COOLDOWN;
                    return;
                }
                if (--timer > 0) return;
                GenericContainerScreenHandler h = gcs.getScreenHandler();
                int chestSlots = h.getRows() * 9;
                if (depositSlot < chestSlots) depositSlot = chestSlots;
                // poczekaj az serwer potwierdzi poprzednie przeniesienie (slot ma sie oproznic)
                if (pendingSlot >= 0) {
                    if (isSock(h.getSlot(pendingSlot).getStack())) {
                        if (++pendingWait < 12) { timer = 1; return; }
                        // serwer nie przyjal - 3 takie porazki z rzedu = skrzynia pelna, konczymy
                        if (++depositFails >= 3) { depositSlot = h.slots.size(); depositPass = 99; }
                    } else {
                        depositFails = 0;
                    }
                    pendingSlot = -1;
                    pendingWait = 0;
                }
                while (depositSlot < h.slots.size()) {
                    int i = depositSlot++;
                    if (isSock(h.getSlot(i).getStack())) {
                        mc.interactionManager.clickSlot(h.syncId, i, 0, SlotActionType.QUICK_MOVE, p);
                        pendingSlot = i;
                        pendingWait = 0;
                        timer = 2;
                        return;
                    }
                }
                // przejscie skonczone - sprawdz czy cos zostalo (lag serwera / pelna skrzynia)
                int left = countSocks(h, chestSlots);
                if (left > 0 && depositPass < 3) {
                    depositPass++;
                    depositSlot = chestSlots;
                    timer = 8;
                    return;
                }
                p.closeHandledScreen();
                state = State.FARM;
                if (left > 0) {
                    msg(p, "nie wszystko weszlo (" + left + " slotow) - skrzynia pelna?");
                    depositCooldown = DEPOSIT_COOLDOWN * 5;
                } else {
                    msg(p, "rzeczy odlozone");
                    depositCooldown = DEPOSIT_COOLDOWN;
                }
            }
            case FARM -> farm(mc, p);
        }
    }

    // ===================== ODKLADANIE =====================

    private void startDeposit(ClientPlayerEntity p) {
        openTries = 0;
        sinceDeposit = 0;
        resetNav();
        if (!hasSock(p)) {                       // nie ma co odkladac
            msg(p, "nie ma nic do odlozenia");
            state = State.FARM;
            return;
        }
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
            depositCooldown = DEPOSIT_COOLDOWN * 5;
        }
    }

    /** Sprawdza czy pod zapisanymi wspolrzednymi jest enderchest; jak nie - szuka najblizszego w poblizu. */
    private boolean resolveChest(MinecraftClient mc) {
        if (chestPos == null) return false;
        if (!mc.world.getChunkManager().isChunkLoaded(chestPos.getX() >> 4, chestPos.getZ() >> 4)) return true; // jeszcze za daleko
        if (mc.world.getBlockState(chestPos).isOf(Blocks.ENDER_CHEST)) return true;
        BlockPos best = null;
        double bd = Double.MAX_VALUE;
        for (BlockPos q : BlockPos.iterate(chestPos.add(-6, -4, -6), chestPos.add(6, 4, 6))) {
            if (mc.world.getBlockState(q).isOf(Blocks.ENDER_CHEST)) {
                double d = q.getSquaredDistance(chestPos);
                if (d < bd) { bd = d; best = q.toImmutable(); }
            }
        }
        if (best == null) return false;
        chestPos = best;
        saveChest();
        return true;
    }

    /** Prawdziwy raycast z oczu do kilku punktow wewnatrz enderchesta; zwraca trafienie tylko gdy trafiamy wlasnie w niego. */
    private BlockHitResult findChestHit(MinecraftClient mc, ClientPlayerEntity p) {
        Vec3d eye = p.getEyePos();
        Vec3d c = Vec3d.ofCenter(chestPos);
        double[] o = {0, -0.3, 0.3};
        for (double dx : o) for (double dy : o) for (double dz : o) {
            Vec3d pt = c.add(dx, dy, dz);
            BlockHitResult r = mc.world.raycast(new RaycastContext(eye, pt,
                    RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, p));
            if (r.getType() == HitResult.Type.BLOCK && r.getBlockPos().equals(chestPos)
                    && eye.distanceTo(r.getPos()) <= CHEST_REACH + 0.5) {
                return r;
            }
        }
        return null;
    }

    private boolean hasSock(ClientPlayerEntity p) {
        for (int i = 0; i < 36; i++) if (isSock(p.getInventory().getStack(i))) return true;
        return false;
    }

    private boolean inventoryAlmostFull(ClientPlayerEntity p) {
        int free = 0;
        for (int i = 0; i < 36; i++) if (p.getInventory().getStack(i).isEmpty()) free++;
        return free <= FULL_FREE_SLOTS && hasSock(p);
    }

    private int countSocks(GenericContainerScreenHandler h, int from) {
        int n = 0;
        for (int i = from; i < h.slots.size(); i++) if (isSock(h.getSlot(i).getStack())) n++;
        return n;
    }

    // ===================== FARMIENIE =====================

    private void farm(MinecraftClient mc, ClientPlayerEntity p) {
        if (mc.currentScreen != null) return;
        if (spawnCooldown > 0) spawnCooldown--;
        if (depositCooldown > 0) depositCooldown--;
        ignored.replaceAll((k, v) -> v - 1);
        ignored.values().removeIf(v -> v <= 0);

        List<HostileEntity> mobs = mc.world.getEntitiesByClass(HostileEntity.class,
                p.getBoundingBox().expand(SEARCH_RADIUS), e -> e.isAlive() && !ignored.containsKey(e.getUuid()));
        // trzymamy sie jednego moba dopoki zyje - nowy cel dopiero gdy poprzedni zginie / zostanie zignorowany / ucieknie
        HostileEntity target = null;
        if (chaseTarget != null && chaseTarget.isAlive() && !chaseTarget.isRemoved()
                && !ignored.containsKey(chaseTarget.getUuid())
                && p.squaredDistanceTo(chaseTarget) <= LOCK_RADIUS * LOCK_RADIUS) {
            target = chaseTarget;
        }
        if (target == null) {
            target = mobs.stream().min(Comparator.comparingDouble(p::squaredDistanceTo)).orElse(null);
        }
        double dist = target == null ? 999 : Math.sqrt(p.squaredDistanceTo(target));

        if (target != chaseTarget) {
            chaseTarget = target;
            chaseTicks = 0;
        }

        // pelny ekwipunek albo minal czas -> zanies rzeczy do skrzyni
        sinceDeposit++;
        boolean needDeposit = DEPOSIT_WHEN_FULL && depositCooldown <= 0 && !eating
                && (chestPos != null || !ENDER_COMMAND.isEmpty())
                && (inventoryAlmostFull(p)
                    || countSockItems(p) >= SOCK_DEPOSIT_MIN
                    || (sinceDeposit >= DEPOSIT_EVERY_TICKS && hasSock(p)));
        if (needDeposit) {
            // idzie gdy nie ma moba w poblizu, a jesli mobow jest caly czas duzo - po 5 s i tak idzie
            if (dist > 5 || ++depositWait > 100) {
                depositWait = 0;
                releaseKeys(mc);
                depositCooldown = DEPOSIT_COOLDOWN;
                msg(p, "ide odlozyc rzeczy do skrzyni");
                startDeposit(p);
                return;
            }
        } else {
            depositWait = 0;
        }

        int food = p.getHungerManager().getFoodLevel();
        if (eating) {
            if (food >= EAT_UNTIL || dist < 4 || findFoodSlot(p) < 0) {
                eating = false;
                mc.options.useKey.setPressed(false);
            } else {
                stopMove(mc);
                mc.options.useKey.setPressed(true);
                idleNav();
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

            // w zasiegu i widzimy go (serwer nie przyjmie bicia przez sciane)
            if (dist <= ATTACK_RANGE && p.canSee(target)) {
                stopMove(mc);
                idleNav();
                lookAt(p, target.getEyePos().add(0, -0.3, 0));
                if (p.getAttackCooldownProgress(0.5f) >= 0.95f) {
                    mc.interactionManager.attackEntity(p, target);
                    p.swingHand(Hand.MAIN_HAND);
                }
                chaseTicks = 0;
                trackStuck(mc, p, false);
                return;
            }

            // za dlugo sie goni / nie da sie dojsc -> ignoruj tego moba
            if (++chaseTicks > CHASE_GIVE_UP) {
                ignoreTarget(mc, target);
                return;
            }
            Vec3d goal = target.getPos().add(0, target.getHeight() * 0.5, 0);
            Nav nav = navigate(mc, p, goal, ATTACK_RANGE - 1.0, 0.9);
            if (nav == Nav.FAILED) {
                ignoreTarget(mc, target);
                return;
            }
            if (nav == Nav.ARRIVED) directWalk(mc, p, goal); // jestesmy blisko, dosuniecie sie do moba
            trackStuck(mc, p, true);
            return;
        }

        // ---- brak mobow: spacer do losowych, osiagalnych punktow (bez wchodzenia w sciany) ----
        if (wanderGoal == null || --wanderTimer <= 0) {
            wanderGoal = pickWanderGoal(mc, p);
            wanderTimer = 200;
            resetNav();
        }
        if (wanderGoal != null) {
            Nav nav = navigate(mc, p, wanderGoal, 0.8, 0.0);
            if (nav == Nav.MOVING) {
                trackStuck(mc, p, true);
                return;
            }
            wanderGoal = null;
        }
        blindWander(mc, p);
        trackStuck(mc, p, true);
    }

    private void ignoreTarget(MinecraftClient mc, HostileEntity target) {
        ignored.put(target.getUuid(), IGNORE_TICKS);
        chaseTarget = null;
        chaseTicks = 0;
        stopMove(mc);
        resetNav();
    }

    private Vec3d pickWanderGoal(MinecraftClient mc, ClientPlayerEntity p) {
        Pathfinder pf = new Pathfinder(mc.world);
        for (int i = 0; i < 10; i++) {
            double ang = rnd.nextDouble() * Math.PI * 2;
            double r = 6 + rnd.nextDouble() * 10;
            int x = p.getBlockX() + (int) Math.round(Math.cos(ang) * r);
            int z = p.getBlockZ() + (int) Math.round(Math.sin(ang) * r);
            for (int y = p.getBlockY() + 3; y >= p.getBlockY() - 5; y--) {
                if (pf.canStand(x, y, z)) return new Vec3d(x + 0.5, y, z + 0.5);
            }
        }
        return null;
    }

    // awaryjny spacer gdy nie ma gdzie isc wg pathfindera (np. w wodzie): skreca gdy trafi na sciane
    private void blindWander(MinecraftClient mc, ClientPlayerEntity p) {
        if (p.horizontalCollision) {
            wanderYaw = p.getYaw() + 90f + rnd.nextInt(90);
            blindTimer = 40;
        } else if (--blindTimer <= 0) {
            wanderYaw = rnd.nextFloat() * 360f - 180f;
            blindTimer = 40 + rnd.nextInt(80);
        }
        p.setYaw(MathHelper.lerpAngleDegrees(0.25f, p.getYaw(), wanderYaw));
        p.setPitch(0);
        mc.options.forwardKey.setPressed(true);
        mc.options.sprintKey.setPressed(false);
        mc.options.jumpKey.setPressed((p.horizontalCollision && p.isOnGround()) || p.isTouchingWater());
    }

    // ===================== NAWIGACJA =====================

    private void resetNav() {
        path = List.of();
        pathIdx = 0;
        pathReached = false;
        navGoal = null;
        repathTimer = 0;
        idleNav();
    }

    // wywolywane gdy bot stoi swiadomie (bije / je) - zeby nie liczyc tego jako "brak postepu"
    private void idleNav() {
        progressPos = null;
        progressTimer = 0;
        noProgress = 0;
    }

    private void stopMove(MinecraftClient mc) {
        mc.options.forwardKey.setPressed(false);
        mc.options.jumpKey.setPressed(false);
        mc.options.sprintKey.setPressed(false);
    }

    private double horizDist(ClientPlayerEntity p, BlockPos w) {
        double dx = w.getX() + 0.5 - p.getX();
        double dz = w.getZ() + 0.5 - p.getZ();
        return Math.sqrt(dx * dx + dz * dz);
    }

    private void directWalk(MinecraftClient mc, ClientPlayerEntity p, Vec3d to) {
        lookAt(p, new Vec3d(to.x, p.getEyeY(), to.z));
        mc.options.forwardKey.setPressed(true);
        mc.options.jumpKey.setPressed((p.horizontalCollision && p.isOnGround()) || p.isTouchingWater());
    }

    /**
     * Prowadzi gracza A*-trasa do punktu goal, az odleglosc (punkt na wysokosci eyeOff nad stopami -> goal) <= reach.
     * MOVING = idzie, ARRIVED = dotarl, FAILED = nie da sie dojsc / utknal.
     */
    private Nav navigate(MinecraftClient mc, ClientPlayerEntity p, Vec3d goal, double reach, double eyeOff) {
        boolean far = pathIdx < path.size() && horizDist(p, path.get(pathIdx)) > 5.0;
        if (navGoal == null || navGoal.squaredDistanceTo(goal) > 4.0 || --repathTimer <= 0 || far) {
            Pathfinder.Result r = new Pathfinder(mc.world).search(
                    p.getBlockPos(), goal, reach, eyeOff, NAV_MAX_NODES, (int) SEARCH_RADIUS + 8);
            path = r.path();
            pathIdx = 0;
            pathReached = r.reached();
            navGoal = goal;
            repathTimer = NAV_REPATH_TICKS;
        }

        if (pathIdx >= path.size()) {
            stopMove(mc);
            return pathReached ? Nav.ARRIVED : Nav.FAILED;
        }

        // przeskocz punkty, ktore juz osiagnelismy (patrzy 2 punkty do przodu)
        for (int k = Math.min(pathIdx + 2, path.size() - 1); k >= pathIdx; k--) {
            BlockPos w = path.get(k);
            if (horizDist(p, w) < 0.45 && Math.abs(p.getY() - w.getY()) < 1.6) {
                pathIdx = k + 1;
                break;
            }
        }
        if (pathIdx >= path.size()) {
            stopMove(mc);
            return pathReached ? Nav.ARRIVED : Nav.FAILED;
        }

        BlockPos wp = path.get(pathIdx);
        double dx = wp.getX() + 0.5 - p.getX();
        double dz = wp.getZ() + 0.5 - p.getZ();
        double hd = Math.sqrt(dx * dx + dz * dz);

        p.setYaw((float) (MathHelper.atan2(dz, dx) * 180.0 / Math.PI) - 90f);
        p.setPitch(0);
        mc.options.forwardKey.setPressed(true);

        boolean up = wp.getY() - p.getY() > 0.5;
        mc.options.jumpKey.setPressed(p.isOnGround() && ((up && hd < 1.4) || p.horizontalCollision) || p.isTouchingWater());

        // sprint tylko na prostych odcinkach po plaskim
        boolean straight = false;
        if (!up && Math.abs(wp.getY() - p.getY()) < 0.5 && pathIdx + 1 < path.size()) {
            BlockPos prev = pathIdx > 0 ? path.get(pathIdx - 1) : p.getBlockPos();
            BlockPos next = path.get(pathIdx + 1);
            straight = next.getY() == wp.getY()
                    && wp.getX() - prev.getX() == next.getX() - wp.getX()
                    && wp.getZ() - prev.getZ() == next.getZ() - wp.getZ();
        }
        mc.options.sprintKey.setPressed(straight && hd > 1.0);

        // brak postepu: co sekunde sprawdz czy sie ruszylismy; po ~4 s oddaj FAILED
        if (++progressTimer >= 20) {
            progressTimer = 0;
            Vec3d now = p.getPos();
            if (progressPos != null && now.distanceTo(progressPos) < 0.6) {
                noProgress++;
                repathTimer = 0; // przelicz trase od razu
            } else {
                noProgress = 0;
            }
            progressPos = now;
        }
        if (noProgress >= 4) {
            noProgress = 0;
            path = List.of();
            pathIdx = 0;
            navGoal = null;
            stopMove(mc);
            return Nav.FAILED;
        }
        return Nav.MOVING;
    }

    // ===================== PATHFINDER (A*) =====================

    /** Prosty A* po blokach: chodzenie, skok o 1 w gore, zeskok do MAX_DROP, ruchy ukosne, omija lawe/ogien/pajeczyny/kaktusy/wode. */
    static final class Pathfinder {
        record Result(List<BlockPos> path, boolean reached) {}

        private static final class Node {
            final int x, y, z;
            double g = Double.MAX_VALUE;
            Node parent;
            boolean closed;
            Node(int x, int y, int z) { this.x = x; this.y = y; this.z = z; }
        }

        private record Entry(Node n, double f) {}

        private static final int[][] DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

        private final ClientWorld w;
        private final BlockPos.Mutable mut = new BlockPos.Mutable();
        private final Map<Long, Node> nodes = new HashMap<>();
        private final PriorityQueue<Entry> open = new PriorityQueue<>(Comparator.comparingDouble((Entry e) -> e.f()));
        private Vec3d goal;
        private double reach, eyeOff;
        private int sx, sz, radius, minY, maxY;

        Pathfinder(ClientWorld w) {
            this.w = w;
        }

        Result search(BlockPos start, Vec3d goal, double reach, double eyeOff, int maxNodes, int radius) {
            this.goal = goal;
            this.reach = reach;
            this.eyeOff = eyeOff;
            this.radius = radius;
            this.sx = start.getX();
            this.sz = start.getZ();
            this.minY = w.getBottomY() + 1;
            this.maxY = w.getBottomY() + w.getHeight() - 3;

            Node s = new Node(start.getX(), start.getY(), start.getZ());
            s.g = 0;
            nodes.put(BlockPos.asLong(s.x, s.y, s.z), s);
            open.add(new Entry(s, h(s)));

            Node best = s;
            double bestH = h(s);
            int expanded = 0;
            while (!open.isEmpty() && expanded < maxNodes) {
                Node n = open.poll().n();
                if (n.closed) continue;
                n.closed = true;
                expanded++;
                double hn = h(n);
                if (hn <= 0) return new Result(build(n), true);
                if (hn < bestH) {
                    bestH = hn;
                    best = n;
                }
                expand(n);
            }
            return new Result(build(best), false);
        }

        private double dist(Node n) {
            double dx = n.x + 0.5 - goal.x, dy = n.y + eyeOff - goal.y, dz = n.z + 0.5 - goal.z;
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        }

        private double h(Node n) {
            return Math.max(0, dist(n) - reach);
        }

        private List<BlockPos> build(Node n) {
            List<BlockPos> out = new ArrayList<>();
            while (n.parent != null) {
                out.add(new BlockPos(n.x, n.y, n.z));
                n = n.parent;
            }
            Collections.reverse(out);
            return out;
        }

        private void relax(Node from, int x, int y, int z, double cost) {
            if (y < minY || y > maxY) return;
            long key = BlockPos.asLong(x, y, z);
            Node n = nodes.get(key);
            if (n == null) {
                n = new Node(x, y, z);
                nodes.put(key, n);
            }
            if (n.closed) return;
            double g = from.g + cost;
            if (g < n.g) {
                n.g = g;
                n.parent = from;
                open.add(new Entry(n, g + h(n)));
            }
        }

        private void expand(Node n) {
            for (int[] d : DIRS) {
                int dx = d[0], dz = d[1];
                int nx = n.x + dx, nz = n.z + dz;
                if (Math.abs(nx - sx) > radius || Math.abs(nz - sz) > radius) continue;

                if (dx != 0 && dz != 0) { // ukosem: tylko po plaskim i bez zahaczania o rogi
                    if (canStand(nx, n.y, nz) && body(n.x + dx, n.y, n.z) && body(n.x, n.y, n.z + dz)) {
                        relax(n, nx, n.y, nz, 1.414);
                    }
                    continue;
                }

                if (body(nx, n.y, nz)) {
                    if (floor(nx, n.y - 1, nz)) {
                        relax(n, nx, n.y, nz, 1.0);               // zwykly krok
                    } else {                                       // dziura -> zeskok
                        for (int dd = 1; dd <= MAX_DROP; dd++) {
                            if (!passable(nx, n.y - dd, nz)) break;
                            if (floor(nx, n.y - dd - 1, nz)) {
                                relax(n, nx, n.y - dd, nz, 1.0 + dd * 0.4);
                                break;
                            }
                        }
                    }
                } else if (passable(n.x, n.y + 2, n.z) && body(nx, n.y + 1, nz) && floor(nx, n.y, nz)) {
                    relax(n, nx, n.y + 1, nz, 1.6);                // skok o 1 w gore
                }
            }
        }

        // ---- sprawdzanie blokow ----

        /** Czy mozna tu stanac (miejsce na cialo + stabilna podloga). */
        boolean canStand(int x, int y, int z) {
            return body(x, y, z) && floor(x, y - 1, z);
        }

        /** Stopy i glowa wolne. */
        private boolean body(int x, int y, int z) {
            return passable(x, y, z) && passable(x, y + 1, z);
        }

        private boolean passable(int x, int y, int z) {
            mut.set(x, y, z);
            BlockState s = w.getBlockState(mut);
            if (s.isAir()) return true;
            if (isDanger(s)) return false;
            if (!s.getFluidState().isEmpty()) return false;   // woda / lawa
            return s.getCollisionShape(w, mut).isEmpty();
        }

        private boolean floor(int x, int y, int z) {
            mut.set(x, y, z);
            BlockState s = w.getBlockState(mut);
            if (s.isAir() || isDanger(s)) return false;
            VoxelShape sh = s.getCollisionShape(w, mut);
            if (sh.isEmpty()) return false;
            return sh.getMax(Direction.Axis.Y) <= 1.0001;     // plotki/mury (1.5) to nie podloga
        }

        private static boolean isDanger(BlockState s) {
            return s.isOf(Blocks.FIRE) || s.isOf(Blocks.SOUL_FIRE) || s.isOf(Blocks.COBWEB)
                    || s.isOf(Blocks.SWEET_BERRY_BUSH) || s.isOf(Blocks.POWDER_SNOW)
                    || s.isOf(Blocks.CAMPFIRE) || s.isOf(Blocks.SOUL_CAMPFIRE)
                    || s.isOf(Blocks.MAGMA_BLOCK) || s.isOf(Blocks.CACTUS) || s.isOf(Blocks.WITHER_ROSE)
                    || s.getFluidState().isIn(FluidTags.LAVA);
        }
    }

    // ===================== RESZTA (bez zmian) =====================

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

    // "Skarpeta" = to, co bot odklada. Przy DEPOSIT_ALL odklada wszystko oprocz jedzenia i broni (miecz/siekiera).
    private boolean isSock(ItemStack st) {
        if (st.isEmpty()) return false;
        if (isSockItem(st)) return true;                  // skarpety odkladane ZAWSZE, bez wzgledu na reszte regul
        if (DEPOSIT_ALL) {
            if (st.get(DataComponentTypes.FOOD) != null) return false;
            String path = Registries.ITEM.getId(st.getItem()).getPath();
            return !(path.endsWith("_sword") || path.endsWith("_axe"));
        }
        String name = st.getName().getString().toLowerCase();
        String id = Registries.ITEM.getId(st.getItem()).getPath();
        return name.contains(SOCK_NAME_PART) || id.contains(SOCK_NAME_PART);
    }

    // prawdziwa skarpeta: nazwa (np. "Skarpeta") lub id itemu zawiera SOCK_NAME_PART
    private boolean isSockItem(ItemStack st) {
        if (st.isEmpty()) return false;
        String part = SOCK_NAME_PART.toLowerCase(java.util.Locale.ROOT);
        String name = st.getName().getString().toLowerCase(java.util.Locale.ROOT);
        String id = Registries.ITEM.getId(st.getItem()).getPath();
        return name.contains(part) || id.contains(part);
    }

    // ile sztuk skarpet ma gracz w ekwipunku (wszystkie sloty, razem z hotbarem)
    private int countSockItems(ClientPlayerEntity p) {
        int n = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = p.getInventory().getStack(i);
            if (isSockItem(st)) n += st.getCount();
        }
        return n;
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
        resetNav();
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
