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
    private static final int RAIL_GAP = 1;               // espera entre colocar o trilho e colocar o carrinho
    private static final int LIGHTER_DELAY = 2;          // espera depois de trocar pro isqueiro, antes de usar
    private static final int CROSSBOW_SWAP_DELAY = 0;    // espera depois do isqueiro, antes de trocar pra crossbow
    private static final int CROSSBOW_DELAY = 0;         // espera depois de trocar pra crossbow, antes de atirar

    // Correção de ghost block: confere se o fogo ficou e clica de novo se sumiu.
    private static final boolean FIRE_VERIFY = true;
    private static final int FIRE_VERIFY_DELAY = 1;      // ticks de espera antes de conferir o fogo
    private static final int MAX_FIRE_TRIES = 2;         // total de cliques do isqueiro

    private enum Step {
        IDLE, PLACE_CART, WAIT_CART,
        SELECT_LIGHTER, IGNITE, VERIFY_FIRE,
        SELECT_CROSSBOW, SHOOT
    }

    private Step step = Step.IDLE;
    private boolean wasDown = false;
    private int railSlot, cartSlot, lighterSlot, crossbowSlot;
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

        // Abriu uma tela ou um item saiu do slot: cancela
        if (mc.currentScreen != null || !hasPendingItems(player)) {
            step = Step.IDLE;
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
                if (findCart(mc) != null) step = Step.SELECT_LIGHTER;
                else if (++waitTicks > 10) step = Step.IDLE;   // carrinho não apareceu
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
                // Escolhe o ponto do fogo uma vez; a repetição usa o mesmo ponto.
                if (fireHit == null) fireHit = chooseFireHit(mc, player);
                if (fireHit == null) {
                    step = Step.IDLE;   // não há onde acender: não atira
                    return;
                }
                firePos = fireHit.getBlockPos().offset(fireHit.getSide());
                mc.interactionManager.interactBlock(player, Hand.MAIN_HAND, fireHit);
                player.swingHand(Hand.MAIN_HAND);
                fireTries++;
                if (FIRE_VERIFY) {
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
                } else if (fireThere) {
                    delay = CROSSBOW_SWAP_DELAY;
                    step = Step.SELECT_CROSSBOW;
                } else {
                    step = Step.IDLE;     // fogo não pegou: não atira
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
        fireTries = 0;
        railSlot = findSlot(player, s -> s.isIn(ItemTags.RAILS));
        cartSlot = findSlot(player, s -> s.isOf(Items.TNT_MINECART));
        lighterSlot = findSlot(player, s -> s.isOf(Items.FLINT_AND_STEEL));

        // Com mais de uma crossbow, usa a que está carregada
        crossbowSlot = findSlot(player, s -> s.isOf(Items.CROSSBOW) && CrossbowItem.isCharged(s));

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

    // Só exige o que ainda vai ser usado: no sobrevivência o trilho e o carrinho
    // saem do slot ao serem colocados, e o isqueiro pode quebrar no último uso.
    private boolean hasPendingItems(ClientPlayerEntity player) {
        var inv = player.getInventory();
        boolean needsCart = step == Step.PLACE_CART;
        boolean needsLighter = step == Step.PLACE_CART || step == Step.WAIT_CART
                || step == Step.SELECT_LIGHTER || (step == Step.IGNITE && fireTries == 0);
        return (!needsCart || inv.getStack(cartSlot).isOf(Items.TNT_MINECART))
                && (!needsLighter || inv.getStack(lighterSlot).isOf(Items.FLINT_AND_STEEL))
                && inv.getStack(crossbowSlot).isOf(Items.CROSSBOW);
    }

    // Usa o bloco que você está mirando; se a mira estiver no carrinho ou no trilho,
    // acende no chão do bloco logo antes do trilho.
    private BlockHitResult chooseFireHit(MinecraftClient mc, ClientPlayerEntity player) {
        if (mc.crosshairTarget instanceof BlockHitResult aimed
                && aimed.getType() == HitResult.Type.BLOCK
                && !aimed.getBlockPos().equals(railPos)) {
            BlockPos pos = aimed.getBlockPos().offset(aimed.getSide());
            if (!pos.equals(railPos) && mc.world.getBlockState(pos).isReplaceable()) return aimed;
        }

        BlockPos front = railPos.offset(player.getHorizontalFacing().getOpposite());
        BlockPos floor = front.down();
        if (!mc.world.getBlockState(front).isReplaceable()
                || !mc.world.getBlockState(floor).isSideSolidFullSquare(mc.world, floor, Direction.UP)) {
            return null;
        }
        Vec3d top = new Vec3d(floor.getX() + 0.5, floor.getY() + 1.0, floor.getZ() + 0.5);
        return new BlockHitResult(top, Direction.UP, floor, false);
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
