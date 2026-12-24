package com.c360;

import com.c360.durable.DurableTable;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * What every {@link DurableTable} must do. The real Catalyst table must be run through this same suite (see
 * docs/STORAGE.md) before anything depends on it, so a condition that behaves differently from what the config store
 * relies on shows up here and not as a lost publish in production. The in-memory fake is atomic by construction: it
 * proves the store logic only, not the live table's atomicity.
 */
public abstract class DurableTableContract {
    protected abstract DurableTable table();

    @Test
    void anAbsentItemReadsAsEmptyAndRevisionZeroCreatesIt() {
        var t = table();
        assertThat(t.get("t1", "a")).isEmpty();
        assertThat(t.putIfRev("t1", "a", 0, "{\"x\":1}")).isTrue();
        var got = t.get("t1", "a").orElseThrow();
        assertThat(got.json()).isEqualTo("{\"x\":1}");
        assertThat(got.rev()).isEqualTo(1);
    }

    @Test
    void createOnlyNeverOverwrites() {
        var t = table();
        assertThat(t.putIfRev("t1", "a", 0, "first")).isTrue();
        assertThat(t.putIfRev("t1", "a", 0, "second")).isFalse();
        assertThat(t.get("t1", "a").orElseThrow().json()).isEqualTo("first");
    }

    @Test
    void aWriteLandsOnlyWhenTheRevisionMatchesAndMovesItUp() {
        var t = table();
        t.putIfRev("t1", "a", 0, "v1");
        assertThat(t.putIfRev("t1", "a", 5, "nope")).isFalse();
        assertThat(t.putIfRev("t1", "a", 1, "v2")).isTrue();
        assertThat(t.putIfRev("t1", "a", 1, "stale")).isFalse();
        var got = t.get("t1", "a").orElseThrow();
        assertThat(got.json()).isEqualTo("v2");
        assertThat(got.rev()).isEqualTo(2);
    }

    @Test
    void itemsOfOneKeyNeverShowUnderAnother() {
        var t = table();
        t.putIfRev("t1", "a", 0, "one");
        t.putIfRev("t2", "a", 0, "two");
        assertThat(t.get("t1", "a").orElseThrow().json()).isEqualTo("one");
        assertThat(t.get("t2", "a").orElseThrow().json()).isEqualTo("two");
        assertThat(t.get("t1", "b")).isEmpty();
    }

    @Test
    void queryReturnsTheNewestFirstWithinOnePrefixAndLimit() {
        var t = table();
        for (var k : new String[] {"audit:003", "audit:001", "audit:002", "ver:001"}) t.putIfRev("t1", k, 0, k);
        t.putIfRev("t2", "audit:999", 0, "other tenant");
        var all = t.queryDesc("t1", "audit:", 10);
        assertThat(all).extracting(DurableTable.Item::sk).containsExactly("audit:003", "audit:002", "audit:001");
        assertThat(t.queryDesc("t1", "audit:", 2)).extracting(DurableTable.Item::sk).containsExactly("audit:003", "audit:002");
        assertThat(t.queryDesc("t1", "nothing:", 5)).isEmpty();
    }

    @Test
    void twoCreatorsOfTheSameItemExactlyOneWins() throws Exception {
        var t = table();
        for (int round = 0; round < 30; round++) {
            var key = "k" + round;
            var barrier = new CyclicBarrier(2);
            var pool = Executors.newFixedThreadPool(2);
            var wins = new AtomicInteger();
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 2; i++) {
                int me = i;
                futures.add(pool.submit(() -> { barrier.await(); if (t.putIfRev("race", key, 0, "w" + me)) wins.incrementAndGet(); return null; }));
            }
            for (var f : futures) f.get();
            pool.shutdown();
            assertThat(wins.get()).as("round " + round).isEqualTo(1);
        }
    }

    @Test
    void manyWritersRetryingOnARevisionNeverLoseAnUpdate() throws Exception {
        var t = table();
        t.putIfRev("t1", "counter", 0, "0");
        int writers = 6, each = 10;
        var pool = Executors.newFixedThreadPool(writers);
        var futures = new ArrayList<Future<?>>();
        for (int w = 0; w < writers; w++) {
            futures.add(pool.submit(() -> {
                for (int i = 0; i < each; i++) {
                    while (true) {
                        var cur = t.get("t1", "counter").orElseThrow();
                        if (t.putIfRev("t1", "counter", cur.rev(), String.valueOf(Integer.parseInt(cur.json()) + 1))) break;
                    }
                }
                return null;
            }));
        }
        for (var f : futures) f.get();
        pool.shutdown();
        assertThat(t.get("t1", "counter").orElseThrow().json()).isEqualTo(String.valueOf(writers * each));
    }
}
