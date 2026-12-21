package com.c360.model;

public record CustomerProfile(
        String id, String displayName, String organisation, String segment,
        String email, String phone,
        String industry, String owner) {   // set for company customers only

    public CustomerProfile(String id, String displayName, String organisation, String segment, String email, String phone) {
        this(id, displayName, organisation, segment, email, phone, null, null);
    }
}
