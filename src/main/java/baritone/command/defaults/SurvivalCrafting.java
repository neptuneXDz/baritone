/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.command.defaults;

import baritone.api.IBaritone;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.crafting.display.RecipeDisplayId;
import net.minecraft.network.protocol.game.ServerboundPlaceRecipePacket;

/**
 * Uses only recipes confirmed by the connected server's recipe-book packets.
 * All crafting clicks go through the normal client game-mode/container protocol.
 */
final class SurvivalCrafting {

    enum Result {
        NOT_READY,
        REQUESTED,
        WAITING_FOR_RESULT,
        CRAFTED
    }

    private final IBaritone baritone;
    private Item pendingOutput;
    private RecipeDisplayId pendingRecipe;
    private int pendingContainerId = -1;
    private int waitTicks;
    private int inventoryCountBeforeCraft;
    private boolean resultClickSent;
    private boolean pendingManualCraft;

    SurvivalCrafting(IBaritone baritone) {
        this.baritone = baritone;
    }

    Result craftMax(Item output, SurvivalRecipeBook recipeBook) {
        return craft(output, recipeBook, true);
    }

    Result craftOnce(Item output, SurvivalRecipeBook recipeBook) {
        return craft(output, recipeBook, false);
    }

    boolean hasPending() {
        return pendingOutput != null;
    }

    Result advancePending(SurvivalRecipeBook recipeBook) {
        if (pendingOutput == null) {
            return Result.NOT_READY;
        }
        return craft(pendingOutput, recipeBook, false);
    }

    private Result craft(Item output, SurvivalRecipeBook recipeBook, boolean craftAll) {
        Player player = baritone.getPlayerContext().player();
        if (player == null || output == null) {
            return Result.NOT_READY;
        }

        AbstractContainerMenu menu = player.containerMenu;
        // The player inventory's 2x2 grid is sufficient for planks, sticks,
        // and a crafting table. Larger recipes require a placed crafting table.
        if (!(menu instanceof InventoryMenu) && !(menu instanceof CraftingMenu)) {
            return Result.NOT_READY;
        }
        if (!menu.getCarried().isEmpty()) {
            return Result.NOT_READY;
        }

        if (pendingOutput != null) {
            if (pendingOutput != output || pendingContainerId != menu.containerId) {
                clearPending();
                return Result.NOT_READY;
            }
            if (resultClickSent) {
                // Quick-moving armour from a crafting result may equip it
                // directly instead of increasing the main inventory count.
                // Treat that server-confirmed equipment-slot update as success
                // so the controller does not retry the same recipe.
                if (player.getInventory().countItem(output) > inventoryCountBeforeCraft
                        || isEquipped(player, output)) {
                    clearPending();
                    return Result.CRAFTED;
                }
                if (waitTicks-- > 0) {
                    return Result.WAITING_FOR_RESULT;
                }
                clearPending();
                return Result.NOT_READY;
            }

            if (waitTicks-- > 0) {
                return Result.WAITING_FOR_RESULT;
            }

            var resultSlot = menu.slots.get(0);
            if (resultSlot.hasItem() && resultSlot.getItem().is(output)) {
                int slotIndex = menu.slots.indexOf(resultSlot);
                if (slotIndex < 0) {
                    clearPending();
                    return Result.NOT_READY;
                }
                baritone.getPlayerContext().playerController().windowClick(
                        menu.containerId, slotIndex, 0, ContainerInput.QUICK_MOVE, player);
                resultClickSent = true;
                waitTicks = 20;
                return Result.WAITING_FOR_RESULT;
            }

            clearPending();
            return Result.NOT_READY;
        }

        var recipe = recipeBook.findUnlocked(output, player.level());
        if (recipe.isEmpty()) {
            // Some worlds/servers do not send the crafting-table recipe-book
            // unlock even after the player has four planks. The 2x2 inventory
            // grid can still craft it normally, so arrange the ingredients
            // with ordinary container clicks instead of waiting forever.
            if (output != Items.CRAFTING_TABLE || !(menu instanceof InventoryMenu)) {
                return Result.NOT_READY;
            }
            int sourceSlot = findPlankStack(menu);
            if (sourceSlot < 0 || menu.slots.get(sourceSlot).getItem().getCount() < 4) {
                return Result.NOT_READY;
            }
            var controller = baritone.getPlayerContext().playerController();
            controller.windowClick(menu.containerId, sourceSlot, 0, ContainerInput.PICKUP, player);
            for (int gridSlot = 1; gridSlot <= 4; gridSlot++) {
                controller.windowClick(menu.containerId, gridSlot, 1, ContainerInput.PICKUP, player);
            }
            controller.windowClick(menu.containerId, sourceSlot, 0, ContainerInput.PICKUP, player);

            pendingOutput = output;
            pendingRecipe = null;
            pendingContainerId = menu.containerId;
            inventoryCountBeforeCraft = player.getInventory().countItem(output);
            resultClickSent = false;
            pendingManualCraft = true;
            waitTicks = 10;
            return Result.REQUESTED;
        }

        var connection = baritone.getPlayerContext().minecraft().getConnection();
        if (connection == null) {
            return Result.NOT_READY;
        }
        pendingOutput = output;
        pendingRecipe = recipe.get();
        pendingManualCraft = false;
        pendingContainerId = menu.containerId;
        inventoryCountBeforeCraft = player.getInventory().countItem(output);
        resultClickSent = false;
        waitTicks = 10;
        connection.send(new ServerboundPlaceRecipePacket(menu.containerId, pendingRecipe, craftAll));
        return Result.REQUESTED;
    }

    private int findPlankStack(AbstractContainerMenu menu) {
        for (int slot = 9; slot < menu.slots.size(); slot++) {
            var stack = menu.slots.get(slot).getItem();
            if (!stack.isEmpty() && stack.is(ItemTags.PLANKS) && stack.getCount() >= 4) {
                return slot;
            }
        }
        return -1;
    }

    private boolean isEquipped(Player player, Item output) {
        return player.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.HEAD).is(output)
                || player.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.CHEST).is(output)
                || player.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.LEGS).is(output)
                || player.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.FEET).is(output);
    }

    String debugState(Player player) {
        if (player == null) {
            return "craftingPlayer=missing";
        }
        AbstractContainerMenu menu = player.containerMenu;
        StringBuilder state = new StringBuilder()
                .append("craftMenu=").append(menu.getClass().getSimpleName())
                .append("#").append(menu.containerId)
                .append(", cursor=").append(menu.getCarried().isEmpty() ? "empty" : menu.getCarried())
                .append(", pending=").append(pendingOutput == null ? "none" : pendingOutput)
                .append(", pendingMenu=").append(pendingContainerId)
                .append(", wait=").append(waitTicks)
                .append(", clickSent=").append(resultClickSent);
        if (!menu.slots.isEmpty()) {
            var result = menu.slots.get(0).getItem();
            state.append(", result=").append(result.isEmpty() ? "empty" : result);
        }
        state.append(", grid=[");
        int gridEnd = Math.min(menu.slots.size(), 5);
        for (int i = 1; i < gridEnd; i++) {
            if (i > 1) state.append("; ");
            var stack = menu.slots.get(i).getItem();
            state.append(i).append(":").append(stack.isEmpty() ? "empty" : stack);
        }
        return state.append("]").toString();
    }

    void reset() {
        clearPending();
    }

    private void clearPending() {
        pendingOutput = null;
        pendingRecipe = null;
        pendingContainerId = -1;
        waitTicks = 0;
        inventoryCountBeforeCraft = 0;
        resultClickSent = false;
        pendingManualCraft = false;
    }
}
