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
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

/**
 * Player-assisted, server-synchronized smelting through the normal furnace menu.
 * It only shift-clicks known inventory stacks into their vanilla furnace slots
 * and collects the server-produced result; it never fabricates smelting output.
 */
final class SurvivalSmelting {

    enum Result {
        NOT_READY,
        INSERTED,
        WAITING,
        COLLECTED,
        COMPLETE
    }

    private final IBaritone baritone;
    private Item pendingItem;
    private int pendingInventoryCount;
    private int pendingTicks;
    private boolean pendingCollect;

    SurvivalSmelting(IBaritone baritone) {
        this.baritone = baritone;
    }

    Result tick(Item input, Item[] fuels, Item output, int target) {
        Player player = baritone.getPlayerContext().player();
        if (player == null || !(player.containerMenu instanceof AbstractFurnaceMenu menu)) {
            return Result.NOT_READY;
        }
        if (!menu.getCarried().isEmpty()) {
            return Result.NOT_READY;
        }

        // Container clicks are asynchronous. Wait for the server to confirm
        // each transfer before sending another click, avoiding repeated
        // shift-click packets while the furnace menu is still synchronizing.
        if (pendingItem != null) {
            int current = player.getInventory().countItem(pendingItem);
            boolean confirmed = pendingCollect
                    ? current > pendingInventoryCount
                    : current < pendingInventoryCount;
            if (confirmed || pendingTicks-- <= 0) {
                clearPending();
            }
            return Result.WAITING;
        }

        var resultSlot = menu.getResultSlot();
        if (resultSlot.hasItem() && resultSlot.getItem().is(output)) {
            int resultIndex = menu.slots.indexOf(resultSlot);
            if (resultIndex < 0) return Result.NOT_READY;
            beginClick(output, player, true);
            click(menu, resultIndex, player);
            return Result.COLLECTED;
        }

        if (player.getInventory().countItem(input) > 0) {
            int slot = findPlayerInventorySlot(menu, input);
            if (slot >= 0) {
                beginClick(input, player, false);
                click(menu, slot, player);
                return Result.INSERTED;
            }
        }

        for (Item fuel : fuels) {
            if (fuel == null || player.getInventory().countItem(fuel) == 0) {
                continue;
            }
            int slot = findPlayerInventorySlot(menu, fuel);
            if (slot >= 0) {
                beginClick(fuel, player, false);
                click(menu, slot, player);
                return Result.INSERTED;
            }
        }

        if (player.getInventory().countItem(input) == 0
                && !menu.slots.get(AbstractFurnaceMenu.INGREDIENT_SLOT).hasItem()
                && !resultSlot.hasItem()
                && player.getInventory().countItem(output) >= target) {
            return Result.COMPLETE;
        }
        return Result.WAITING;
    }

    void reset() {
        clearPending();
    }

    private void beginClick(Item item, Player player, boolean collect) {
        pendingItem = item;
        pendingInventoryCount = player.getInventory().countItem(item);
        pendingTicks = 20;
        pendingCollect = collect;
    }

    private void clearPending() {
        pendingItem = null;
        pendingInventoryCount = 0;
        pendingTicks = 0;
        pendingCollect = false;
    }

    private int findPlayerInventorySlot(AbstractContainerMenu menu, Item item) {
        // Furnace slots occupy the first three positions; the remaining slots
        // belong to the player's inventory and hotbar.
        for (int i = 3; i < menu.slots.size(); i++) {
            var stack = menu.slots.get(i).getItem();
            if (!stack.isEmpty() && stack.is(item)) {
                return i;
            }
        }
        return -1;
    }

    private void click(AbstractContainerMenu menu, int slot, Player player) {
        baritone.getPlayerContext().playerController().windowClick(
                menu.containerId, slot, 0, ContainerInput.QUICK_MOVE, player);
    }
}
