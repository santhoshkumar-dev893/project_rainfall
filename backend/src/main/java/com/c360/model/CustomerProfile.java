package com.c360.model;

import java.util.List;

public record CustomerProfile(
        String id, String displayName, String organisation, String segment,
        String email, String phone,
        String industry, String owner,     // set for company customers only
        List<ProfileField> fields) {       // additive: the customer record's other fields; empty when none can be shown

    public CustomerProfile {
        fields = fields == null ? List.of() : List.copyOf(fields);
    }

    public CustomerProfile(String id, String displayName, String organisation, String segment, String email, String phone,
                           String industry, String owner) {
        this(id, displayName, organisation, segment, email, phone, industry, owner, List.of());
    }

    public CustomerProfile(String id, String displayName, String organisation, String segment, String email, String phone) {
        this(id, displayName, organisation, segment, email, phone, null, null);
    }
}
