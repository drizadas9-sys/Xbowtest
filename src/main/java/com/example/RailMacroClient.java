package com.railmacro;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.block.AbstractRailBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.vehicle.AbstractMinecartEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.MinecartItem;
import net.minecraft.registry.tag.ItemTags;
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

    // Atrasos em ticks (20 ticks = 1 segundo = 0,05 s por tick).
    private static final int LIGHTER_DELAY = 3;          // espera depois de trocar pro isqueiro, antes de usar
    private static final int USE_TIMEOUT = 8;            // quanto espera a confirmação de que o isqueiro foi usado
    private static final int CROSSBOW_SWAP_DELAY = 2;    // espera depois de usar o isqueiro, antes de trocar pra crossbow
    private static final int CROSSBOW_DELAY = 1;         // espera depois de trocar pra crossbow, antes de atirar

    private enum Step {
        IDLE, PLACE_RAIL, PLACE_CART, WAIT_CART,
        SELECT_LIGHTER, IGNITE, WAIT_USE, SELECT_CROSSBOW, SHOOT
    }

    private Step step = Step.IDLE;
    private boolean wasDown = false;
    private int railSlot, cartSlot, lighterSlot, crossbowSlot;
    private BlockPos railPos;
    private BlockHitResult railHit;
    private int waitTicks = 0;
    private int delay = 0;
    private int flintDamage = 0;

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);

        // Enquanto a macro roda, o isqueiro nunca é usado em bloco (não deixa fogo no chão)
        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            if (step != Step.IDLE && player.getStackInHand(hand).isOf(Items.FLINT_AND_STEEL)) {
                return ActionResult.FAIL;
            }
            return ActionResult.PASS;
        });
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
                flintDamage = player.getInventory().getStack(lighterSlot).getDamage();
                delay = LIGHTER_DELAY;
                step = Step.IGNITE;
            }
            case IGNITE -> {
                // Se você está mirando num carrinho, usa esse. Senão, usa o que a macro colocou.
                AbstractMinecartEntity cart = null;
                if (mc.crosshairTarget instanceof EntityHitResult ehr
                        && ehr.getEntity() instanceof AbstractMinecartEntity aimed) {
                    cart = aimed;
                }
                if (cart == null) cart = findCart(mc);

                if (cart != null) {
                    EntityHitResult hitResult = new EntityHitResult(cart, cart.getBoundingBox().getCenter());
                    ActionResult r = mc.interactionManager.interactEntityAtLocation(player, cart, hitResult, Hand.MAIN_HAND);
                    if (!r.isAccepted()) {
                        mc.interactionManager.interactEntity(player, cart, Hand.MAIN_HAND);
                    }
                    player.swingHand(Hand.MAIN_HAND);
                }
                waitTicks = 0;
                step = Step.WAIT_USE;
            }
            case WAIT_USE -> {
                // Só segue para a crossbow depois que o isqueiro gastou durabilidade (foi usado)
                ItemStack flint = player.getInventory().getStack(lighterSlot);
                boolean used = flint.isEmpty() || flint.getDamage() > flintDamage;
                if (used || ++waitTicks > USE_TIMEOUT) {
                    delay = CROSSBOW_SWAP_DELAY;
                    step = Step.SELECT_CROSSBOW;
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
