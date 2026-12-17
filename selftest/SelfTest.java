import dev.machineawareness.core.Role;
import dev.machineawareness.core.SignalMap;
import dev.machineawareness.core.Swarm;
import dev.machineawareness.world.StreetGraph;

import java.util.Random;
import java.util.UUID;

/** Запуск: см. selftest/run.sh. Проверяет только логику без Minecraft. */
public final class SelfTest {
    private static int checks;

    public static void main(String[] args) {
        signalMap();
        streetGraph();
        cordon();
        swarmFormation();
        swarmStuck();
        claims();
        System.out.println("OK: " + checks + " проверок пройдено");
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError("ПРОВАЛ: " + message);
    }

    private static void signalMap() {
        SignalMap map = new SignalMap();

        // Слияние: близкие однотипные сигналы дают одну запись и продлевают жизнь.
        SignalMap.Entry a = map.emit(SignalMap.Type.SOUND, 0, 64, 0, 40, 0.5, 100, 240);
        SignalMap.Entry b = map.emit(SignalMap.Type.SOUND, 3, 64, 3, 40, 0.8, 150, 240);
        check(a == b, "близкие звуки сливаются в одну запись");
        check(map.size() == 1, "после слияния одна запись");
        check(b.strength == 0.8, "сила берётся максимальная");
        check(b.expires == 390, "время жизни продлевается");

        // Разные типы не сливаются.
        map.emit(SignalMap.Type.LIGHT, 1, 64, 1, 40, 0.5, 150, 240);
        check(map.size() == 2, "свет и звук раздельны");

        // Выбор: ближний и сильный выигрывает у дальнего слабого.
        SignalMap m2 = new SignalMap();
        m2.emit(SignalMap.Type.SOUND, 10, 64, 0, 40, 0.5, 0, 240);
        SignalMap.Entry near = m2.emit(SignalMap.Type.LIGHT, 5, 64, 0, 40, 0.9, 0, 240);
        check(m2.strongest(0, 0, 96, 10, null) == near, "выбирается самый заметный сигнал");

        // Слух слушателя ограничивает дальность.
        check(m2.strongest(0, 0, 3, 10, null) == null, "за пределом слуха сигнал не слышен");
        // Радиус самого сигнала тоже.
        check(m2.strongest(100, 0, 500, 10, null) == null, "за пределом радиуса сигнала он не заметен");

        // Фильтр.
        check(m2.strongest(0, 0, 96, 10, e -> e.type == SignalMap.Type.SOUND).type == SignalMap.Type.SOUND,
            "фильтр по типу работает");

        // Истечение и consume.
        check(m2.strongest(0, 0, 96, 240, null) == null, "истёкший сигнал игнорируется");
        m2.prune(240);
        check(m2.size() == 0, "prune удаляет истёкшие");
        SignalMap m3 = new SignalMap();
        SignalMap.Entry e = m3.emit(SignalMap.Type.SIGHT, 0, 0, 0, 20, 1.0, 0, 100);
        m3.consume(e.id);
        check(m3.size() == 0, "consume удаляет запись");

        // Ёмкость ограничена, слабые вытесняются, сильные остаются.
        SignalMap m4 = new SignalMap();
        SignalMap.Entry strong = m4.emit(SignalMap.Type.SOUND, 0, 0, 0, 50, 1.0, 0, 1000);
        for (int i = 1; i <= 400; i++) {
            m4.emit(SignalMap.Type.SOUND, i * 20.0, 0, 0, 50, 0.1, 0, 1000);
        }
        check(m4.size() <= 128, "ёмкость не превышена: " + m4.size());
        check(m4.strongest(0, 0, 50, 1, null) == strong, "сильный сигнал не вытеснен слабыми");
    }

    private static StreetGraph.Lines lines(int kMin, int kMax, int period, int offset, int avenueEvery) {
        int n = kMax - kMin + 1;
        int[] pos = new int[n];
        int[] half = new int[n];
        boolean[] avenue = new boolean[n];
        for (int k = kMin; k <= kMax; k++) {
            pos[k - kMin] = offset + k * period;
            half[k - kMin] = 5;
            avenue[k - kMin] = Math.floorMod(k, avenueEvery) == 0;
        }
        return new StreetGraph.Lines(kMin, pos, half, avenue);
    }

