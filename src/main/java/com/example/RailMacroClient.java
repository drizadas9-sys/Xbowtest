package com.railmacro;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.block.AbstractRailBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.vehicle.AbstractMinecartEntity;
import net.minecraft.entity.vehicle.TntMinecartEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.MinecartItem;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.List;

public class RailMacroClient implements ClientModInitializer {

    // Atrasos em ticks (20 ticks = 1 segundo).
    private static final int LIGHTER_DELAY = 3;   // espera depois de trocar pro isqueiro
    private static final int CHECK_DELAY = 2;     // espera depois de clicar, antes de conferir se acendeu
    private static final int MAX_TRIES = 4;       // tentativas de acender
    private static final int CROSSBOW_DELAY = 1;  // espera depois de trocar pra crossbow, antes de atirar

    // Vira a câmera para o carrinho antes de usar o isqueiro.
    private static final boolean LOOK_AT_CART = true;

    // Mostra o resultado em cima da hotbar.
    private static final boolean DEBUG = true;

    private enum Step {
        IDLE, PLACE_RAIL, PLACE_CART, WAIT_CART,
        SELECT_LIGHTER, IGNITE, CHECK_LIT, SELECT_CROSSBOW, SHOOT
    }

    private Step step = Step.IDLE;
    private boolean wasDown = false;
    private int railSlot, cartSlot, lighterSlot, crossbowSlot;
    private BlockPos railPos;
    private BlockHitResult railHit;
    private int waitTicks = 0;
    private int delay = 0;
    private int attempts = 0;
    private String lastResult = "-";

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(MinecraftClient mc) {
        ClientPlayerEntity player = mc.player;
        if (player == null || mc.world == null || mc.interactionManager == null) {
            step = Step.IDLE;
            return;
        }

        boolean down = GLFW.glfwGetMouseButton(mc.getWindow().getHandle(), GLFW.GLFW_MOUSE_BUTTON_4) == GLFW.GLFW_PRESS;
        boolean pressed = down && !wasDown;
        wasDown = down;

        if (step == Step.IDLE) {
            if (pressed && mc.currentScreen == null) start(mc, player);
            return;
        }

        if (delay > 0) {
            delay--;
            return;
        }

        switch (step) {
            case PLACE_RAIL -> {
                player.getInventory().setSelectedSlot(railSlot);
                mc.interactionManager.interactBlock(player, Hand.MAIN_HAND, railHit);
                player.swingHand(Hand.MAIN_HAND);
                step = Step.PLACE_CART;
            }
            case PLACE_CART -> {
                player.getInventory().setSelectedSlot(cartSlot);
                BlockHitResult onRail = new BlockHitResult(
                        Vec3d.ofCenter(railPos), Direction.UP, railPos, false);
                mc.interactionManager.interactBlock(player, Hand.MAIN_HAND, onRail);
                player.swingHand(Hand.MAIN_HAND);
                waitTicks = 0;
                step = Step.WAIT_CART;
            }
            case WAIT_CART -> {
                if (findCart(mc) != null || ++waitTicks > 10) step = Step.SELECT_LIGHTER;
            }
            case SELECT_LIGHTER -> {
                player.getInventory().setSelectedSlot(lighterSlot);
                attempts = 0;
                lastResult = "-";
                delay = LIGHTER_DELAY;
                step = Step.IGNITE;
            }
            case IGNITE -> {
                AbstractMinecartEntity cart = findCart(mc);
                if (cart == null) {
                    debug(player, "isqueiro: carrinho nao encontrado");
                    delay = 1;
                    step = Step.SELECT_CROSSBOW;
                } else {
                    attempts++;
                    if (LOOK_AT_CART) lookAt(player, cart);

                    // Mesmo par de cliques que o jogo manda ao clicar com botão direito num carrinho
                    EntityHitResult ehr = new EntityHitResult(cart, cart.getBoundingBox().getCenter());
                    ActionResult r = mc.interactionManager.interactEntityAtLocation(player, cart, ehr, Hand.MAIN_HAND);
                    if (!r.isAccepted()) {
                        r = mc.interactionManager.interactEntity(player, cart, Hand.MAIN_HAND);
                    }
                    player.swingHand(Hand.MAIN_HAND);
                    lastResult = String.valueOf(r);
                    delay = CHECK_DELAY;
                    step = Step.CHECK_LIT;
                }
            }
            case CHECK_LIT -> {
                AbstractMinecartEntity cart = findCart(mc);
                boolean lit = cart instanceof TntMinecartEntity t && t.isPrimed();
                if (lit || cart == null || attempts >= MAX_TRIES) {
                    debug(player, "isqueiro: " + (lit ? "ACESO" : "NAO acendeu")
                            + " | tentativas " + attempts + " | resultado " + lastResult);
                    delay = 1;
                    step = Step.SELECT_CROSSBOW;
                } else {
                    step = Step.IGNITE;
                }
            }
            case SELECT_CROSSBOW -> {
                player.getInventory().setSelectedSlot(crossbowSlot);
                delay = CROSSBOW_DELAY;
                step = Step.SHOOT;
            }
            case SHOOT -> {
                mc.interactionManager.interactItem(player, Hand.MAIN_HAND);
                step = Step.IDLE;
            }
            default -> step = Step.IDLE;
        }
    }

    private void start(MinecraftClient mc, ClientPlayerEntity player) {
        railSlot = findSlot(player, s -> s.isIn(ItemTags.RAILS));
        cartSlot = findSlot(player, s -> s.isOf(Items.TNT_MINECART));
        if (cartSlot == -1) cartSlot = findSlot(player, s -> s.getItem() instanceof MinecartItem);
        lighterSlot = findSlot(player, s -> s.isOf(Items.FLINT_AND_STEEL));
        crossbowSlot = findSlot(player, s -> s.isOf(Items.CROSSBOW));

        if (railSlot == -1 || cartSlot == -1 || lighterSlot == -1 || crossbowSlot == -1) return;

        if (!(mc.crosshairTarget instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return;

        BlockPos target = hit.getBlockPos();
        if (mc.world.getBlockState(target).getBlock() instanceof AbstractRailBlock) {
            railPos = target;
            step = Step.PLACE_CART;
        } else {
            railPos = mc.world.getBlockState(target).isReplaceable()
                    ? target
                    : target.offset(hit.getSide());
            railHit = hit;
            step = Step.PLACE_RAIL;
        }
    }

    private void lookAt(ClientPlayerEntity player, AbstractMinecartEntity cart) {
        Vec3d eye = player.getEyePos();
        Vec3d t = cart.getBoundingBox().getCenter();
        double dx = t.x - eye.x;
        double dy = t.y - eye.y;
        double dz = t.z - eye.z;
        double h = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, h));
        player.setYaw(yaw);
        player.setPitch(pitch);
    }

    private void debug(ClientPlayerEntity player, String msg) {
        if (DEBUG) player.sendMessage(Text.literal(msg), true);
    }

    private AbstractMinecartEntity findCart(MinecraftClient mc) {
        List<AbstractMinecartEntity> list = mc.world.getEntitiesByClass(
                AbstractMinecartEntity.class, new Box(railPos).expand(1.0), e -> true);
        return list.isEmpty() ? null : list.get(0);
    }

    private int findSlot(ClientPlayerEntity player, java.util.function.Predicate<ItemStack> test) {
        for (int i = 0; i < 9; i++) {
            ItemStack s = player.getInventory().getStack(i);
            if (!s.isEmpty() && test.test(s)) return i;
        }
        return -1;
    }
}
