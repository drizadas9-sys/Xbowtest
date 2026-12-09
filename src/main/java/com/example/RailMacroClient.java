package com.railmacro;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.block.AbstractFireBlock;
import net.minecraft.block.AbstractRailBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.vehicle.AbstractMinecartEntity;
import net.minecraft.item.CrossbowItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.MinecartItem;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.List;

public class RailMacroClient implements ClientModInitializer {

    // Atrasos em ticks (20 ticks = 1 segundo = 0,05 s por tick).
    private static final int RAIL_GAP = 2;               // espera entre colocar o trilho e colocar o carrinho
    private static final int LIGHTER_DELAY = 3;          // espera depois de trocar pro isqueiro, antes de usar
    private static final int CROSSBOW_SWAP_DELAY = 0;    // espera depois do isqueiro, antes de trocar pra crossbow
    private static final int CROSSBOW_DELAY = 1;         // espera depois de trocar pra crossbow, antes de atirar
    private static final int DOUBLE_DELAY = 1;           // espera entre o 1o tiro e a troca pra 2a crossbow

    // Correção de ghost block: confere se o fogo ficou e clica de novo se sumiu.
    private static final boolean FIRE_VERIFY = true;
    private static final int FIRE_VERIFY_DELAY = 2;      // ticks de espera antes de conferir o fogo
    private static final int MAX_FIRE_TRIES = 2;         // total de cliques do isqueiro

    private enum Step {
        IDLE, PLACE_CART, WAIT_CART,
        SELECT_LIGHTER, IGNITE, VERIFY_FIRE,
        SELECT_CROSSBOW, SHOOT, SELECT_CROSSBOW2, SHOOT2
    }

    private Step step = Step.IDLE;
    private boolean wasDown = false;
    private int railSlot, cartSlot, lighterSlot, crossbowSlot, crossbowSlot2;
    private BlockPos railPos;
    private BlockHitResult fireHit;
    private BlockPos firePos;
    private int fireTries = 0;
    private int waitTicks = 0;
    private int delay = 0;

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
            case PLACE_CART -> {
                // Se o servidor recusou o trilho, para a macro aqui
                if (!(mc.world.getBlockState(railPos).getBlock() instanceof AbstractRailBlock)) {
                    step = Step.IDLE;
                    return;
                }
                player.getInventory().setSelectedSlot(cartSlot);
                Vec3d topOfRail = new Vec3d(
                        railPos.getX() + 0.5, railPos.getY() + 0.125, railPos.getZ() + 0.5);
                BlockHitResult onRail = new BlockHitResult(topOfRail, Direction.UP, railPos, false);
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
                fireHit = null;
                firePos = null;
                fireTries = 0;
                delay = LIGHTER_DELAY;
                step = Step.IGNITE;
            }
            case IGNITE -> {
                // Na primeira vez, guarda onde você está mirando. Nas repetições, usa o mesmo ponto.
                if (fireHit == null && mc.crosshairTarget instanceof BlockHitResult aimed
                        && aimed.getType() == HitResult.Type.BLOCK) {
                    fireHit = aimed;
                    firePos = aimed.getBlockPos().offset(aimed.getSide());
                }
                if (fireHit != null) {
                    mc.interactionManager.interactBlock(player, Hand.MAIN_HAND, fireHit);
                    player.swingHand(Hand.MAIN_HAND);
                    fireTries++;
                }
                if (FIRE_VERIFY && fireHit != null) {
                    delay = FIRE_VERIFY_DELAY;
                    step = Step.VERIFY_FIRE;
                } else {
                    delay = CROSSBOW_SWAP_DELAY;
                    step = Step.SELECT_CROSSBOW;
                }
            }
            case VERIFY_FIRE -> {
                boolean fireThere = mc.world.getBlockState(firePos).getBlock() instanceof AbstractFireBlock;
                if (!fireThere && fireTries < MAX_FIRE_TRIES) {
                    step = Step.IGNITE;   // o fogo sumiu: clica de novo
                } else {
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
                if (crossbowSlot2 != -1) {
                    delay = DOUBLE_DELAY;
                    step = Step.SELECT_CROSSBOW2;
                } else {
                    step = Step.IDLE;
                }
            }
            case SELECT_CROSSBOW2 -> {
                player.getInventory().setSelectedSlot(crossbowSlot2);
                delay = CROSSBOW_DELAY;
                step = Step.SHOOT2;
            }
            case SHOOT2 -> {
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

        // Crossbows: as carregadas têm prioridade (double xbow se houver duas carregadas)
        int firstLoaded = -1, secondLoaded = -1, anyUnloaded = -1;
        for (int i = 0; i < 9; i++) {
            ItemStack s = player.getInventory().getStack(i);
            if (!s.isOf(Items.CROSSBOW)) continue;
            if (CrossbowItem.isCharged(s)) {
                if (firstLoaded == -1) firstLoaded = i;
                else if (secondLoaded == -1) secondLoaded = i;
            } else if (anyUnloaded == -1) {
                anyUnloaded = i;
            }
        }
        crossbowSlot = firstLoaded != -1 ? firstLoaded : anyUnloaded;
        crossbowSlot2 = secondLoaded;

        if (railSlot == -1 || cartSlot == -1 || lighterSlot == -1 || crossbowSlot == -1) return;

        if (!(mc.crosshairTarget instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return;

        BlockPos target = hit.getBlockPos();
        if (mc.world.getBlockState(target).getBlock() instanceof AbstractRailBlock) {
            // Já está mirando num trilho: só coloca o carrinho
            railPos = target;
            step = Step.PLACE_CART;
        } else {
            railPos = mc.world.getBlockState(target).isReplaceable()
                    ? target
                    : target.offset(hit.getSide());
            // Coloca o trilho já, com a mira atual
            player.getInventory().setSelectedSlot(railSlot);
            mc.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
            player.swingHand(Hand.MAIN_HAND);
            delay = RAIL_GAP;
            step = Step.PLACE_CART;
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
