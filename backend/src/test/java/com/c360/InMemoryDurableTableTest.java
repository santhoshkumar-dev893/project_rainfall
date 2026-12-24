package com.c360;

import com.c360.durable.DurableTable;

/** The in-memory stand-in must itself keep the contract, or the tests built on it prove nothing. */
class InMemoryDurableTableTest extends DurableTableContract {
    @Override protected DurableTable table() { return new InMemoryDurableTable(); }
}
