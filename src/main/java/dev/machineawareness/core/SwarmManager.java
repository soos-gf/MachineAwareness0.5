package dev.machineawareness.core;

import dev.machineawareness.config.MAConfig;
import dev.machineawareness.world.GroundZeroCompat;
import dev.machineawareness.world.Standable;
import dev.machineawareness.world.StreetGraph;
import dev.machineawareness.world.TripodTracker;
import dev.machineawareness.world.WorldChecks;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Координатор роёв уровня. Один на измерение.
 *
 * <p>0.5.0: (1) патруль держится улиц: узел считается достигнутым только по прибытии, завал блокирует
 * узел назначения; (2) колонна с ролями, лидер ждёт отставших; (3) коллективный разум: рой в бою
 * поднимает тревогу (ALERT), соседние рои перехватывают с разных сторон улицы, число роёв на сигнал ограничено.
 */
public final class SwarmManager {
    private static final Map<ResourceKey<Level>, SwarmManager> MANAGERS = new HashMap<>();

    private static final int PASS_INTERVAL = 10;
    private static final int ASSIGNS_PER_PASS = 16;
    private static final int THINKS_PER_PASS = 6;
    private static final long ENGAGE_HOLD = 100L;
    private static final double LAG_SLOW = 24.0D;
    private static final double LAG_WAIT = 40.0D;

    private final SignalMap signals = new SignalMap();
    private final List<Swarm> swarms = new ArrayList<>();
    private final Map<UUID, Swarm> byMember = new HashMap<>();
    private final ArrayDeque<UUID> pending = new ArrayDeque<>();
    private final Map<Long, StreetGraph> graphs = new HashMap<>();
    private int cursor;

    public static SwarmManager get(ServerLevel level) {
        return MANAGERS.computeIfAbsent(level.dimension(), k -> new SwarmManager());
    }

    public static void forget(ResourceKey<Level> dimension) {
        MANAGERS.remove(dimension);
    }

    public static void forgetAll() {
        MANAGERS.clear();
    }

    public SignalMap signals() {
        return signals;
    }

    public void enqueue(Mob mob) {
        pending.add(mob.getUUID());
    }

    public Swarm swarmOf(Mob mob) {
        return byMember.get(mob.getUUID());
    }

    public int swarmCount() {
        return swarms.size();
    }

    public int memberCount() {
        return byMember.size();
    }

    public StreetGraph graphFor(GroundZeroCompat.DistrictInfo d) {
        return graphs.computeIfAbsent(d.key(),
            k -> new StreetGraph(d.ax(), d.az(), d.cx(), d.cz(), d.radius()));
    }

    /** Краткое описание роёв для команды /machineawareness swarms. */
    public List<String> describe(int max) {
        List<String> lines = new ArrayList<>();
        for (Swarm s : swarms) {
            if (lines.size() >= max) break;
            lines.add(s.id.toString().substring(0, 4) + " " + s.state + " n=" + s.members.size()
                + " (" + (int) s.lastX + "," + (int) s.lastZ + ")"
                + (s.waitForStragglers ? " ждёт отставших" : "")
                + " завалов=" + s.blockedCount());
        }
        return lines;
    }

    // ------------------------------------------------------------------ тик

    public void tick(ServerLevel level) {
        long now = level.getGameTime();
        if (now % PASS_INTERVAL != 0) return;

        signals.prune(now);
        assignPending(level, now);

        int total = swarms.size();
        if (total == 0) return;
        List<Swarm> snapshot = new ArrayList<>(swarms);
        int done = 0;
        for (int n = 0; n < total && done < THINKS_PER_PASS; n++) {
            Swarm s = snapshot.get((cursor + n) % total);
            if (s.nextThink > now) continue;
            think(level, s, now);
            done++;
        }
        cursor = (cursor + Math.max(1, done)) % Math.max(1, total);
    }

    // ------------------------------------------------------- вступление в рой

