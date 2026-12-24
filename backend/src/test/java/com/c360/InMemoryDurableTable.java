package com.c360;

import com.c360.durable.DurableTable;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListMap;

/** A stand-in for the database in tests: the same contract a real table must keep, held in memory. */
public class InMemoryDurableTable implements DurableTable {
    private final ConcurrentSkipListMap<String, Item> items = new ConcurrentSkipListMap<>();

    private static String key(String pk, String sk) { return pk + "\u0000" + sk; }

    @Override public Optional<Item> get(String pk, String sk) { return Optional.ofNullable(items.get(key(pk, sk))); }

    @Override public synchronized boolean putIfRev(String pk, String sk, long expectedRev, String json) {
        var cur = items.get(key(pk, sk));
        if ((cur == null ? 0 : cur.rev()) != expectedRev) return false;
        items.put(key(pk, sk), new Item(pk, sk, expectedRev + 1, json));
        return true;
    }

    @Override public synchronized List<Item> queryDesc(String pk, String skPrefix, int limit) {
        var out = new ArrayList<Item>();
        for (var e : items.descendingMap().entrySet()) {
            var it = e.getValue();
            if (out.size() >= limit) break;
            if (it.pk().equals(pk) && it.sk().startsWith(skPrefix)) out.add(it);
        }
        return out;
    }
}
