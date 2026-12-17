package dev.machineawareness.ai;

import dev.machineawareness.config.MAConfig;
import dev.machineawareness.core.Role;
import dev.machineawareness.core.Swarm;
import dev.machineawareness.core.SwarmManager;
import dev.machineawareness.world.Standable;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.Goal;

import java.util.EnumSet;

/**
 * Исполнитель приказа роя. Лидер идёт к точке назначения по улице, остальные держат своё место в колонне
 * относительно <b>текущей</b> позиции лидера и переназначают цель раз в секунду.
 *
 * <p>Приоритет 8 выше блуждания Warium (12), но ниже его AvoidEntityGoal от тяжёлых корпусов (3-5)
 * и ниже {@link HideFromApexGoal} (2). Мех с целью (бой) в патруле не участвует.
 *
 * <p>Контроль дороги: если мех несколько проверок подряд находится не под открытым небом (зашёл в здание
 * или под перекрытие), ходьба прерывается, а лидеру это засчитывается как застревание (узел блокируется).
 */
public final class PatrolGoal extends Goal {
    private static final int RUN_LIMIT = 400;
    private static final int OFF_ROAD_LIMIT = 4;

    private final Mob mob;
    private Swarm swarm;
    private BlockPos target;
    private boolean leader;
    private int seenVersion = -1;
    private int runTicks;
    private int nextCheck;
    private int offRoad;
    private boolean investigating;
    private boolean endedByNavigation;
    private boolean aborted;

    public PatrolGoal(Mob mob) {
        this.mob = mob;
        this.setFlags(EnumSet.of(Flag.MOVE));
    }

    @Override
    public boolean canUse() {
        if (!(mob.level() instanceof ServerLevel level)) return false;
        if (mob.tickCount < nextCheck) return false;
        nextCheck = mob.tickCount + 10 + mob.getRandom().nextInt(10);

        if (mob.getTarget() != null || mob.isPassenger() || !mob.onGround() || !mob.isAlive()) return false;
        Swarm s = SwarmManager.get(level).swarmOf(mob);
        if (s == null || s.state == Swarm.State.ENGAGE || s.leader == null) return false;

        boolean isLeader = mob.getUUID().equals(s.leader);
        BlockPos t;
        if (isLeader) {
            if (!s.hasDest || s.waitForStragglers) return false;
            t = BlockPos.containing(s.destX, s.destY, s.destZ);
        } else {
            t = followerSlot(level, s);
            if (t == null) return false;
        }
        if (t.distToCenterSqr(mob.getX(), mob.getY(), mob.getZ()) <= (isLeader ? 16.0D : 25.0D)) return false;

        this.swarm = s;
        this.leader = isLeader;
        this.target = t;
        this.seenVersion = s.destVersion;
        this.investigating = s.state == Swarm.State.INVESTIGATE;
        return true;
    }

    @Override
    public void start() {
        runTicks = 0;
        offRoad = 0;
        endedByNavigation = false;
        aborted = false;
        moveToTarget();
    }

    @Override
    public boolean canContinueToUse() {
        if (aborted || mob.getTarget() != null || !mob.isAlive() || swarm == null) return false;
        if (swarm.state == Swarm.State.ENGAGE) return false;
        if (leader && (!swarm.hasDest || swarm.destVersion != seenVersion || swarm.waitForStragglers)) return false;
        if (mob.getNavigation().isDone()) {
            endedByNavigation = true;
            return false;
        }
        return runTicks < RUN_LIMIT;
    }

    /** tick() нужен каждый тик: счётчики секунд (контроль дороги, колонна) рассчитаны на 20 вызовов в секунду. */
    @Override
    public boolean requiresUpdateEveryTick() {
        return true;
    }

    @Override
    public void tick() {
        runTicks++;
        if (runTicks % 20 != 0 || !(mob.level() instanceof ServerLevel level)) return;

        // Контроль дороги.
        if (MAConfig.ROAD_REQUIRE_SKY.get() && !level.canSeeSky(mob.blockPosition())) {
            if (++offRoad >= OFF_ROAD_LIMIT) {
                aborted = true;
                endedByNavigation = leader;
                return;
            }
        } else {
            offRoad = 0;
        }

        // Колонна тянется за лидером: пересчёт места раз в секунду.
        if (!leader) {
            BlockPos slot = followerSlot(level, swarm);
            if (slot == null) {
                aborted = true;
                return;
            }
            if (target == null || slot.distSqr(target) > 9.0D) {
                target = slot;
                moveToTarget();
            }
        }
    }

    @Override
    public void stop() {
        mob.getNavigation().stop();
        // Лидер остановился далеко от точки без причины: значит, дороги нет.
        if (endedByNavigation && leader && swarm != null && target != null
            && target.distToCenterSqr(mob.getX(), mob.getY(), mob.getZ()) > 64.0D
            && mob.level() instanceof ServerLevel level) {
            swarm.reportStuck(level.getGameTime());
        }
        swarm = null;
        target = null;
    }

    private void moveToTarget() {
        mob.getNavigation().moveTo(target.getX() + 0.5D, target.getY(), target.getZ() + 0.5D, speed());
    }

    /** Скорость: лидер задаёт темп колонны, авангард спешит, остальные догоняют, если отстали. */
    private double speed() {
        if (leader) return (investigating ? 1.0D : 0.72D) * swarm.leaderSpeed;
        if (swarm.role(mob.getUUID()) == Role.VANGUARD) return 0.95D;
        double dist = Math.sqrt(target.distToCenterSqr(mob.getX(), mob.getY(), mob.getZ()));
        double catchUp = Math.max(0.0D, Math.min(0.5D, (dist - 6.0D) / 30.0D));
        return 0.8D + catchUp;
    }

    /** Место этого меха в колонне: относительно лидера по направлению движения, на уровне дороги. */
    private BlockPos followerSlot(ServerLevel level, Swarm s) {
        if (!(level.getEntity(s.leader) instanceof Mob lead)) return null;
        double[] w = s.slotWorld(mob.getUUID(), lead.getX(), lead.getZ());
        BlockPos found = Standable.findRoad(level, (int) Math.floor(w[0]), lead.getBlockY(), (int) Math.floor(w[1]),
            MAConfig.ROAD_Y_TOLERANCE.get(), 3, MAConfig.ROAD_REQUIRE_SKY.get());
        return found != null ? found : lead.blockPosition();
    }
}
