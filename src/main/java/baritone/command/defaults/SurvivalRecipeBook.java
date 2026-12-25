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

import baritone.api.event.events.PacketEvent;
import baritone.api.event.events.WorldEvent;
import baritone.api.event.listener.AbstractGameEventListener;
import net.minecraft.network.protocol.game.ClientboundRecipeBookAddPacket;
import net.minecraft.network.protocol.game.ClientboundRecipeBookRemovePacket;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry;
import net.minecraft.world.item.crafting.display.RecipeDisplayId;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.level.Level;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Tracks only recipe displays that the connected server has actually unlocked.
 *
 * Minecraft 26.3 identifies recipe-book entries with session-scoped display ids;
 * these are deliberately not persisted across world changes.
 */
final class SurvivalRecipeBook implements AbstractGameEventListener {

    private final Map<Integer, RecipeDisplayEntry> unlocked = new LinkedHashMap<>();

    SurvivalRecipeBook(baritone.api.IBaritone baritone) {
        baritone.getGameEventHandler().registerEventListener(this);
    }

    @Override
    public void onReceivePacket(PacketEvent event) {
        if (event.getPacket() instanceof ClientboundRecipeBookAddPacket add) {
            if (add.replace()) {
                unlocked.clear();
            }
            for (ClientboundRecipeBookAddPacket.Entry entry : add.entries()) {
                RecipeDisplayEntry display = entry.contents();
                unlocked.put(display.id().index(), display);
            }
        } else if (event.getPacket() instanceof ClientboundRecipeBookRemovePacket remove) {
            for (RecipeDisplayId id : remove.recipes()) {
                unlocked.remove(id.index());
            }
        }
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        // Recipe display ids are scoped to the current connection/world session.
        // Clear on both unload and load so entries from a previous server can
        // never be mistaken for recipes unlocked in the newly joined world.
        unlocked.clear();
    }

    boolean isUnlocked(Item result, Level level) {
        return findUnlocked(result, level).isPresent();
    }

    Optional<RecipeDisplayId> findUnlocked(Item result, Level level) {
        if (result == null || level == null) {
            return Optional.empty();
        }

        var context = SlotDisplayContext.fromLevel(level);
        for (RecipeDisplayEntry entry : unlocked.values()) {
            Collection<ItemStack> results = entry.resultItems(context);
            for (ItemStack stack : results) {
                if (!stack.isEmpty() && stack.is(result)) {
                    return Optional.of(entry.id());
                }
            }
        }
        return Optional.empty();
    }

    int unlockedCount() {
        return unlocked.size();
    }

    void clear() {
        unlocked.clear();
    }
}
