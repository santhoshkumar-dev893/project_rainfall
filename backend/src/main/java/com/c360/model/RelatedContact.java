package com.c360.model;

/** A person under a company customer. Values are already masked, ready to display. */
public record RelatedContact(String id, String name, String role, String email, String phone) {}
