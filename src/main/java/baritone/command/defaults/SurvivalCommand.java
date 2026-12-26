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
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.exception.CommandException;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/** Starts, reports, or stops the staged survival progression helper. */
public final class SurvivalCommand extends Command {

    private final SurvivalProgression progression;

    public SurvivalCommand(IBaritone baritone) {
        super(baritone, "survival");
        this.progression = new SurvivalProgression(baritone);
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        args.requireMin(1);
        String action = args.getString().toLowerCase(Locale.ROOT);
        switch (action) {
            case "progression" -> {
                args.requireExactly(1);
                String tierName = args.getString().toUpperCase(Locale.ROOT);
                SurvivalProgression.Tier tier;
                try {
                    tier = SurvivalProgression.Tier.valueOf(tierName);
                } catch (IllegalArgumentException exception) {
                    logDirect("Unknown tier. Use Wood, Stone, Iron, Diamond, Gold, or Ancient_Debris.");
                    return;
                }
                if (ctx.player() == null || ctx.world() == null) {
                    logDirect("Join a world before starting survival progression.");
                    return;
                }
                if (ctx.playerController().getGameType() != net.minecraft.world.level.GameType.SURVIVAL) {
                    logDirect("Survival progression only runs in Survival mode.");
                    return;
                }
                progression.start(tier);
                logDirect("Survival progression started: " + tier.name() + ". Use #survival status or #survival stop.");
            }
            case "pause" -> {
                args.requireMax(0);
                logDirect(progression.pause() ? "Survival progression paused. Use #survival resume to continue." : "No active progression to pause.");
            }
            case "resume" -> {
                args.requireMax(0);
                logDirect(progression.resume() ? "Survival progression resumed." : "Progression is not paused.");
            }
            case "status" -> {
                args.requireMax(0);
                logDirect(progression.status());
            }
            case "stop" -> {
                args.requireMax(0);
                progression.stop();
                logDirect("Survival progression stopped.");
            }
            default -> logDirect("Usage: #survival progression <Wood|Stone|Iron|Diamond>, #survival status, #survival stop");
        }
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        if (!args.hasAny()) {
            return Stream.of("progression", "pause", "resume", "status", "stop");
        }
        if (args.hasExactly(1) && args.peekString().equalsIgnoreCase("progression")) {
            args.get();
            return Stream.of("Wood", "Stone", "Iron", "Diamond");
        }
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Progress through survival resource tiers";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Starts staged resource gathering for a survival progression tier.",
                "",
                "Usage:",
                "> survival progression Wood",
                "> survival progression Stone",
                "> survival progression Iron",
                "> survival progression Diamond",
                "> survival pause",
                "> survival resume",
                "> survival status",
                "> survival stop",
                "",
                "Wood progression crafts matching planks, a crafting table, sticks, and wooden tools",
                "using recipes confirmed by the connected server. Stone progression crafts the four",
                "stone tools after you open a crafting table. Iron progression crafts a furnace, then",
                "smelts raw iron while its furnace screen is open, and crafts full iron tools and armour.",
                "Diamond progression gathers diamonds and crafts all four diamond tools and armour pieces.",
                "Hold a crafting table or furnace and aim at a block to place it; open the workstation manually.",
                "Use survival pause/resume to temporarily suspend or continue the current tier without losing progress."
        );
    }
}
