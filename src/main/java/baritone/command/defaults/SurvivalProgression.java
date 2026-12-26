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
import baritone.api.event.events.TickEvent;
import baritone.api.event.events.WorldEvent;
import baritone.api.event.listener.AbstractGameEventListener;
import baritone.api.event.events.type.EventState;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.GameType;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.Locale;

/**
 * Tick-driven survival progression controller.
 *
 * Resource gathering is delegated to Baritone's normal mining process. Crafting
 * uses only server-confirmed recipe-book entries and normal container interactions.
 * Workstation placement is player-aimed, and the player opens the workstation.
 */
final class SurvivalProgression implements AbstractGameEventListener {

    enum Tier {
        WOOD, STONE, IRON, DIAMOND, GOLD, ANCIENT_DEBRIS
    }

    private final IBaritone baritone;
    private final SurvivalRecipeBook recipeBook;
    private final SurvivalCrafting crafting;
    private final SurvivalSmelting smelting;
    private Tier tier;
    private boolean mining;
    private boolean userPaused;
    private boolean completed;
    private String status = "Idle";
    private int tickEventsReceived;
    private String lastTickEvent = "No tick events received";
    private int retryDelay;
    private int failedAttempts;
    private int previousItemCount = -1;
    private boolean previousGatheringCoal;
    private boolean woodPlanksDone;
    private boolean woodTableDone;
    private boolean woodSticksDone;
    private boolean woodTablePlacementRequested;
    private boolean ironFurnaceCrafted;
    private boolean ironFurnacePlacementRequested;
    private boolean ironSmeltingDone;
    private BlockPos pendingWorkstationPos;
    private net.minecraft.world.level.block.Block pendingWorkstationBlock;
    private int pendingWorkstationTicks;

    SurvivalProgression(IBaritone baritone) {
        this.baritone = baritone;
        this.recipeBook = new SurvivalRecipeBook(baritone);
        this.crafting = new SurvivalCrafting(baritone);
        this.smelting = new SurvivalSmelting(baritone);
        baritone.getGameEventHandler().registerEventListener(this);
    }

    void start(Tier nextTier) {
        stopInternal();
        tier = nextTier;
        completed = false;
        mining = false;
        status = "Preparing " + nextTier.name().toLowerCase(Locale.ROOT) + " resources";
        tickEventsReceived = 0;
        lastTickEvent = "Waiting for first IN/POST tick";
        retryDelay = 0;
        failedAttempts = 0;
        previousItemCount = -1;
        previousGatheringCoal = false;
        crafting.reset();
        smelting.reset();
        woodPlanksDone = false;
        woodTableDone = false;
        woodSticksDone = false;
        woodTablePlacementRequested = false;
        ironFurnaceCrafted = false;
        ironFurnacePlacementRequested = false;
        ironSmeltingDone = false;
        pendingWorkstationPos = null;
        pendingWorkstationBlock = null;
        pendingWorkstationTicks = 0;
    }

    void stop() {
        stopInternal();
    }

    private void stopInternal() {
        // Discard pending server-confirmation state when the user stops or
        // switches tiers; late inventory updates must not complete an old task.
        crafting.reset();
        smelting.reset();
        if (mining) {
            baritone.getMineProcess().cancel();
        }
        mining = false;
        tier = null;
        userPaused = false;
        completed = false;
        status = "Stopped";
    }

    boolean pause() {
        if (tier == null || userPaused || completed) {
            return false;
        }
        if (mining) {
            baritone.getMineProcess().cancel();
            mining = false;
        }
        // Keep any in-flight server transfer pending so resume waits for its
        // inventory confirmation instead of sending a duplicate click.
        userPaused = true;
        status = "Paused by user";
        return true;
    }

    boolean resume() {
        // Explicit pauses and recoverable safety pauses can both be resumed.
        // A safety condition that is still present will pause the controller
        // again on its next tick.
        if (tier == null || completed || (!userPaused && !status.startsWith("Paused:"))) {
            return false;
        }
        userPaused = false;
        retryDelay = 0;
        failedAttempts = 0;
        previousItemCount = -1;
        status = "Resuming " + tier.name().toLowerCase(Locale.ROOT);
        return true;
    }

    String status() {
        if (tier == null) {
            return status;
        }
        var player = baritone.getPlayerContext().player();
        String playerState = player == null ? "player=missing"
                : "gameMode=" + baritone.getPlayerContext().playerController().getGameType()
                + ", health=" + player.getHealth()
                + ", food=" + player.getFoodData().getFoodLevel()
                + ", menu=" + player.containerMenu.getClass().getSimpleName();
        return tier.name() + " | stage=" + status
                + " | ticksReceived=" + tickEventsReceived
                + " | lastTick=" + lastTickEvent
                + " | miningFlag=" + mining
                + " | mineProcessActive=" + baritone.getMineProcess().isActive()
                + " | " + playerState
                + " | serverUnlockedRecipes=" + recipeBook.unlockedCount()
                + " | " + crafting.debugState(player);
    }

    @Override
    public void onPlayerDeath() {
        if (tier == null || completed) {
            return;
        }
        // Death can invalidate the current path and any open container.
        // Stop only the mining task owned by this progression session.
        if (mining) {
            baritone.getMineProcess().cancel();
            mining = false;
        }
        crafting.reset();
        smelting.reset();
        pendingWorkstationPos = null;
        pendingWorkstationBlock = null;
        pendingWorkstationTicks = 0;
        woodTablePlacementRequested = false;
        ironFurnacePlacementRequested = false;
        pauseForSafety("Paused: player died; respawn and use #survival resume");
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        // World events are dispatched in both PRE and POST states. Handle
        // only the completed unload notification so a single disconnect
        // cannot reset pending interactions twice.
        if (event.getState() != EventState.POST || event.getWorld() != null || tier == null || completed) {
            return;
        }
        // A disconnect or dimension/server transition invalidates open menu
        // ids and any in-flight container transfer. Pause rather than trying
        // to continue a stale furnace/crafting interaction in the new world.
        if (mining) {
            baritone.getMineProcess().cancel();
            mining = false;
        }
        crafting.reset();
        smelting.reset();
        pendingWorkstationPos = null;
        pendingWorkstationBlock = null;
        pendingWorkstationTicks = 0;
        woodTablePlacementRequested = false;
        ironFurnacePlacementRequested = false;
        pauseForSafety("Paused: world changed; verify your inventory, then use #survival resume");
    }

