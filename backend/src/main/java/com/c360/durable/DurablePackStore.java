package com.c360.durable;

import com.c360.pack.ConfigHead;
import com.c360.pack.ConfigStore;
import com.c360.pack.ConfigVersion;
import com.c360.pack.DomainPack;
import com.c360.pack.DraftState;
import com.c360.pack.PackStore;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link PackStore} over a {@link DurableConfigStore}: the live pack is the active version, the proposal is the
 * draft's generated pack. A proposal saved without a draft (the legacy scan path) stays in memory only, as before.
 */
public class DurablePackStore implements PackStore {
    private final DurableConfigStore config;
    private final Map<String, DomainPack> proposals = new ConcurrentHashMap<>();

    public DurablePackStore(DurableConfigStore config) { this.config = config; }

    @Override public ConfigStore config() { return config; }

    @Override public Optional<DomainPack> find(String tenantId) {
        return config.head(tenantId).map(ConfigHead::activeVersion).flatMap(v -> config.version(tenantId, v)).map(ConfigVersion::pack);
    }

    @Override public Optional<DomainPack> findProposal(String tenantId) {
        return config.findDraft(tenantId).map(DraftState::generated).or(() -> Optional.ofNullable(proposals.get(tenantId)));
    }

    @Override public void clearProposal(String tenantId) { proposals.remove(tenantId); }

    /** Publishes the pack as a new active version, with no snapshot. */
    @Override public void save(DomainPack pack) {
        var tenant = pack.tenantId();
        var revision = config.head(tenant).map(ConfigHead::revision).orElse(0L);
        config.publish(tenant, revision, new ConfigStore.Publication(Instant.now(), "system", "saved directly", pack, null));
    }

    @Override public void saveProposal(DomainPack pack) { proposals.put(pack.tenantId(), pack); }
}