    private void assignPending(ServerLevel level, long now) {
        int radius = MAConfig.SWARM_JOIN_RADIUS.get();
        int max = MAConfig.SWARM_MAX_MEMBERS.get();
        for (int i = 0; i < ASSIGNS_PER_PASS && !pending.isEmpty(); i++) {
            UUID id = pending.poll();
            if (byMember.containsKey(id)) continue;
            if (!(level.getEntity(id) instanceof Mob mob) || !mob.isAlive()) continue;

            Swarm best = null;
            double bestD = (double) radius * radius;
            for (Swarm s : swarms) {
                if (s.members.size() >= max) continue;
                double dx = s.lastX - mob.getX();
                double dz = s.lastZ - mob.getZ();
                double d = dx * dx + dz * dz;
                if (d < bestD) {
                    bestD = d;
                    best = s;
                }
            }
            if (best == null) {
                best = new Swarm();
                best.lastX = mob.getX();
                best.lastY = mob.getY();
                best.lastZ = mob.getZ();
                best.nextThink = now;
                swarms.add(best);
            }
            best.addMember(id, WorldChecks.roleOf(mob));
            byMember.put(id, best);
        }
    }

    // ------------------------------------------------------------- решение роя

    private void think(ServerLevel level, Swarm s, long now) {
        // 1. Чистим выбывших. Выгруженный мех тоже выбывает: при загрузке он встанет в очередь заново.
        List<UUID> gone = new ArrayList<>();
        for (UUID id : s.members) {
            if (!(level.getEntity(id) instanceof Mob m) || !m.isAlive()) gone.add(id);
        }
        for (UUID id : gone) {
            s.removeMember(id);
            byMember.remove(id);
        }
        if (s.members.isEmpty()) {
            finishFocus(s, false);
            swarms.remove(s);
            return;
        }

        s.electLeader();
        if (!(level.getEntity(s.leader) instanceof Mob leader)) {
            s.nextThink = now + 20L;
            return;
        }
        s.lastX = leader.getX();
        s.lastY = leader.getY();
        s.lastZ = leader.getZ();

        // 2. Обзор состояния отряда: бой и растянутость колонны.
        int engaged = 0;
        double tx = 0.0D, ty = 0.0D, tz = 0.0D;
        double lag = 0.0D;
        for (UUID id : s.members) {
            if (!(level.getEntity(id) instanceof Mob m)) continue;
            LivingEntity target = m.getTarget();
            if (target != null && target.isAlive()) {
                engaged++;
                tx = target.getX();
                ty = target.getY();
                tz = target.getZ();
            }
            if (!id.equals(s.leader) && s.role(id) != Role.VANGUARD) {
                double dx = m.getX() - s.lastX;
                double dz = m.getZ() - s.lastZ;
                lag = Math.max(lag, Math.sqrt(dx * dx + dz * dz));
            }
        }
        if (s.hasDest) s.setHeading(s.destX - s.lastX, s.destZ - s.lastZ);

        // 3. Бой: рой не ходит, а поднимает тревогу для соседей.
        if (engaged > 0) {
            if (s.state == Swarm.State.INVESTIGATE) finishFocus(s, false);
            s.state = Swarm.State.ENGAGE;
            s.lastEngaged = now;
            s.hasDest = false;
            s.targetNode = -1L;
            s.waitForStragglers = false;
            signals.emit(SignalMap.Type.ALERT, tx, ty, tz, MAConfig.SWARM_ALERT_RADIUS.get(), 1.0D, now, 400L);
            s.nextThink = now + 20L;
            return;
        }
        if (s.state == Swarm.State.ENGAGE) {
            if (now - s.lastEngaged < ENGAGE_HOLD) {
                s.nextThink = now + PASS_INTERVAL;
                return;
            }
            s.state = Swarm.State.PATROL;
            s.searchUntil = now + 60L;
        }

        // 4. Темп колонны: лидер замедляется и ждёт отставших.
        s.waitForStragglers = lag > LAG_WAIT;
        s.leaderSpeed = lag > LAG_SLOW ? 0.55D : 1.0D;

        // 5. Расследование.
        if (s.state == Swarm.State.INVESTIGATE) {
            double dx = s.destX - s.lastX;
            double dz = s.destZ - s.lastZ;
            if (s.abortInvestigation) {
                s.abortInvestigation = false;
                abandonInvestigation(s, now);
            } else if (dx * dx + dz * dz < 144.0D) {
                finishFocus(s, true);
                s.state = Swarm.State.PATROL;
                s.hasDest = false;
                s.searchUntil = now + 100L;
                s.nextThink = now + PASS_INTERVAL;
            } else if (now >= s.destUntil) {
                abandonInvestigation(s, now);
            } else {
                s.nextThink = now + 20L;
            }
            return;
        }

        if (now < s.searchUntil) {
            s.nextThink = now + PASS_INTERVAL;
            return;
        }

        SignalMap.Entry focus = signals.strongest(s.lastX, s.lastZ, MAConfig.SWARM_LISTEN_RADIUS.get(), now,
            e -> worthInvestigating(level, s, leader, e, now));
        if (focus != null) {
            startInvestigation(level, s, focus, now);
            return;
        }

        // 6. Патруль. Узел считается достигнутым только по прибытии лидера.
        double dx = s.destX - s.lastX;
        double dz = s.destZ - s.lastZ;
        boolean arrived = s.hasDest && dx * dx + dz * dz < 64.0D;
        if (arrived && s.targetNode >= 0L) {
            s.prevNode = s.node;
            s.node = s.targetNode;
            s.targetNode = -1L;
            s.clearStuck();
        }
        if (!s.hasDest || arrived) {
            planPatrol(level, s, now);
        } else if (now >= s.destUntil) {
            s.failDestination(now);
            s.nextThink = now + 10L;
        } else {
            s.nextThink = now + 20L;
        }
    }