    @Override
    public void onTick(TickEvent event) {
        if (tier != null) {
            tickEventsReceived++;
            lastTickEvent = event.getType() + "/" + event.getState() + "#" + event.getCount();
        }
        if (event.getType() != TickEvent.Type.IN || event.getState() != EventState.PRE || tier == null || userPaused || completed || status.startsWith("Paused:")) {
            return;
        }
        var player = baritone.getPlayerContext().player();
        var world = baritone.getPlayerContext().world();
        if (player == null || world == null) {
            pauseForSafety("Waiting for a loaded world");
            return;
        }
        verifyWorkstationPlacement(world);
        GameType gameType = baritone.getPlayerContext().playerController().getGameType();
        if (gameType != GameType.SURVIVAL) {
            pauseForSafety("Only runs in Survival mode");
            return;
        }
        if (!player.isAlive() || player.getHealth() < 8.0F || player.getFoodData().getFoodLevel() < 8) {
            pauseForSafety("Paused: health or hunger is too low");
            return;
        }
        // Ordinary falls are part of navigation (steps, ledges, caves).
        // Do not pause progression merely because the player is briefly airborne.

        if (nearbyHazard(player, world)) {
            pauseForSafety("Paused: lava or fire detected nearby");
            return;
        }

        boolean nearbyHostile = baritone.getPlayerContext().entitiesStream()
                .filter(entity -> entity instanceof net.minecraft.world.entity.monster.Monster)
                .anyMatch(entity -> entity.isAlive() && entity.distanceToSqr(player) < 64.0D);
        if (nearbyHostile) {
            pauseForSafety("Paused: hostile mob nearby");
            return;
        }

        // Furnace interaction is isolated to the Iron tier and happens only
        // after the common survival and nearby-hostile safety checks above.
        if (tier == Tier.IRON && player.containerMenu instanceof net.minecraft.world.inventory.AbstractFurnaceMenu) {
            // Opening a furnace is an explicit player action; reuse it even if it
            // was placed before this progression session.
            ironFurnaceCrafted = true;
            runIronSmelting(player);
            return;
        }
        // Basic recipes can be placed in the player's 2x2 inventory grid.
        // The 3x3 tool/armour recipes below still require a CraftingMenu.
        if (!(player.containerMenu instanceof net.minecraft.world.inventory.InventoryMenu)
                && !(player.containerMenu instanceof net.minecraft.world.inventory.CraftingMenu)) {
            pauseForSafety("Paused: close the current container");
            return;
        }

        // Recipe placement moves ingredients out of the main inventory and into
        // the crafting grid. Finish that in-flight transaction before counting
        // gathered resources, or the controller may mistake the grid ingredients
        // for missing resources and resume mining while the output is waiting.
        if (crafting.hasPending()) {
            SurvivalCrafting.Result craftResult = crafting.advancePending(recipeBook);
            if (craftResult != SurvivalCrafting.Result.NOT_READY) {
                status = craftingStatus("Finishing pending craft", craftResult);
                return;
            }
        }

        int requiredIron = tier == Tier.IRON ? requiredEquipmentMaterials(player, Tier.IRON) : 0;
        // Every missing iron ingot must be smelted from raw iron, whether
        // that raw iron is already carried or still needs to be mined.
        // Existing ingots are already smelted and therefore need no fuel.
        int rawIronStillRequired = Math.max(0,
                requiredIron - player.getInventory().countItem(Items.IRON_INGOT));
        // The furnace transfer shift-clicks the whole raw-iron stack. If
        // the player already carries more raw iron than the remaining ingot
        // deficit, fuel must still cover that entire stack; otherwise the
        // furnace can be left with unprocessed input and no coal.
        int rawIronToSmelt = Math.max(rawIronStillRequired,
                player.getInventory().countItem(Items.RAW_IRON));
        int coalTarget = tier == Tier.IRON ? (rawIronToSmelt + 7) / 8 : 0;
        // Coal and charcoal both smelt eight items per fuel item. Count either
        // as usable furnace fuel so existing charcoal does not trigger needless
        // coal mining or leave the furnace waiting despite available fuel.
        int availableFuel = count(player.getInventory(), Items.COAL, Items.CHARCOAL);
        boolean gatheringCoal = tier == Tier.IRON && availableFuel < coalTarget;
        if (gatheringCoal != previousGatheringCoal) {
            if (mining) {
                baritone.getMineProcess().cancel();
                mining = false;
            }
            previousGatheringCoal = gatheringCoal;
            retryDelay = 0;
            failedAttempts = 0;
            previousItemCount = -1;
        }
        int count = gatheringCoal ? availableFuel : countTargetItems(player.getInventory());
        int target = gatheringCoal ? coalTarget : targetCount(player);
        Item requiredPickaxe = requiredPickaxe();
        // A prerequisite tool is needed only if this tier still has resources
        // to mine. If the inventory already meets the material target, allow
        // crafting to proceed without requiring an unused pickaxe.
        if (tier == Tier.ANCIENT_DEBRIS
                && player.level().dimension() != net.minecraft.world.level.Level.NETHER) {
            status = "Enter the Nether to gather ancient debris. A usable diamond pickaxe is required.";
            return;
        }
        if (count < target && requiredPickaxe != null && !hasUsableTool(player, requiredPickaxe)) {
            pauseForSafety("Paused: obtain or repair " + new net.minecraft.world.item.ItemStack(requiredPickaxe).getHoverName().getString()
                    + " before mining this tier");
            return;
        }
        if (count != previousItemCount) {
            previousItemCount = count;
            failedAttempts = 0;
        }
        Item selectedWoodPlanks = tier == Tier.WOOD ? woodPlankOutput(player.getInventory()) : null;
        Item selectedWoodLog = selectedWoodPlanks == null ? null : logForPlanks(selectedWoodPlanks);
        boolean canCraftStarterPlanks = selectedWoodPlanks != null
                && selectedWoodLog != null
                && player.getInventory().countItem(selectedWoodLog) > 0
                && recipeBook.isUnlocked(selectedWoodPlanks, player.level());
        boolean canCraftStarterTable = selectedWoodPlanks != null
                && player.getInventory().countItem(selectedWoodPlanks) >= 4;
        // Do not stop mining merely because the first log entered inventory.
        // Only hand control to crafting when the server has actually unlocked
        // the recipe needed for the next step; otherwise keep gathering.
        boolean readyToCraftWoodTable = tier == Tier.WOOD
                && player.getInventory().countItem(Items.CRAFTING_TABLE) == 0
                && (canCraftStarterPlanks || canCraftStarterTable);
        if (count >= target || readyToCraftWoodTable) {
            if (mining) {
                baritone.getMineProcess().cancel();
                mining = false;
            }
            if (tier == Tier.WOOD) {
                runWoodCrafting(player);
            } else if (tier == Tier.STONE) {
                runStoneCrafting(player);
            } else if (tier == Tier.IRON) {
                runIronCrafting(player);
            } else if (tier == Tier.DIAMOND) {
                runDiamondCrafting(player);
            } else {
                complete(tier == Tier.GOLD
                        ? "Gold tier complete: gold resources gathered."
                        : "Ancient Debris tier complete: four ancient debris gathered.");
            }
            return;
        }

        Item expectedDrop = gatheringCoal
                ? Items.COAL
                : switch (tier) {
                    case WOOD -> {
                        Item planks = woodPlankOutput(player.getInventory());
                        // With an empty inventory, no wood type has been selected yet.
                        // Use oak only as the inventory-space probe; targetBlocks()
                        // still searches all supported log types until the first is found.
                        yield planks == null ? Items.OAK_LOG : logForPlanks(planks);
                    }
                    case STONE -> Items.COBBLESTONE;
                    case IRON -> Items.RAW_IRON;
                    case DIAMOND -> Items.DIAMOND;
                    case GOLD -> Items.RAW_GOLD;
                    case ANCIENT_DEBRIS -> Items.ANCIENT_DEBRIS;
                };
        if (expectedDrop == null || !hasInventorySpaceFor(player, expectedDrop)) {
            pauseForSafety("Paused: inventory has no room for " +
                    (expectedDrop == null ? "gathered resources" : new net.minecraft.world.item.ItemStack(expectedDrop).getHoverName().getString()));
            return;
        }

        if (mining && baritone.getMineProcess().isActive()) {
            status = (gatheringCoal ? "Gathering coal " : "Gathering resources ") + count + "/" + target;
            return;
        }
        if (mining) {
            // Our own mining process ended; retain the retry cooldown but do
            // not mistake a separate Baritone process for ours.
            mining = false;
        }
        if (baritone.getMineProcess().isActive()) {
            pauseForSafety("Paused: another Baritone mining task is active; stop it before progression resumes");
            return;
        }
        if (retryDelay > 0) {
            retryDelay--;
            return;
        }
        if (failedAttempts >= 3) {
            pauseForSafety("Paused: mining could not find a reachable target after 3 attempts");
            return;
        }

        String[] blocks = targetBlocks(gatheringCoal, player.getInventory());
        if (blocks.length == 0) {
            pauseForSafety("No safe gathering targets configured");
            return;
        }
        baritone.getMineProcess().mineByName(blocks);
        if (!baritone.getMineProcess().isActive()) {
            // MineProcess can reject a request immediately when block breaking
            // is disabled or every requested target is filtered out. Do not
            // pretend automation started; expose the reason in #survival status.
            pauseForSafety("Paused: Baritone rejected the mining request. Check allowBreak and the target block settings.");
            return;
        }
        mining = true;
        retryDelay = 100;
        failedAttempts++;
        status = (gatheringCoal ? "Gathering coal " : "Gathering resources ") + count + "/" + target;
    }

