package com.c360;

import com.c360.pack.ConfigStore;
import com.c360.pack.InMemoryConfigStore;

/** The reference behaviour the durable store has to match. */
class InMemoryConfigStoreContractTest extends ConfigStoreContract {
    @Override protected ConfigStore store() { return new InMemoryConfigStore(1000); }
}
