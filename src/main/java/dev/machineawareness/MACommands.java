package dev.machineawareness;

import com.mojang.brigadier.context.CommandContext;
import dev.machineawareness.core.SignalMap;
import dev.machineawareness.core.SwarmManager;
import dev.machineawareness.world.GroundZeroCompat;
import dev.machineawareness.world.StreetGraph;
import dev.machineawareness.world.TripodTracker;
import dev.machineawareness.world.WorldChecks;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/** /machineawareness status | graph: диагностика состояния без отладчика. */
@Mod.EventBusSubscriber(modid = MachineAwareness.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class MACommands {
    private MACommands() {
    }

    @SubscribeEvent
    public static void onRegister(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("machineawareness")
            .requires(source -> source.hasPermission(2))
            .then(Commands.literal("status").executes(MACommands::status))
            .then(Commands.literal("graph").executes(MACommands::graph))
            .then(Commands.literal("swarms").executes(MACommands::swarms))
            .then(Commands.literal("test")
                .then(Commands.literal("sound").executes(c -> test(c, SignalMap.Type.SOUND)))
                .then(Commands.literal("light").executes(c -> test(c, SignalMap.Type.LIGHT)))
                .then(Commands.literal("sight").executes(c -> test(c, SignalMap.Type.SIGHT)))
                .then(Commands.literal("alert").executes(c -> test(c, SignalMap.Type.ALERT)))));
    }

    private static int status(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        ServerLevel level = source.getLevel();
        if (!WorldChecks.isGroundZero(level)) {
            send(source, "Это измерение не построено генератором Ground Zero: мод не активен.");
            return 0;
        }
        SwarmManager manager = SwarmManager.get(level);
        send(source, "Роёв: " + manager.swarmCount() + ", мехов в роях: " + manager.memberCount());
        send(source, "Сигналов в памяти: " + manager.signals().size());
        send(source, "Триподов на уровне: " + TripodTracker.count(level));
        return 1;
    }

    private static int graph(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        ServerLevel level = source.getLevel();
        if (!WorldChecks.isGroundZero(level)) {
            send(source, "Это измерение не построено генератором Ground Zero.");
            return 0;
        }
        int x = (int) Math.floor(source.getPosition().x);
        int z = (int) Math.floor(source.getPosition().z);
        GroundZeroCompat.DistrictInfo d = GroundZeroCompat.districtAt(level, x, z);
        if (d == null) {
            send(source, "Здесь нет района Ground Zero (или API не удалось прочитать, см. лог).");
            return 0;
        }
        StreetGraph graph = SwarmManager.get(level).graphFor(d);
        send(source, "Район " + d.rx() + "," + d.rz() + " (" + d.kind() + "), центр " + d.cx() + "," + d.cz()
            + ", радиус " + (int) d.radius());
        send(source, "Узлов графа улиц: " + graph.nodeCount());
        return 1;
    }

    private static int swarms(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack source = ctx.getSource();
        ServerLevel level = source.getLevel();
        if (!WorldChecks.isGroundZero(level)) {
            send(source, "Это измерение не построено генератором Ground Zero.");
            return 0;
        }
        var lines = SwarmManager.get(level).describe(12);
        if (lines.isEmpty()) send(source, "Роёв пока нет.");
        for (String line : lines) send(source, line);
        return 1;
    }

    /** Искусственный сигнал в точке исполнителя: проверка реакции роёв без игровых ситуаций. */
    private static int test(CommandContext<CommandSourceStack> ctx, SignalMap.Type type) {
        CommandSourceStack source = ctx.getSource();
        ServerLevel level = source.getLevel();
        if (!WorldChecks.isGroundZero(level)) {
            send(source, "Это измерение не построено генератором Ground Zero.");
            return 0;
        }
        var pos = source.getPosition();
        SwarmManager.get(level).signals().emit(type, pos.x, pos.y, pos.z, 90.0D, 1.0D, level.getGameTime(), 900L);
        send(source, "Сигнал " + type + " создан здесь: рои в радиусе ~90 блоков пойдут проверять. Смотри /machineawareness swarms.");
        return 1;
    }

    private static void send(CommandSourceStack source, String text) {
        source.sendSuccess(() -> Component.literal(text), false);
    }
}
