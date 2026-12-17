package dev.machineawareness.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Рой мехов: общая цель, роли и строй. Хранится только в памяти уровня и пересобирается
 * по близости после перезагрузки. Чистая Java без зависимостей от Minecraft.
 *
 * <p>Строй (0.5.0) это колонна относительно направления движения лидера, а не кольца вокруг точки:
 * авангард идёт впереди, охрана парами на флангах сразу за лидером, тыл замыкает колонну.
 * Положение считается от <b>текущей</b> позиции лидера, поэтому колонна тянется за ним.
 */
public final class Swarm {
    public enum State { PATROL, INVESTIGATE, ENGAGE }

    private static final double SPACING = 4.5D;
    private static final double LANE = 4.0D;
    private static final double VANGUARD_AHEAD = 14.0D;
    private static final double VANGUARD_LANE = 3.0D;

    public final UUID id = UUID.randomUUID();
    public final Set<UUID> members = new HashSet<>();

    public UUID leader;
    public double lastX, lastY, lastZ;
    /** Единичный вектор направления движения колонны (по XZ). */
    public double headX = 1.0D, headZ = 0.0D;

    public State state = State.PATROL;
    public boolean hasDest;
    public double destX, destY, destZ;
    /** Растёт при каждой смене цели: мехи по нему замечают, что приказ обновился. */
    public int destVersion;
    public long destUntil;
    public long nextThink;
    public long searchUntil;
    public long lastEngaged;

    /** Сигнал, который расследует рой (для учёта заявок). */
    public SignalMap.Entry focus;
    public boolean abortInvestigation;

    /**
     * Узлы графа улиц. {@code node} это последний <b>достигнутый</b> узел, {@code targetNode} узел,
     * к которому лидер идёт сейчас (-1 при расследовании сигнала). Завал блокирует именно targetNode.
     */
    public long node = -1L;
    public long prevNode = -1L;
    public long targetNode = -1L;
    public long districtKey = Long.MIN_VALUE;

    /** Лидер ждёт отставших / идёт медленнее, чтобы колонна не растягивалась. */
    public boolean waitForStragglers;
    public double leaderSpeed = 1.0D;

    private final Map<UUID, Role> roles = new HashMap<>();
    private final Map<UUID, double[]> slots = new HashMap<>();
    private final Map<Long, Long> blocked = new HashMap<>();
    private final Map<Long, Long> ignored = new HashMap<>();
    private int stuckReports;
    private boolean formationDirty = true;

    // ------------------------------------------------------------ состав и лидер

    public void addMember(UUID member, Role role) {
        members.add(member);
        roles.put(member, role);
        formationDirty = true;
    }

    public void removeMember(UUID member) {
        members.remove(member);
        roles.remove(member);
        formationDirty = true;
    }

    public Role role(UUID member) {
        return roles.getOrDefault(member, Role.GUARD);
    }

    /** Лидер: меньший leadPriority роли, при равенстве меньший UUID. Возвращает true, если лидер сменился. */
    public boolean electLeader() {
        UUID best = null;
        for (UUID m : members) {
            if (best == null || better(m, best)) best = m;
        }
        boolean changed = !Objects.equals(best, leader);
        leader = best;
        if (changed) formationDirty = true;
        return changed;
    }

    private boolean better(UUID a, UUID b) {
        int pa = role(a).leadPriority;
        int pb = role(b).leadPriority;
        return pa != pb ? pa < pb : a.compareTo(b) < 0;
    }

    // ---------------------------------------------------------------------- строй

    public void setHeading(double dx, double dz) {
        double len = Math.sqrt(dx * dx + dz * dz);
        if (len > 2.0D) {
            headX = dx / len;
            headZ = dz / len;
        }
    }

    /** Мировая позиция (x, z) места этого меха в колонне при лидере в (lx, lz). */
    public double[] slotWorld(UUID member, double lx, double lz) {
        ensureFormation();
        double[] s = slots.get(member);
        if (s == null) return new double[]{lx, lz};
        double perpX = -headZ;
        double perpZ = headX;
        return new double[]{lx + headX * s[0] + perpX * s[1], lz + headZ * s[0] + perpZ * s[1]};
    }

    /** Смещение (вперёд, вбок) относительно лидера: для тестов и отладки. */
    public double[] slotOffset(UUID member) {
        ensureFormation();
        double[] s = slots.get(member);
        return s == null ? new double[]{0.0D, 0.0D} : s.clone();
    }

    private void ensureFormation() {
        if (!formationDirty) return;
        formationDirty = false;
        slots.clear();

        List<UUID> vanguard = new ArrayList<>();
        List<UUID> guard = new ArrayList<>();
        List<UUID> rear = new ArrayList<>();
        for (UUID m : members) {
            if (m.equals(leader)) continue;
            switch (role(m)) {
                case VANGUARD -> vanguard.add(m);
                case REAR -> rear.add(m);
                default -> guard.add(m); // COMMAND, не ставший лидером, идёт как охрана
            }
        }
        vanguard.sort(UUID::compareTo);
        guard.sort(UUID::compareTo);
        rear.sort(UUID::compareTo);

        for (int i = 0; i < vanguard.size(); i++) {
            double lane = (i % 2 == 0 ? 1.0D : -1.0D) * VANGUARD_LANE * (1 + i / 4);
            slots.put(vanguard.get(i), new double[]{VANGUARD_AHEAD + 3.0D * (i / 2), lane});
        }
        for (int i = 0; i < guard.size(); i++) {
            double lane = (i % 2 == 0 ? -1.0D : 1.0D) * LANE;
            slots.put(guard.get(i), new double[]{-SPACING * (1 + i / 2), lane});
        }
        int guardRanks = (guard.size() + 1) / 2;
        for (int i = 0; i < rear.size(); i++) {
            slots.put(rear.get(i), new double[]{-SPACING * (1 + guardRanks) - 4.0D * (1 + i), 0.0D});
        }
    }

    // --------------------------------------------------------------------- завалы

    public boolean isBlocked(long node, long now) {
        Long until = blocked.get(node);
        if (until == null) return false;
        if (until <= now) {
            blocked.remove(node);
            return false;
        }
        return true;
    }

    public void block(long node, long until) {
        blocked.put(node, until);
    }

    public int blockedCount() {
        return blocked.size();
    }

    /** Сигнал, который рой временно не расследует (недостижим или истекло время). */
    public void ignore(long signalId, long until) {
        ignored.put(signalId, until);
    }

    public boolean isIgnored(long signalId, long now) {
        Long until = ignored.get(signalId);
        if (until == null) return false;
        if (until <= now) {
            ignored.remove(signalId);
            return false;
        }
        return true;
    }

    /**
     * Лидер не смог дойти. После трёх сообщений: при расследовании оно прерывается, при патруле
     * блокируется {@link #targetNode} (узел, к которому реально шли) на 5 минут.
     */
    public void reportStuck(long now) {
        if (++stuckReports < 3) return;
        stuckReports = 0;
        if (state == State.INVESTIGATE) {
            abortInvestigation = true;
        } else {
            failDestination(now);
        }
        nextThink = now;
    }

    /** Цель патруля не достигнута (застряли или вышло время): блокируем узел назначения, а не последний достигнутый. */
    public void failDestination(long now) {
        if (targetNode >= 0L) blocked.put(targetNode, now + 6000L);
        targetNode = -1L;
        hasDest = false;
    }

    public void clearStuck() {
        stuckReports = 0;
    }
}