    private static void streetGraph() {
        StreetGraph.Lines ax = lines(-8, 8, 48, 0, 4);
        StreetGraph.Lines az = lines(-8, 8, 48, 0, 4);
        StreetGraph g = new StreetGraph(ax, az, 0, 0, 200);

        check(g.nodeCount() > 20, "в районе есть узлы: " + g.nodeCount());
        long n0 = g.nearestNode(3, -2);
        check(n0 >= 0, "ближайший узел найден");
        check(g.nodeX(n0) == 0 && g.nodeZ(n0) == 0, "ближайший узел к (3,-2) это перекрёсток (0,0)");
        check(g.isAvenueNode(n0), "перекрёсток k=0 лежит на авеню");

        // Соседство симметрично, узлы вне радиуса не попадают в граф.
        long[] nb = new long[4];
        long[] back = new long[4];
        int edges = 0;
        for (int i = 0; i < ax.size(); i++) {
            for (int j = 0; j < az.size(); j++) {
                long node = StreetGraph.pack(i, j);
                if (!g.contains(node)) continue;
                int c = g.neighbors(node, nb);
                for (int k = 0; k < c; k++) {
                    check(g.contains(nb[k]), "сосед существует");
                    int cb = g.neighbors(nb[k], back);
                    boolean found = false;
                    for (int m = 0; m < cb; m++) if (back[m] == node) found = true;
                    check(found, "соседство симметрично");
                    edges++;
                }
            }
        }
        check(edges > 0, "рёбра есть");
        check(!g.contains(StreetGraph.pack(0, 0)), "угловой узел (-8,-8)*48 вне радиуса");

        // Случайный обход: не выходит за граф и не разворачивается, когда есть куда идти.
        Random random = new Random(42);
        long cur = n0;
        long prev = -1L;
        int reversals = 0;
        int forced = 0;
        for (int step = 0; step < 20000; step++) {
            long next = g.nextPatrolNode(cur, prev, random::nextInt, n -> true);
            check(next >= 0, "обход не застревает");
            check(g.contains(next), "обход остаётся в графе");
            if (next == prev) {
                reversals++;
                int c = g.neighbors(cur, nb);
                if (c == 1) forced++;
            }
            prev = cur;
            cur = next;
        }
        check(reversals == forced, "разворот допускается только в тупике: " + reversals + " vs " + forced);

        // Авеню посещаются чаще боковых улиц.
        Random r2 = new Random(7);
        int onAvenue = 0;
        int total = 0;
        cur = n0;
        prev = -1L;
        for (int step = 0; step < 20000; step++) {
            long next = g.nextPatrolNode(cur, prev, r2::nextInt, n -> true);
            prev = cur;
            cur = next;
            total++;
            if (g.isAvenueNode(cur)) onAvenue++;
        }
        double share = onAvenue / (double) total;
        check(share > 0.40, "авеню предпочтительнее, доля=" + share);

        // Фильтр allowed: запрещённый узел никогда не выбирается.
        long banned = StreetGraph.pack(StreetGraph.unpackI(n0) + 1, StreetGraph.unpackJ(n0));
        Random r3 = new Random(1);
        for (int step = 0; step < 2000; step++) {
            long next = g.nextPatrolNode(n0, -1L, r3::nextInt, n -> n != banned);
            check(next != banned, "запрещённый узел не выбирается");
        }

        // Полная изоляция узла даёт -1.
        check(g.nextPatrolNode(n0, -1L, r3::nextInt, n -> false) == -1L, "если идти некуда, возвращается -1");

        // Пустой район.
        StreetGraph empty = new StreetGraph(ax, az, 5000, 5000, 10);
        check(empty.nodeCount() == 0 && empty.nearestNode(0, 0) == -1L, "пустой район не ломается");
    }

    private static void cordon() {
        StreetGraph g = new StreetGraph(lines(-8, 8, 48, 0, 4), lines(-8, 8, 48, 0, 4), 0, 0, 200);
        long center = g.nearestNode(0, 0);
        java.util.Set<Long> seen = new java.util.HashSet<>();
        for (int salt = 0; salt < 5; salt++) seen.add(g.cordonNode(center, salt, n -> true));
        check(seen.size() == 5, "5 роёв получают 5 разных узлов перехвата: " + seen.size());
        check(g.cordonNode(center, -7, n -> true) >= 0, "отрицательный salt не ломает выбор");
        long banned = g.cordonNode(center, 1, n -> true);
        for (int salt = 0; salt < 20; salt++) {
            check(g.cordonNode(center, salt, n -> n != banned) != banned, "запрещённый узел перехвата не выбирается");
        }
        check(g.cordonNode(center, 3, n -> false) == -1L, "если некуда, возвращается -1");
    }

    private static UUID uuid(int n) {
        return new UUID(0L, n);
    }

