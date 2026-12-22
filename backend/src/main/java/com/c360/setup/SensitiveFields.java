package com.c360.setup;

import com.c360.setup.OrgSchema.FieldMeta;
import java.util.Set;

/** Which fields the scan always masks: the ones Zoho marks as masked and the ones named like an identifier. */
public final class SensitiveFields {
    private SensitiveFields() {}

    private static final Set<String> SENSITIVE = Set.of("account number", "account no", "policy number", "policy no",
            "card number", "pan", "aadhaar", "aadhar", "passport", "ssn", "date of birth", "dob", "mobile", "phone");

    /** True when a field's name (api name or label) is, or contains as a word, an identifier such as an account number. */
    static boolean sensitiveName(FieldMeta f) {
        return SENSITIVE.stream().anyMatch(s -> f.words().matches(".*\\b" + s + "\\b.*"));
    }

    /** True when the scan masks this field: Zoho masks it, it holds an email or phone, or its name is sensitive. */
    public static boolean alwaysMasked(FieldMeta f) {
        return f.masked() || "email".equalsIgnoreCase(f.dataType()) || "phone".equalsIgnoreCase(f.dataType()) || sensitiveName(f);
    }
}
