package com.c360;

import com.c360.durable.DurableConfigStore;
import com.c360.pack.ConfigStore;

/** The durable store over the in-memory table: same behaviour as the in-memory store. */
class DurableConfigStoreContractTest extends ConfigStoreContract {
    @Override protected ConfigStore store() { return new DurableConfigStore(new InMemoryDurableTable()); }
}
