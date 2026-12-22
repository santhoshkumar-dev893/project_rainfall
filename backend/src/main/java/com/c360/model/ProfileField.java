package com.c360.model;

/**
 * One field of the customer's own CRM record, ready to display. The engine decides which fields exist (from the
 * CRM's field list) and masks on the server, so the widget never sees a masked value.
 *
 * <p>key is the CRM field's API name. type is one of text, textarea, email, phone, url, picklist, lookup, date,
 * datetime, number, currency, boolean. group is contact, address, dates or details. When masked is true the value
 * is a masked text (for example "****1234") or null when even a part of it would show too much (dates, numbers).
 */
public record ProfileField(String key, String label, String value, String group, String type, boolean masked) {}