    private boolean nearbyHazard(net.minecraft.world.entity.player.Player player, net.minecraft.world.level.Level world) {
        BlockPos origin = player.blockPosition();
        // A small local scan is deliberately preferred over expensive path or
        // chunk-wide inspection; it runs once per client tick while active.
        for (int x = -2; x <= 2; x++) {
            for (int y = -1; y <= 2; y++) {
                for (int z = -2; z <= 2; z++) {
                    var state = world.getBlockState(origin.offset(x, y, z));
                    if (state.is(Blocks.LAVA) || state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void complete(String message) {
        if (mining) {
            baritone.getMineProcess().cancel();
            mining = false;
        }
        completed = true;
        userPaused = false;
        status = "Completed: " + message;
    }

    private void pauseForSafety(String reason) {
        if (mining) {
            baritone.getMineProcess().cancel();
            mining = false;
        }
        retryDelay = 0;
        // A safety pause must actually stop the tick controller. Prefixing
        // every reason also makes it resumable through #survival resume.
        status = reason.startsWith("Paused:") ? reason : "Paused: " + reason;
    }



    private void runWoodCrafting(net.minecraft.world.entity.player.Player player) {
        // Craft the starter workstation as soon as four matching planks are
        // available. Do not make table creation wait for the later tool and
        // reserve materials: that unnecessarily delays the first crafting
        // table and can leave the progression parked at (for example) 19/20.
        if (!woodTableDone) {
            if (player.getInventory().countItem(Items.CRAFTING_TABLE) > 0) {
                woodTableDone = true;
            } else {
                Item planks = woodPlankOutput(player.getInventory());
                if (planks == null) {
                    status = "Gathering wood for the crafting table";
                    return;
                }
                if (player.getInventory().countItem(planks) < 4) {
                    Item log = logForPlanks(planks);
                    if (log != null && player.getInventory().countItem(log) > 0
                            && recipeBook.isUnlocked(planks, player.level())) {
                        SurvivalCrafting.Result result = crafting.craftMax(planks, recipeBook);
                        status = craftingStatus("Crafting planks for the crafting table", result);
                    } else if (!recipeBook.isUnlocked(planks, player.level())) {
                        status = "Waiting for the server to unlock the matching planks recipe";
                    } else {
                        status = "Gather at least four matching planks to craft a crafting table";
                    }
                    return;
                }
                // The crafting-table recipe may not be present in the server's
                // recipe-book packet yet. SurvivalCrafting falls back to placing
                // four planks in the inventory 2x2 grid using normal clicks.
                SurvivalCrafting.Result result = crafting.craftOnce(Items.CRAFTING_TABLE, recipeBook);
                if (result == SurvivalCrafting.Result.CRAFTED) {
                    woodTableDone = true;
                    status = "Crafting table crafted";
                } else {
                    status = craftingStatus("Crafting a crafting table", result);
                }
                return;
            }
        }

        if (!woodPlanksDone) {
            int neededPlanks = requiredWoodPlanks(player);
            Item planks = woodPlankOutput(player.getInventory());
            if (neededPlanks == 0 || (planks != null && player.getInventory().countItem(planks) >= neededPlanks)) {
                woodPlanksDone = true;
            } else {
                if (planks == null) {
                    status = "Wood gathered, but no supported log or plank type is available for recipe-book crafting";
                    return;
                }
                if (player.getInventory().countItem(logForPlanks(planks)) > 0) {
                    if (!recipeBook.isUnlocked(planks, player.level())) {
                        status = "Waiting for the server to unlock the matching planks recipe";
                        return;
                    }
                    SurvivalCrafting.Result result = crafting.craftMax(planks, recipeBook);
                    if (result == SurvivalCrafting.Result.CRAFTED) {
                        woodPlanksDone = true;
                        status = "Planks crafted";
                    } else {
                        status = craftingStatus("Crafting planks", result);
                    }
                    return;
                }
                status = "Not enough matching planks. Gather more logs of the same wood type.";
                return;
            }
        }

        if (!woodSticksDone) {
            if (player.getInventory().countItem(Items.STICK) >= 8) {
                woodSticksDone = true;
            } else {
                if (!recipeBook.isUnlocked(Items.STICK, player.level())) {
                    status = "Crafting table crafted; waiting for the server to unlock the sticks recipe";
                    return;
                }
                SurvivalCrafting.Result result = crafting.craftOnce(Items.STICK, recipeBook);
                if (result == SurvivalCrafting.Result.CRAFTED) {
                    status = "Crafted a batch of sticks; preparing the next batch if needed";
                } else {
                    status = craftingStatus("Crafting sticks", result);
                }
                return;
            }
        }

        if (!(player.containerMenu instanceof net.minecraft.world.inventory.CraftingMenu)) {
            if (woodTablePlacementRequested) {
                status = "Crafting table placed. Open it to continue crafting wooden tools.";
            } else if (tryPlaceHeldBlock(Items.CRAFTING_TABLE)) {
                woodTablePlacementRequested = true;
                status = "Placed crafting table. Open it to continue crafting wooden tools.";
            } else {
                status = "Wood materials ready. Hold the crafting table and look at a suitable block to place it, then open it.";
            }
            return;
        }

        if (!craftToolIfMissing(player, Items.WOODEN_PICKAXE)) return;
        if (!craftToolIfMissing(player, Items.WOODEN_AXE)) return;
        if (!craftToolIfMissing(player, Items.WOODEN_SHOVEL)) return;
        if (!craftToolIfMissing(player, Items.WOODEN_SWORD)) return;

        complete("Wood tier complete: planks, crafting table, sticks, and all four wooden tools.");
    }

    private void runStoneCrafting(net.minecraft.world.entity.player.Player player) {
        int sticksNeeded = requiredToolSticks(player, Tier.STONE);
        if (!ensureToolSticks(player, sticksNeeded)) {
            return;
        }
        if (!(player.containerMenu instanceof net.minecraft.world.inventory.CraftingMenu)) {
            // Stone progression may be started independently of Wood, or the
            // crafting table may have been consumed/moved since the previous
            // tier. Reuse the same deliberate, player-aimed placement flow as
            // Wood instead of stopping at a message that never attempts it.
            if (player.getInventory().countItem(Items.CRAFTING_TABLE) > 0) {
                if (woodTablePlacementRequested) {
                    status = "Crafting table placed. Open it to craft the stone tools.";
                } else if (tryPlaceHeldBlock(Items.CRAFTING_TABLE)) {
                    woodTablePlacementRequested = true;
                    status = "Placed crafting table. Open it to craft the stone tools.";
                } else {
                    status = "Stone materials and sticks ready. Hold the crafting table and aim at a suitable block to place it, then open it.";
                }
            } else {
                status = "Stone materials and sticks ready, but no crafting table is available. Run Wood progression first or bring a crafting table, then place and open it.";
            }
            return;
        }

        if (!craftToolIfMissing(player, Items.STONE_PICKAXE)) return;
        if (!craftToolIfMissing(player, Items.STONE_AXE)) return;
        if (!craftToolIfMissing(player, Items.STONE_SHOVEL)) return;
        if (!craftToolIfMissing(player, Items.STONE_SWORD)) return;

        complete("Stone tier complete: cobblestone gathered and all four stone tools crafted.");
    }

    private void runIronCrafting(net.minecraft.world.entity.player.Player player) {
        if (!ironFurnaceCrafted && player.getInventory().countItem(Items.FURNACE) > 0) {
            ironFurnaceCrafted = true;
        }
        int requiredIngots = requiredEquipmentMaterials(player, Tier.IRON);
        if (player.getInventory().countItem(Items.IRON_INGOT) < requiredIngots) {
            if (!ironFurnaceCrafted) {
                if (player.getInventory().countItem(Items.COBBLESTONE) < 8) {
                    status = "Iron gathered. Complete Stone tier first to obtain 8 cobblestone for a furnace.";
                    return;
                }
                if (!(player.containerMenu instanceof net.minecraft.world.inventory.CraftingMenu)) {
                    status = "Iron gathered. Open a crafting table to make a furnace.";
                    return;
                }
                if (!recipeBook.isUnlocked(Items.FURNACE, player.level())) {
                    status = "Waiting for the server to unlock the furnace recipe";
                    return;
                }
                SurvivalCrafting.Result result = crafting.craftOnce(Items.FURNACE, recipeBook);
                if (result == SurvivalCrafting.Result.CRAFTED) {
                    ironFurnaceCrafted = true;
                    ironFurnacePlacementRequested = tryPlaceHeldBlock(Items.FURNACE);
                    status = ironFurnacePlacementRequested
                        ? "Placed furnace. Open it to smelt the raw iron."
                        : "Furnace crafted. Hold it and look at a suitable block to place it, then open it.";
                } else {
                    status = craftingStatus("Crafting furnace", result);
                }
                return;
            }
            if (!ironSmeltingDone) {
                if (player.getInventory().countItem(Items.RAW_IRON) > 0) {
                    if (ironFurnacePlacementRequested) {
                        status = "Furnace placed. Open it; smelting will run while its screen is open.";
                    } else if (tryPlaceHeldBlock(Items.FURNACE)) {
                        ironFurnacePlacementRequested = true;
                        status = "Placed furnace. Open it; smelting will run while its screen is open.";
                    } else {
                        status = "Furnace ready. Hold it and look at a suitable block to place it, then open it.";
                    }
                } else {
                    status = "Waiting for the furnace to finish smelting. Open the furnace to collect the ingots.";
                }
                return;
            }
            status = "Smelting stage ended before " + requiredIngots + " iron ingots were collected. Check the furnace and remaining raw iron.";
            return;
        }

        if (!ironSmeltingDone) {
            ironSmeltingDone = true;
        }
        int sticksNeeded = requiredToolSticks(player, Tier.IRON);
        if (!ensureToolSticks(player, sticksNeeded)) {
            return;
        }
        if (!(player.containerMenu instanceof net.minecraft.world.inventory.CraftingMenu)) {
            // Match Stone-tier workstation handling: when the player has a
            // crafting table, attempt placement only while deliberately
            // holding it and aiming at a suitable block. The player still
            // chooses the placement location and opens the table.
            if (player.getInventory().countItem(Items.CRAFTING_TABLE) > 0) {
                if (woodTablePlacementRequested) {
                    status = requiredIngots + " iron ingots ready. Open the placed crafting table to make the missing iron equipment.";
                } else if (tryPlaceHeldBlock(Items.CRAFTING_TABLE)) {
                    woodTablePlacementRequested = true;
                    status = "Placed crafting table. Open it to craft the missing iron tools and armour.";
                } else {
                    status = requiredIngots + " iron ingots ready. Hold the crafting table and aim at a suitable block to place it, then open it to craft the missing iron tools and armour.";
                }
            } else {
                status = requiredIngots + " iron ingots ready, but no crafting table is available. Bring one, place it, and open it to craft the missing iron tools and armour.";
            }
            return;
        }

        if (!craftToolIfMissing(player, Items.IRON_PICKAXE)) return;
        if (!craftToolIfMissing(player, Items.IRON_AXE)) return;
        if (!craftToolIfMissing(player, Items.IRON_SHOVEL)) return;
        if (!craftToolIfMissing(player, Items.IRON_SWORD)) return;
        if (!craftToolIfMissing(player, Items.IRON_HELMET)) return;
        if (!craftToolIfMissing(player, Items.IRON_CHESTPLATE)) return;
        if (!craftToolIfMissing(player, Items.IRON_LEGGINGS)) return;
        if (!craftToolIfMissing(player, Items.IRON_BOOTS)) return;

        complete("Iron tier complete: full iron tools and armour crafted.");
    }

    private void runDiamondCrafting(net.minecraft.world.entity.player.Player player) {
        int sticksNeeded = requiredToolSticks(player, Tier.DIAMOND);
        if (!ensureToolSticks(player, sticksNeeded)) {
            return;
        }
        if (!(player.containerMenu instanceof net.minecraft.world.inventory.CraftingMenu)) {
            status = requiredEquipmentMaterials(player, Tier.DIAMOND) + " diamonds ready. Open a crafting table to make the missing diamond equipment.";
            return;
        }

        if (!craftToolIfMissing(player, Items.DIAMOND_PICKAXE)) return;
        if (!craftToolIfMissing(player, Items.DIAMOND_AXE)) return;
        if (!craftToolIfMissing(player, Items.DIAMOND_SHOVEL)) return;
        if (!craftToolIfMissing(player, Items.DIAMOND_SWORD)) return;
        if (!craftToolIfMissing(player, Items.DIAMOND_HELMET)) return;
        if (!craftToolIfMissing(player, Items.DIAMOND_CHESTPLATE)) return;
        if (!craftToolIfMissing(player, Items.DIAMOND_LEGGINGS)) return;
        if (!craftToolIfMissing(player, Items.DIAMOND_BOOTS)) return;

        complete("Diamond tier complete: full diamond tools and armour crafted.");
    }

    private void runIronSmelting(net.minecraft.world.entity.player.Player player) {
        if (!ironFurnaceCrafted) {
            status = "Open a furnace only after crafting one in the Iron tier.";
            return;
        }
        int remainingIron = requiredEquipmentMaterials(player, Tier.IRON);
        int carriedIngots = player.getInventory().countItem(Items.IRON_INGOT);
        if (carriedIngots < remainingIron && !hasInventorySpaceFor(player, Items.IRON_INGOT)) {
            pauseForSafety("Paused: make room in your inventory for smelted iron ingots");
            return;
        }
        SurvivalSmelting.Result result = smelting.tick(
                Items.RAW_IRON, new Item[]{Items.COAL, Items.CHARCOAL},
                Items.IRON_INGOT, remainingIron);
        status = switch (result) {
            case NOT_READY -> "Furnace interaction paused: ensure the cursor is empty.";
            case INSERTED -> "Raw iron or coal moved into the furnace; waiting for server updates.";
            case WAITING -> "Smelting iron. Leave the furnace screen open until the required ingots are collected.";
            case COLLECTED -> "Collected smelted iron; continuing until the required ingots are in inventory.";
            case COMPLETE -> {
                ironSmeltingDone = true;
                yield "Iron smelting complete. Close the furnace and open a crafting table for equipment.";
            }
        };
    }

    private boolean hasInventorySpaceFor(net.minecraft.world.entity.player.Player player, Item item) {
        return player.getInventory().getNonEquipmentItems().stream().anyMatch(stack ->
                stack.isEmpty() || (stack.is(item) && stack.getCount() < stack.getMaxStackSize()));
    }

    /**
     * Places a progression workstation only when the player deliberately aims
     * at a block while holding that exact workstation. The player retains
     * control of placement location; no arbitrary block is selected or placed.
     */
    private boolean tryPlaceHeldBlock(Item expectedItem) {
        var ctx = baritone.getPlayerContext();
        var player = ctx.player();
        var hit = ctx.objectMouseOver();
        if (player == null || player.isHandsBusy() || hit == null
                || hit.getType() != HitResult.Type.BLOCK
                || !player.getMainHandItem().is(expectedItem)) {
            return false;
        }
        BlockHitResult blockHit = (BlockHitResult) hit;
        BlockPos placementPos = blockHit.getBlockPos().relative(blockHit.getDirection());
        net.minecraft.world.level.block.Block expectedBlock =
                expectedItem == Items.CRAFTING_TABLE ? Blocks.CRAFTING_TABLE : Blocks.FURNACE;
        InteractionResult result = ctx.playerController().processRightClickBlock(
                player, ctx.world(), InteractionHand.MAIN_HAND, blockHit);
        if (result == InteractionResult.SUCCESS) {
            pendingWorkstationPos = placementPos;
            pendingWorkstationBlock = expectedBlock;
            pendingWorkstationTicks = 0;
            player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
            return true;
        }
        return false;
    }

    /**
     * A client-side SUCCESS only means the interaction was accepted locally.
     * Confirm the actual block state before considering placement complete.
     * If the server never places it, clear the request so the player can retry.
     */
    private void verifyWorkstationPlacement(net.minecraft.world.level.Level world) {
        if (pendingWorkstationPos == null || pendingWorkstationBlock == null) {
            return;
        }
        if (world.getBlockState(pendingWorkstationPos).is(pendingWorkstationBlock)) {
            pendingWorkstationPos = null;
            pendingWorkstationBlock = null;
            pendingWorkstationTicks = 0;
            return;
        }
        if (++pendingWorkstationTicks >= 40) {
            if (pendingWorkstationBlock == Blocks.CRAFTING_TABLE) {
                woodTablePlacementRequested = false;
                status = "Crafting-table placement was not confirmed. Hold the table, aim at a suitable block, and retry.";
            } else if (pendingWorkstationBlock == Blocks.FURNACE) {
                ironFurnacePlacementRequested = false;
                status = "Furnace placement was not confirmed. Hold the furnace, aim at a suitable block, and retry.";
            }
            pendingWorkstationPos = null;
            pendingWorkstationBlock = null;
            pendingWorkstationTicks = 0;
        }
    }

    private boolean craftToolIfMissing(net.minecraft.world.entity.player.Player player, Item output) {
        // Armor equipped in the four armor slots is already owned even though
        // it is not counted by Inventory.countItem(). Avoid crafting a spare
        // piece simply because the required one is currently being worn.
        if (player.getInventory().countItem(output) > 0 || isWearing(player, output)) {
            return true;
        }
        if (!recipeBook.isUnlocked(output, player.level())) {
            status = "Waiting for the server to unlock " + new net.minecraft.world.item.ItemStack(output).getHoverName().getString() + " recipe";
            return false;
        }
        // Each equipment recipe should be crafted exactly once. Craft-all here
        // could spend the remaining ingots/diamonds on duplicate tools before
        // the controller reaches the other missing equipment pieces.
        SurvivalCrafting.Result result = crafting.craftOnce(output, recipeBook);
        status = craftingStatus("Crafting " + new net.minecraft.world.item.ItemStack(output).getHoverName().getString(), result);
        return result == SurvivalCrafting.Result.CRAFTED;
    }

    private boolean isWearing(net.minecraft.world.entity.player.Player player, Item item) {
        for (net.minecraft.world.item.ItemStack stack : java.util.List.of(
                player.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.HEAD),
                player.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.CHEST),
                player.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.LEGS),
                player.getItemBySlot(net.minecraft.world.entity.EquipmentSlot.FEET))) {
            if (stack.is(item)) {
                return true;
            }
        }
        return false;
    }

    private String craftingStatus(String action, SurvivalCrafting.Result result) {
        return switch (result) {
            case NOT_READY -> action + " paused: open/close inventory as needed and ensure the cursor is empty";
            case REQUESTED -> action + " recipe requested from the server";
            case WAITING_FOR_RESULT -> action + " waiting for server container update";
            case CRAFTED -> action + " complete";
        };
    }

    private Item woodPlankOutput(net.minecraft.world.entity.player.Inventory inventory) {
        // Prefer planks already in the inventory so progression can resume
        // from partially gathered materials without requiring another log.
        if (inventory.countItem(Items.OAK_PLANKS) > 0) return Items.OAK_PLANKS;
        if (inventory.countItem(Items.SPRUCE_PLANKS) > 0) return Items.SPRUCE_PLANKS;
        if (inventory.countItem(Items.BIRCH_PLANKS) > 0) return Items.BIRCH_PLANKS;
        if (inventory.countItem(Items.JUNGLE_PLANKS) > 0) return Items.JUNGLE_PLANKS;
        if (inventory.countItem(Items.ACACIA_PLANKS) > 0) return Items.ACACIA_PLANKS;
        if (inventory.countItem(Items.DARK_OAK_PLANKS) > 0) return Items.DARK_OAK_PLANKS;
        if (inventory.countItem(Items.MANGROVE_PLANKS) > 0) return Items.MANGROVE_PLANKS;
        if (inventory.countItem(Items.CHERRY_PLANKS) > 0) return Items.CHERRY_PLANKS;
        if (inventory.countItem(Items.PALE_OAK_PLANKS) > 0) return Items.PALE_OAK_PLANKS;
        if (inventory.countItem(Items.CRIMSON_PLANKS) > 0) return Items.CRIMSON_PLANKS;
        if (inventory.countItem(Items.WARPED_PLANKS) > 0) return Items.WARPED_PLANKS;
        if (inventory.countItem(Items.BAMBOO_PLANKS) > 0) return Items.BAMBOO_PLANKS;
        if (inventory.countItem(Items.OAK_LOG) > 0) return Items.OAK_PLANKS;
        if (inventory.countItem(Items.SPRUCE_LOG) > 0) return Items.SPRUCE_PLANKS;
        if (inventory.countItem(Items.BIRCH_LOG) > 0) return Items.BIRCH_PLANKS;
        if (inventory.countItem(Items.JUNGLE_LOG) > 0) return Items.JUNGLE_PLANKS;
        if (inventory.countItem(Items.ACACIA_LOG) > 0) return Items.ACACIA_PLANKS;
        if (inventory.countItem(Items.DARK_OAK_LOG) > 0) return Items.DARK_OAK_PLANKS;
        if (inventory.countItem(Items.MANGROVE_LOG) > 0) return Items.MANGROVE_PLANKS;
        if (inventory.countItem(Items.CHERRY_LOG) > 0) return Items.CHERRY_PLANKS;
        if (inventory.countItem(Items.PALE_OAK_LOG) > 0) return Items.PALE_OAK_PLANKS;
        if (inventory.countItem(Items.CRIMSON_STEM) > 0) return Items.CRIMSON_PLANKS;
        if (inventory.countItem(Items.WARPED_STEM) > 0) return Items.WARPED_PLANKS;
        if (inventory.countItem(Items.BAMBOO_BLOCK) > 0) return Items.BAMBOO_PLANKS;
        return null;
    }

    private int requiredWoodPlanks(net.minecraft.world.entity.player.Player player) {
        // Keep twelve planks in reserve for the three later tool tiers.
        // Stone, Iron, and Diamond each consume up to eight sticks (four
        // planks) for their four missing tools; without this reserve, Wood
        // could finish with too few planks for later tiers to replenish sticks.
        int futureTierStickReserve = 12;
        return (player.getInventory().countItem(Items.CRAFTING_TABLE) > 0 ? 0 : 4)
                + Math.max(0, (8 - player.getInventory().countItem(Items.STICK) + 3) / 4) * 2
                + requiredWoodToolPlanks(player)
                + futureTierStickReserve;
    }

    private int woodPlankEquivalent(net.minecraft.world.entity.player.Inventory inventory) {
        Item planks = woodPlankOutput(inventory);
        if (planks == null) return 0;
        Item log = logForPlanks(planks);
        int planksPerBlock = planks == Items.BAMBOO_PLANKS ? 2 : 4;
        return inventory.countItem(planks)
                + (log == null ? 0 : inventory.countItem(log) * planksPerBlock);
    }

    private int requiredWoodToolPlanks(net.minecraft.world.entity.player.Player player) {
        int required = 0;
        if (player.getInventory().countItem(Items.WOODEN_PICKAXE) == 0) required += 3;
        if (player.getInventory().countItem(Items.WOODEN_AXE) == 0) required += 3;
        if (player.getInventory().countItem(Items.WOODEN_SHOVEL) == 0) required += 1;
        if (player.getInventory().countItem(Items.WOODEN_SWORD) == 0) required += 2;
        return required;
    }

    private Item logForPlanks(Item planks) {
        if (planks == Items.OAK_PLANKS) return Items.OAK_LOG;
        if (planks == Items.SPRUCE_PLANKS) return Items.SPRUCE_LOG;
        if (planks == Items.BIRCH_PLANKS) return Items.BIRCH_LOG;
        if (planks == Items.JUNGLE_PLANKS) return Items.JUNGLE_LOG;
        if (planks == Items.ACACIA_PLANKS) return Items.ACACIA_LOG;
        if (planks == Items.DARK_OAK_PLANKS) return Items.DARK_OAK_LOG;
        if (planks == Items.MANGROVE_PLANKS) return Items.MANGROVE_LOG;
        if (planks == Items.CHERRY_PLANKS) return Items.CHERRY_LOG;
        if (planks == Items.PALE_OAK_PLANKS) return Items.PALE_OAK_LOG;
        if (planks == Items.CRIMSON_PLANKS) return Items.CRIMSON_STEM;
        if (planks == Items.WARPED_PLANKS) return Items.WARPED_STEM;
        if (planks == Items.BAMBOO_PLANKS) return Items.BAMBOO_BLOCK;
        return null;
    }

    private boolean hasUsableTool(net.minecraft.world.entity.player.Player player, Item item) {
        // Accept an equal-or-better pickaxe: a player starting Stone with a
        // stone pickaxe (or Iron with a diamond pickaxe) already meets the
        // harvesting requirement and should not be forced to obtain a weaker one.
        Item[] suitablePickaxes;
        if (item == Items.WOODEN_PICKAXE) {
            suitablePickaxes = new Item[]{Items.WOODEN_PICKAXE, Items.STONE_PICKAXE,
                    Items.IRON_PICKAXE, Items.DIAMOND_PICKAXE, Items.NETHERITE_PICKAXE};
        } else if (item == Items.STONE_PICKAXE) {
            suitablePickaxes = new Item[]{Items.STONE_PICKAXE, Items.IRON_PICKAXE,
                    Items.DIAMOND_PICKAXE, Items.NETHERITE_PICKAXE};
        } else if (item == Items.IRON_PICKAXE) {
            suitablePickaxes = new Item[]{Items.IRON_PICKAXE,
                    Items.DIAMOND_PICKAXE, Items.NETHERITE_PICKAXE};
        } else if (item == Items.DIAMOND_PICKAXE) {
            suitablePickaxes = new Item[]{Items.DIAMOND_PICKAXE, Items.NETHERITE_PICKAXE};
        } else {
            suitablePickaxes = new Item[]{item};
        }
        return player.getInventory().getNonEquipmentItems().stream()
                .anyMatch(stack -> {
                    boolean suitable = false;
                    for (Item pickaxe : suitablePickaxes) {
                        if (stack.is(pickaxe)) {
                            suitable = true;
                            break;
                        }
                    }
                    return suitable && (!stack.isDamageableItem()
                            || stack.getMaxDamage() - stack.getDamageValue() > 1);
                });
    }

    private Item requiredPickaxe() {
        return switch (tier) {
            case WOOD -> null;
            case STONE -> Items.WOODEN_PICKAXE;
            case IRON -> Items.STONE_PICKAXE;
            case DIAMOND -> Items.IRON_PICKAXE;
            case GOLD -> Items.IRON_PICKAXE;
            case ANCIENT_DEBRIS -> Items.DIAMOND_PICKAXE;
        };
    }

    private int targetCount(net.minecraft.world.entity.player.Player player) {
        return switch (tier) {
            case WOOD -> requiredWoodPlanks(player);
            // Reserve eight cobblestone for the Iron-tier furnace after
            // the missing stone tools have been crafted.
            case STONE -> requiredEquipmentMaterials(player, Tier.STONE)
                    + (player.getInventory().countItem(Items.FURNACE) > 0 ? 0 : 8);
            case IRON -> requiredEquipmentMaterials(player, Tier.IRON);
            case DIAMOND -> requiredEquipmentMaterials(player, Tier.DIAMOND);
            // Gold is a resource-only target; gather exactly 32 raw gold or ingots.
            case GOLD -> 32;
            case ANCIENT_DEBRIS -> 4;
        };
    }

    /**
     * Counts recipe materials only for equipment that is still missing.
     * Items in the inventory or currently worn do not add to the gathering
     * requirement a second time.
     */
    /**
     * Each missing tool recipe consumes two sticks. Armour recipes consume none,
     * so tiers resumed with only armour missing must not demand a full set of sticks.
     */
    /**
     * Replenishes sticks consumed by earlier tool tiers using an unlocked
     * vanilla recipe. The 2x2 inventory grid is sufficient; no workstation
     * placement or recipe-book spoofing is performed.
     */
    private boolean ensureToolSticks(net.minecraft.world.entity.player.Player player, int target) {
        int current = player.getInventory().countItem(Items.STICK);
        if (current >= target) {
            return true;
        }
        Item planks = woodPlankOutput(player.getInventory());
        if (planks == null) {
            status = "Need " + target + " sticks for the missing tools. Gather logs or planks first.";
            return false;
        }
        if (player.getInventory().countItem(planks) < 2) {
            Item log = logForPlanks(planks);
            if (log != null && player.getInventory().countItem(log) > 0
                    && recipeBook.isUnlocked(planks, player.level())) {
                SurvivalCrafting.Result plankResult = crafting.craftMax(planks, recipeBook);
                status = craftingStatus("Crafting planks for sticks", plankResult);
            } else if (!recipeBook.isUnlocked(planks, player.level())) {
                status = "Waiting for the server to unlock the matching planks recipe";
            } else {
                status = "Need " + target + " sticks for the missing tools. Gather at least 2 matching planks.";
            }
            return false;
        }
        if (!recipeBook.isUnlocked(Items.STICK, player.level())) {
            status = "Waiting for the server to unlock the sticks recipe";
            return false;
        }
        SurvivalCrafting.Result result = crafting.craftOnce(Items.STICK, recipeBook);
        status = craftingStatus("Replenishing sticks (" + current + "/" + target + ")", result);
        return result == SurvivalCrafting.Result.CRAFTED
                && player.getInventory().countItem(Items.STICK) >= target;
    }

    private int requiredToolSticks(net.minecraft.world.entity.player.Player player, Tier equipmentTier) {
        Item[] tools = switch (equipmentTier) {
            case STONE -> new Item[]{Items.STONE_PICKAXE, Items.STONE_AXE, Items.STONE_SHOVEL, Items.STONE_SWORD};
            case IRON -> new Item[]{Items.IRON_PICKAXE, Items.IRON_AXE, Items.IRON_SHOVEL, Items.IRON_SWORD};
            case DIAMOND -> new Item[]{Items.DIAMOND_PICKAXE, Items.DIAMOND_AXE, Items.DIAMOND_SHOVEL, Items.DIAMOND_SWORD};
            case WOOD -> new Item[]{Items.WOODEN_PICKAXE, Items.WOODEN_AXE, Items.WOODEN_SHOVEL, Items.WOODEN_SWORD};
            case GOLD, ANCIENT_DEBRIS -> new Item[0];
        };
        int missing = 0;
        for (Item tool : tools) {
            if (player.getInventory().countItem(tool) == 0) {
                missing++;
            }
        }
        return missing * 2;
    }

    private int requiredEquipmentMaterials(net.minecraft.world.entity.player.Player player, Tier equipmentTier) {
        Item[] outputs = switch (equipmentTier) {
            case STONE -> new Item[]{Items.STONE_PICKAXE, Items.STONE_AXE, Items.STONE_SHOVEL, Items.STONE_SWORD};
            case IRON -> new Item[]{Items.IRON_PICKAXE, Items.IRON_AXE, Items.IRON_SHOVEL, Items.IRON_SWORD,
                    Items.IRON_HELMET, Items.IRON_CHESTPLATE, Items.IRON_LEGGINGS, Items.IRON_BOOTS};
            case DIAMOND -> new Item[]{Items.DIAMOND_PICKAXE, Items.DIAMOND_AXE, Items.DIAMOND_SHOVEL,
                    Items.DIAMOND_SWORD, Items.DIAMOND_HELMET, Items.DIAMOND_CHESTPLATE,
                    Items.DIAMOND_LEGGINGS, Items.DIAMOND_BOOTS};
            case WOOD, GOLD, ANCIENT_DEBRIS -> new Item[0];
        };
        int required = 0;
        for (Item output : outputs) {
            if (player.getInventory().countItem(output) == 0 && !isWearing(player, output)) {
                required += equipmentMaterialCost(output);
            }
        }
        return required;
    }

    private int equipmentMaterialCost(Item output) {
        if (output == Items.STONE_PICKAXE || output == Items.IRON_PICKAXE || output == Items.DIAMOND_PICKAXE
                || output == Items.STONE_AXE || output == Items.IRON_AXE || output == Items.DIAMOND_AXE) return 3;
        if (output == Items.STONE_SHOVEL || output == Items.IRON_SHOVEL || output == Items.DIAMOND_SHOVEL) return 1;
        if (output == Items.STONE_SWORD || output == Items.IRON_SWORD || output == Items.DIAMOND_SWORD) return 2;
        if (output == Items.IRON_HELMET || output == Items.DIAMOND_HELMET) return 5;
        if (output == Items.IRON_CHESTPLATE || output == Items.DIAMOND_CHESTPLATE) return 8;
        if (output == Items.IRON_LEGGINGS || output == Items.DIAMOND_LEGGINGS) return 7;
        if (output == Items.IRON_BOOTS || output == Items.DIAMOND_BOOTS) return 4;
        return 0;
    }

    private int countTargetItems(net.minecraft.world.entity.player.Inventory inventory) {
        return switch (tier) {
            case WOOD -> woodPlankEquivalent(inventory);
            case STONE -> inventory.countItem(Items.COBBLESTONE);
            case IRON -> count(inventory, Items.RAW_IRON, Items.IRON_INGOT);
            case DIAMOND -> inventory.countItem(Items.DIAMOND);
            case GOLD -> count(inventory, Items.RAW_GOLD, Items.GOLD_INGOT);
            case ANCIENT_DEBRIS -> inventory.countItem(Items.ANCIENT_DEBRIS);
        };
    }

    private int count(net.minecraft.world.entity.player.Inventory inventory, Item... items) {
        int total = 0;
        for (Item item : items) {
            total += inventory.countItem(item);
        }
        return total;
    }

    private String[] targetBlocks(boolean gatheringCoal, net.minecraft.world.entity.player.Inventory inventory) {
        if (gatheringCoal) {
            return new String[]{"coal_ore", "deepslate_coal_ore"};
        }
        return switch (tier) {
            case WOOD -> {
                Item planks = woodPlankOutput(inventory);
                String logName = woodLogBlockName(planks);
                yield logName == null
                        ? new String[]{"oak_log", "spruce_log", "birch_log", "jungle_log",
                                "acacia_log", "dark_oak_log", "mangrove_log", "cherry_log",
                                "pale_oak_log", "crimson_stem", "warped_stem", "bamboo_block"}
                        : new String[]{logName};
            }
            case STONE -> new String[]{"stone", "cobblestone"};
            case IRON -> new String[]{"iron_ore", "deepslate_iron_ore"};
            case DIAMOND -> new String[]{"diamond_ore", "deepslate_diamond_ore"};
            case GOLD -> new String[]{"gold_ore", "deepslate_gold_ore"};
            case ANCIENT_DEBRIS -> new String[]{"ancient_debris"};
        };
    }

    private String woodLogBlockName(Item planks) {
        if (planks == Items.OAK_PLANKS) return "oak_log";
        if (planks == Items.SPRUCE_PLANKS) return "spruce_log";
        if (planks == Items.BIRCH_PLANKS) return "birch_log";
        if (planks == Items.JUNGLE_PLANKS) return "jungle_log";
        if (planks == Items.ACACIA_PLANKS) return "acacia_log";
        if (planks == Items.DARK_OAK_PLANKS) return "dark_oak_log";
        if (planks == Items.MANGROVE_PLANKS) return "mangrove_log";
        if (planks == Items.CHERRY_PLANKS) return "cherry_log";
        if (planks == Items.PALE_OAK_PLANKS) return "pale_oak_log";
        if (planks == Items.CRIMSON_PLANKS) return "crimson_stem";
        if (planks == Items.WARPED_PLANKS) return "warped_stem";
        if (planks == Items.BAMBOO_PLANKS) return "bamboo_block";
        return null;
    }
}