    private static void swarmFormation() {
        Swarm s = new Swarm();
        s.addMember(uuid(1), Role.GUARD);
        s.addMember(uuid(2), Role.COMMAND);
        s.addMember(uuid(3), Role.VANGUARD);
        s.addMember(uuid(4), Role.REAR);
        s.addMember(uuid(5), Role.GUARD);
        s.addMember(uuid(6), Role.GUARD);
        s.electLeader();
        check(s.leader.equals(uuid(2)), "командир ведёт, даже если его UUID не минимальный");

        // Командир погиб: лидером становится охрана с меньшим UUID, а не скаут и не тыл.
        s.removeMember(uuid(2));
        s.electLeader();
        check(s.leader.equals(uuid(1)), "без командира ведёт охрана с меньшим UUID");

        // Строй при курсе по +X: вперёд это +X, вбок это +Z.
        s.setHeading(10, 0);
        double[] scout = s.slotOffset(uuid(3));
        check(scout[0] > 10, "авангард впереди лидера: " + scout[0]);
        double[] g5 = s.slotOffset(uuid(5));
        double[] g6 = s.slotOffset(uuid(6));
        check(g5[0] < 0 && g6[0] < 0, "охрана позади лидера");
        check(g5[1] * g6[1] < 0, "охрана парой на разных флангах");
        double[] rear = s.slotOffset(uuid(4));
        check(rear[0] < Math.min(g5[0], g6[0]), "тыл дальше охраны");
        check(s.slotOffset(uuid(1))[0] == 0 && s.slotOffset(uuid(1))[1] == 0, "лидер в нуле строя");

        double[] world = s.slotWorld(uuid(3), 100, 200);
        check(world[0] > 110 && Math.abs(world[1] - 200) < 4.1, "скаут при курсе +X: x больше, z почти прежний");

        // Колонна поворачивает вместе с курсом: при курсе по +Z "вперёд" это +Z.
        s.setHeading(0, 10);
        double[] turned = s.slotWorld(uuid(3), 100, 200);
        check(turned[1] > 210 && Math.abs(turned[0] - 100) < 4.1, "при курсе +Z скаут впереди по Z");

        // Короткий вектор курс не меняет (лидер стоит на месте).
        s.setHeading(0.5, 0.5);
        double[] same = s.slotWorld(uuid(3), 100, 200);
        check(same[0] == turned[0] && same[1] == turned[1], "малое смещение не сбивает курс");
    }

    private static void swarmStuck() {
        Swarm s = new Swarm();
        s.addMember(uuid(1), Role.GUARD);
        s.electLeader();

        // Патруль: узел назначения блокируется, последний достигнутый нет.
        s.node = 11L;
        s.targetNode = 22L;
        s.hasDest = true;
        s.reportStuck(100);
        s.reportStuck(100);
        check(!s.isBlocked(22L, 100), "после двух сообщений завала ещё нет");
        s.reportStuck(100);
        check(s.isBlocked(22L, 101), "после трёх блокируется узел назначения");
        check(!s.isBlocked(11L, 101), "достигнутый узел не блокируется");
        check(s.targetNode == -1L && !s.hasDest, "цель сброшена");
        check(s.node == 11L, "последний достигнутый узел сохранён");
        check(!s.isBlocked(22L, 6200), "блокировка истекает");

        // Расследование: застревание прерывает его и не блокирует патрульные узлы.
        Swarm t = new Swarm();
        t.addMember(uuid(1), Role.GUARD);
        t.node = 5L;
        t.targetNode = -1L;
        t.state = Swarm.State.INVESTIGATE;
        t.reportStuck(50);
        t.reportStuck(50);
        t.reportStuck(50);
        check(t.abortInvestigation, "застревание при расследовании прерывает его");
        check(t.blockedCount() == 0, "патрульные узлы при этом не блокируются");

        // Игнор сигнала.
        t.ignore(77L, 500);
        check(t.isIgnored(77L, 400) && !t.isIgnored(77L, 500), "игнор сигнала истекает вовремя");
    }

    private static void claims() {
        SignalMap map = new SignalMap();
        SignalMap.Entry alert = map.emit(SignalMap.Type.ALERT, 10, 64, 10, 120, 1.0, 0, 400);
        check(alert.type == SignalMap.Type.ALERT, "тип ALERT поддерживается");
        // Рой, который не идёт к занятому сигналу: фильтр по заявкам.
        alert.claims = 3;
        check(map.strongest(0, 0, 96, 1, e -> e.claims < 3) == null, "занятый сигнал отфильтрован");
        alert.claims = 1;
        check(map.strongest(0, 0, 96, 1, e -> e.claims < 3) == alert, "свободный сигнал доступен");
        // Тревога заметнее обычного звука на том же расстоянии.
        SignalMap.Entry sound = map.emit(SignalMap.Type.SOUND, 12, 64, 12, 120, 0.5, 0, 400);
        check(map.strongest(0, 0, 96, 1, null) == alert, "тревога сильнее звука");
        check(sound != alert, "звук и тревога не сливаются");
    }
}
