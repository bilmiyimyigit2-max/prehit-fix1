package com.example.autoprehit;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.SwordItem;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

/**
 * Auto PreHit v1.2
 *
 * Tetik: crosshair bir oyuncunun hitbox'ına girdiği an (yaklaşmak tek başına yetmez).
 *   1) O tick'te elindeki eşyadan en güçlü kılıca geçer ve hedefi kilitler.
 *   2) Sunucu kılıcı görsün diye MIN_ARM_TICKS bekler, hedef erişimdeyse vurur.
 *   3) Vurur vurmaz eski slottaki eşyaya geri döner.
 */
public class AutoPreHitClient implements ClientModInitializer {

    private static final int MIN_ARM_TICKS = 1;     // 0 yaparsan aynı tick'te vurur ama kılıç hasarı işlenmez
    private static final int MAX_ARM_TICKS = 8;     // bu süre içinde vuramazsa vazgeçip geri döner
    private static final double REACH = 3.0;        // vuruş menzili (hitbox'a olan mesafe)
    private static final int LOCKOUT_TICKS = 12;    // vuruştan sonra yeniden tetiklenme bekleme

    private static KeyBinding toggleKey;
    private static boolean enabled = false;
    private static boolean armed = false;
    private static int armedTicks = 0;
    private static int swordSlot = -1;
    private static int prevSlot = -1;
    private static int lockout = 0;
    private static PlayerEntity lockedTarget = null;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autoprehit.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_R,
                "category.autoprehit"
        ));
        ClientTickEvents.END_CLIENT_TICK.register(AutoPreHitClient::onTick);

        // Klavyesiz cihazlar (telefon/tablet) için: sohbete /autoprehit yazınca aç/kapa.
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                dispatcher.register(ClientCommandManager.literal("autoprehit").executes(ctx -> {
                    toggle(MinecraftClient.getInstance());
                    return 1;
                })));
    }

    private static void toggle(MinecraftClient client) {
        enabled = !enabled;
        if (!enabled) restoreIfArmed(client);
        armed = false;
        lockedTarget = null;
        lockout = 0;
        if (client.player != null) {
            client.player.sendMessage(
                    Text.literal("Auto PreHit: " + (enabled ? "AÇIK" : "KAPALI")), true);
        }
    }

    private static void onTick(MinecraftClient client) {
        while (toggleKey.wasPressed()) {
            toggle(client);
        }

        ClientPlayerEntity player = client.player;
        ClientPlayNetworkHandler net = client.getNetworkHandler();
        if (!enabled || player == null || net == null
                || client.world == null || client.interactionManager == null
                || client.currentScreen != null) {
            armed = false;
            lockedTarget = null;
            return;
        }

        if (lockout > 0) lockout--;
        PlayerInventory inv = player.getInventory();

        if (armed) {
            tickArmed(client, player, net, inv);
            return;
        }

        if (lockout > 0 || player.isUsingItem()) return;
        // Elinde zaten kılıç varsa normal oyun: dokunma.
        if (inv.getStack(inv.selectedSlot).getItem() instanceof SwordItem) return;

        // Tetik: crosshair bir oyuncunun hitbox'ında mı?
        if (!(client.crosshairTarget instanceof EntityHitResult hit)
                || !(hit.getEntity() instanceof PlayerEntity target)
                || !target.isAlive() || target.isSpectator()) {
            return;
        }

        int sword = findBestSword(inv);
        if (sword < 0) return;

        // 1. aşama: kılıca geç, hedefi kilitle.
        armed = true;
        armedTicks = 0;
        lockedTarget = target;
        prevSlot = inv.selectedSlot;
        swordSlot = sword;
        inv.selectedSlot = sword;
        net.sendPacket(new UpdateSelectedSlotC2SPacket(sword));
    }

    private static void tickArmed(MinecraftClient client, ClientPlayerEntity player,
                                  ClientPlayNetworkHandler net, PlayerInventory inv) {
        armedTicks++;

        // Oyuncu kendisi slot değiştirdiyse karışma.
        if (inv.selectedSlot != swordSlot) {
            armed = false;
            lockedTarget = null;
            return;
        }

        PlayerEntity target = lockedTarget;
        if (target == null || !target.isAlive()) {
            restore(net, inv);
            return;
        }

        // 2. aşama: sunucu kılıcı gördü ve hedef menzildeyse vur, hemen geri dön.
        if (armedTicks > MIN_ARM_TICKS && distanceToBox(player, target) <= REACH) {
            client.interactionManager.attackEntity(player, target);
            player.swingHand(Hand.MAIN_HAND);
            restore(net, inv);
            lockout = LOCKOUT_TICKS;
            return;
        }

        // Çok bekledi ya da hedef uzaklaştı: vuramadan geri dön.
        if (armedTicks >= MAX_ARM_TICKS) {
            restore(net, inv);
            lockout = 5;
        }
    }

    private static void restore(ClientPlayNetworkHandler net, PlayerInventory inv) {
        inv.selectedSlot = prevSlot;
        net.sendPacket(new UpdateSelectedSlotC2SPacket(prevSlot));
        armed = false;
        lockedTarget = null;
    }

    private static void restoreIfArmed(MinecraftClient client) {
        if (armed && client.player != null && client.getNetworkHandler() != null) {
            restore(client.getNetworkHandler(), client.player.getInventory());
        }
    }

    /** Göz noktasından hedefin hitbox'ına en yakın noktaya mesafe. */
    private static double distanceToBox(ClientPlayerEntity player, PlayerEntity target) {
        Vec3d eye = player.getEyePos();
        Box b = target.getBoundingBox();
        double x = MathHelper.clamp(eye.x, b.minX, b.maxX);
        double y = MathHelper.clamp(eye.y, b.minY, b.maxY);
        double z = MathHelper.clamp(eye.z, b.minZ, b.maxZ);
        return eye.distanceTo(new Vec3d(x, y, z));
    }

    private static int findBestSword(PlayerInventory inv) {
        int best = -1;
        float bestDamage = -1f;
        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).getItem() instanceof SwordItem sword
                    && sword.getAttackDamage() > bestDamage) {
                bestDamage = sword.getAttackDamage();
                best = i;
            }
        }
        return best;
    }
          }
