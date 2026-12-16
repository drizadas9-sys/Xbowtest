package com.railmacro;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.block.AbstractFireBlock;
import net.minecraft.block.AbstractRailBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.CrossbowItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

public class RailMacroClient implements ClientModInitializer {

    // Ticks extras de espera (20 ticks = 1 segundo). Aumente para ficar mais lento.
    private static final int RAIL_GAP = 1;               // entre o trilho e o carrinho
    private static final int LIGHTER_DELAY = 1;          // entre o carrinho e puxar o isqueiro
    private static final int AIM_DELAY = 2;              // tempo para mirar antes de o isqueiro ser usado
    private static final int CROSSBOW_SWAP_DELAY = 2;    // entre o fogo confirmado e puxar a crossbow
    private static final int CROSSBOW_DELAY = 2;         // entre puxar a crossbow e atirar
    private static final int FIRE_VERIFY_DELAY = 2;      // entre usar o isqueiro e conferir o fogo
    private static final int FIRE_TIMEOUT = 100;         // tempo para mirar num lugar válido antes de cancelar

    private enum Step { IDLE, PLACE_CART, SELECT_LIGHTER, AIM_FIRE, VERIFY_FIRE, SELECT_CROSSBOW, SHOOT }

    private Step step = Step.IDLE;
    private boolean wasDown = false;
    private int railSlot, cartSlot, lighterSlot, crossbowSlot;
    private BlockPos railPos;
    private BlockPos firePos;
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

        // Apertar o botão de novo cancela
        if (pressed) {
            step = Step.IDLE;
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
            case PLACE_CART -> placeCart(mc, player);
            case SELECT_LIGHTER -> {
                player.getInventory().setSelectedSlot(lighterSlot);
                waitTicks = 0;
                delay = AIM_DELAY;
                step = Step.AIM_FIRE;
            }
            case AIM_FIRE -> {
                if (++waitTicks > FIRE_TIMEOUT) {
                    step = Step.IDLE;
                    return;
                }
                // Só acende quando a mira está num lugar que aceita fogo, fora do trilho
                if (!(mc.crosshairTarget instanceof BlockHitResult aimed)
                        || aimed.getType() != HitResult.Type.BLOCK
                        || aimed.getBlockPos().equals(railPos)) return;
                BlockPos pos = aimed.getBlockPos().offset(aimed.getSide());
                if (pos.equals(railPos) || !mc.world.getBlockState(pos).isReplaceable()) return;
                firePos = pos;
                useOnBlock(mc, player, lighterSlot, aimed);
                delay = FIRE_VERIFY_DELAY;
                step = Step.VERIFY_FIRE;
            }
            case VERIFY_FIRE -> {
                if (mc.world.getBlockState(firePos).getBlock() instanceof AbstractFireBlock) {
                    delay = CROSSBOW_SWAP_DELAY;
                    step = Step.SELECT_CROSSBOW;
                } else {
                    step = Step.AIM_FIRE;    // o fogo não pegou: tenta de novo na mira
                }
            }
            case SELECT_CROSSBOW -> {
                player.getInventory().setSelectedSlot(crossbowSlot);
                delay = CROSSBOW_DELAY;
                step = Step.SHOOT;
            }
            case SHOOT -> shoot(mc, player);
            default -> step = Step.IDLE;
        }
    }

    private void start(MinecraftClient mc, ClientPlayerEntity player) {
        railSlot = findSlot(player, s -> s.isIn(ItemTags.RAILS));
        cartSlot = findSlot(player, s -> s.isOf(Items.TNT_MINECART));
        lighterSlot = findSlot(player, s -> s.isOf(Items.FLINT_AND_STEEL));

        // Com mais de uma crossbow, usa a que está carregada
        crossbowSlot = findSlot(player, s -> s.isOf(Items.CROSSBOW) && CrossbowItem.isCharged(s));

        if (railSlot == -1 || cartSlot == -1 || lighterSlot == -1 || crossbowSlot == -1) return;

        if (!(mc.crosshairTarget instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return;

        firePos = null;
        waitTicks = 0;
        delay = 0;

        BlockPos target = hit.getBlockPos();
        if (mc.world.getBlockState(target).getBlock() instanceof AbstractRailBlock) {
            // Já está mirando num trilho: só coloca o carrinho
            railPos = target;
        } else {
            railPos = mc.world.getBlockState(target).isReplaceable()
                    ? target
                    : target.offset(hit.getSide());
            useOnBlock(mc, player, railSlot, hit);
            delay = RAIL_GAP;
        }
        step = Step.PLACE_CART;
    }

    private void placeCart(MinecraftClient mc, ClientPlayerEntity player) {
        // Trilho que não existe no cliente: para a macro aqui
        if (!(mc.world.getBlockState(railPos).getBlock() instanceof AbstractRailBlock)) {
            step = Step.IDLE;
            return;
        }
        Vec3d topOfRail = new Vec3d(railPos.getX() + 0.5, railPos.getY() + 0.125, railPos.getZ() + 0.5);
        useOnBlock(mc, player, cartSlot, new BlockHitResult(topOfRail, Direction.UP, railPos, false));
        delay = LIGHTER_DELAY;
        step = Step.SELECT_LIGHTER;
    }

    // Troca de slot e usa no mesmo tick. interactBlock e interactItem já enviam
    // o slot selecionado ao servidor antes do pacote de uso.
    private void useOnBlock(MinecraftClient mc, ClientPlayerEntity player, int slot, BlockHitResult hit) {
        player.getInventory().setSelectedSlot(slot);
        mc.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
        player.swingHand(Hand.MAIN_HAND);
    }

    private void shoot(MinecraftClient mc, ClientPlayerEntity player) {
        player.getInventory().setSelectedSlot(crossbowSlot);
        mc.interactionManager.interactItem(player, Hand.MAIN_HAND);
        step = Step.IDLE;
    }

    // Só exige o que ainda vai ser usado: no sobrevivência o trilho e o carrinho
    // saem do slot ao serem colocados, e o isqueiro pode quebrar no último uso.
    private boolean hasPendingItems(ClientPlayerEntity player) {
        var inv = player.getInventory();
        boolean needsCart = step == Step.PLACE_CART;
        boolean needsLighter = step == Step.PLACE_CART || step == Step.SELECT_LIGHTER || step == Step.AIM_FIRE;
        return (!needsCart || inv.getStack(cartSlot).isOf(Items.TNT_MINECART))
                && (!needsLighter || inv.getStack(lighterSlot).isOf(Items.FLINT_AND_STEEL))
                && inv.getStack(crossbowSlot).isOf(Items.CROSSBOW);
    }

    private int findSlot(ClientPlayerEntity player, java.util.function.Predicate<ItemStack> test) {
        for (int i = 0; i < 9; i++) {
            ItemStack s = player.getInventory().getStack(i);
            if (!s.isEmpty() && test.test(s)) return i;
        }
        return -1;
    }
}
