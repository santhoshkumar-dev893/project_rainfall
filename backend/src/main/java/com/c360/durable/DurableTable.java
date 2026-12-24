package com.c360.durable;

import java.util.List;
import java.util.Optional;

/**
 * The only thing the durable config store needs from a database: items under (pk, sk), each carrying a revision
 * that moves up by one on every write. Every write is conditional on that revision, which is what makes publish
 * safe when two admins act at once (create-only is expectedRev 0). A Catalyst NoSQL adapter should map these three
 * calls to its conditional insert and update, if the table can (docs/STORAGE.md lists what is unproven).
 * {@code DurableTableContract} in the tests is the suite it must pass. An adapter must throw on an I/O failure:
 * putIfRev returning false means only "the revision did not match", and callers treat it that way.
 */
public interface DurableTable {
    /** json is the document; rev is 1 after the first write and grows by one with each later write. */
    record Item(String pk, String sk, long rev, String json) {}

    Optional<Item> get(String pk, String sk);

    /**
     * Writes json only if the stored revision is expectedRev (0 means the item must not exist yet), and sets the
     * revision to expectedRev + 1. Returns false, and writes nothing, when the revision is anything else. Of any
     * number of concurrent calls with the same expectedRev exactly one returns true.
     */
    boolean putIfRev(String pk, String sk, long expectedRev, String json);

    /** Items of one pk whose sk starts with skPrefix, highest sk first, at most limit of them. */
    List<Item> queryDesc(String pk, String skPrefix, int limit);
}