    private int maxClaims(SignalMap.Entry e) {
        return MAConfig.MAX_SWARMS_PER_SIGNAL.get() + (e.type == SignalMap.Type.ALERT ? 1 : 0);
    }

    /** Свет виден только при прямой видимости; к сигналу не идут уже занятый другими, игнорируемый и лежащий в зоне трипода. */
    private boolean worthInvestigating(ServerLevel level, Swarm s, Mob leader, SignalMap.Entry e, long now) {
        if (e.claims >= maxClaims(e) || s.isIgnored(e.id, now)) return false;
        double danger = MAConfig.APEX_DANGER_RADIUS.get();
        if (MAConfig.APEX_AVOIDANCE_ENABLED.get() && TripodTracker.nearTripod(level, e.x, e.z, danger)) return false;
        if (e.type != SignalMap.Type.LIGHT) return true;
        Vec3 from = leader.getEyePosition();
        Vec3 to = new Vec3(e.x, e.y + 1.5D, e.z);
        BlockHitResult hit = level.clip(new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, leader));
        return hit.getType() == HitResult.Type.MISS || hit.getLocation().distanceToSqr(to) < 4.0D;
    }

    private void startInvestigation(ServerLevel level, Swarm s, SignalMap.Entry e, long now) {
        double tx = e.x;
        double ty = e.y;
        double tz = e.z;
        BlockPos p = null;

        // Тревогу и потерянный контакт рой перехватывает по улицам: у каждого роя свой узел вокруг места события.
        if (e.type == SignalMap.Type.ALERT || e.type == SignalMap.Type.SIGHT) {
            p = cordonPoint(level, s, e, now);
        }
        if (p == null) p = Standable.find(level, (int) Math.floor(e.x), (int) Math.floor(e.y), (int) Math.floor(e.z));
        if (p != null) {
            tx = p.getX() + 0.5D;
            ty = p.getY();
            tz = p.getZ() + 0.5D;
        }

        e.claims++;
        s.focus = e;
        s.state = Swarm.State.INVESTIGATE;
        s.hasDest = true;
        s.targetNode = -1L;
        s.destX = tx;
        s.destY = ty;
        s.destZ = tz;
        s.destVersion++;
        s.destUntil = now + 600L;
        s.nextThink = now + 20L;
    }

    private BlockPos cordonPoint(ServerLevel level, Swarm s, SignalMap.Entry e, long now) {
        GroundZeroCompat.DistrictInfo district = GroundZeroCompat.districtAt(level, (int) e.x, (int) e.z);
        if (district == null) return null;
        StreetGraph graph = graphFor(district);
        long center = graph.nearestNode(e.x, e.z);
        if (center < 0L) return null;
        double danger = MAConfig.APEX_DANGER_RADIUS.get();
        boolean avoidApex = MAConfig.APEX_AVOIDANCE_ENABLED.get();
        long node = graph.cordonNode(center, s.id.hashCode(), n -> {
            if (s.isBlocked(n, now)) return false;
            double x = graph.nodeX(n);
            double z = graph.nodeZ(n);
            if (!level.hasChunkAt(new BlockPos((int) x, (int) s.lastY, (int) z))) return false;
            return !(avoidApex && TripodTracker.nearTripod(level, x, z, danger));
        });
        if (node < 0L) return null;
        return roadPoint(level, (int) graph.nodeX(node), (int) graph.nodeZ(node), (int) s.lastY);
    }

    /** Заявка на сигнал снимается; выполненный сигнал, который больше никто не расследует, удаляется. */
    private void finishFocus(Swarm s, boolean completed) {
        SignalMap.Entry e = s.focus;
        s.focus = null;
        if (e == null) return;
        e.claims = Math.max(0, e.claims - 1);
        if (completed && e.claims == 0) signals.consume(e.id);
    }

    private void abandonInvestigation(Swarm s, long now) {
        if (s.focus != null) s.ignore(s.focus.id, now + 1200L);
        finishFocus(s, false);
        s.state = Swarm.State.PATROL;
        s.hasDest = false;
        s.searchUntil = now + 60L;
        s.nextThink = now + PASS_INTERVAL;
    }

    // ------------------------------------------------------------ патруль по улицам

    private void planPatrol(ServerLevel level, Swarm s, long now) {
        GroundZeroCompat.DistrictInfo district = GroundZeroCompat.districtAt(level, (int) s.lastX, (int) s.lastZ);
        if (district == null) {
            // Вне города патруля нет: рой стоит и проверяет снова позже.
            s.hasDest = false;
            s.nextThink = now + 100L;
            return;
        }
        StreetGraph graph = graphFor(district);

        // Рой сменил район или его отнесло расследованием далеко от последнего узла: привязываемся заново.
        boolean far = s.node < 0L || !graph.contains(s.node)
            || dist2(graph.nodeX(s.node), graph.nodeZ(s.node), s.lastX, s.lastZ) > 80.0D * 80.0D;
        if (s.districtKey != district.key() || far) {
            s.districtKey = district.key();
            s.node = graph.nearestNode(s.lastX, s.lastZ);
            s.prevNode = -1L;
            s.targetNode = -1L;
        }
        if (s.node < 0L) {
            s.hasDest = false;
            s.nextThink = now + 100L;
            return;
        }

        double danger = MAConfig.APEX_DANGER_RADIUS.get();
        boolean avoidApex = MAConfig.APEX_AVOIDANCE_ENABLED.get();
        long next = graph.nextPatrolNode(s.node, s.prevNode, bound -> level.getRandom().nextInt(bound), n -> {
            if (s.isBlocked(n, now)) return false;
            double x = graph.nodeX(n);
            double z = graph.nodeZ(n);
            if (!level.hasChunkAt(new BlockPos((int) x, (int) s.lastY, (int) z))) return false;
            return !(avoidApex && TripodTracker.nearTripod(level, x, z, danger));
        });
        if (next < 0L) {
            s.hasDest = false;
            s.nextThink = now + 100L;
            return;
        }

        BlockPos p = roadPoint(level, (int) graph.nodeX(next), (int) graph.nodeZ(next), (int) s.lastY);
        if (p == null) {
            // Точки на уровне дороги нет (завал, здание на перекрёстке): узел временно закрыт.
            s.block(next, now + 2400L);
            s.nextThink = now + 20L;
            return;
        }

        s.targetNode = next;
        s.hasDest = true;
        s.destX = p.getX() + 0.5D;
        s.destY = p.getY();
        s.destZ = p.getZ() + 0.5D;
        s.destVersion++;
        s.destUntil = now + 900L;
        s.nextThink = now + 20L;
    }

    /**
     * Точка на уровне дороги: сначала по высоте земли Ground Zero, затем по высоте самого роя (он стоит на улице).
     * Окно узкое и точка под открытым небом, поэтому крыши, этажи и интерьеры не подходят.
     */
    private BlockPos roadPoint(ServerLevel level, int x, int z, int leaderY) {
        int up = MAConfig.ROAD_Y_TOLERANCE.get();
        boolean sky = MAConfig.ROAD_REQUIRE_SKY.get();
        int ground = GroundZeroCompat.surfaceY(level, x, z);
        BlockPos p = null;
        if (ground != Integer.MIN_VALUE) p = Standable.findRoad(level, x, ground + 1, z, up, 2, sky);
        if (p == null) p = Standable.findRoad(level, x, leaderY, z, up, 4, sky);
        return p;
    }

    private static double dist2(double ax, double az, double bx, double bz) {
        double dx = ax - bx;
        double dz = az - bz;
        return dx * dx + dz * dz;
    }
}
