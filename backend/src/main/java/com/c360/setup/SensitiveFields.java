package com.c360.setup;

import com.c360.setup.OrgSchema.FieldMeta;
import java.util.Set;

/** Which fields the scan always masks: the ones Zoho marks as masked and the ones named like an identifier. */
public final class SensitiveFields {
    private SensitiveFields() {}

    private static final Set<String> SENSITIVE = Set.of("account number", "account no", "policy number", "policy no",
            "card number", "pan", "aadhaar", "aadhar", "passport", "ssn", "date of birth", "dob", "mobile", "phone",
            "iban", "swift code", "bank account", "routing number", "sort code", "tax id", "tax number", "salary", "cvv",
            "credit card", "debit card", "card no", "national id", "social security", "driving licence", "driving license",
            "driver license", "voter id", "licence", "license", "cvc", "ifsc", "national insurance", "salaries");

    /** One pattern per term, built once. A plural ("bank accounts", "tax ids") counts as the same word. */
    private static final java.util.List<java.util.regex.Pattern> PATTERNS = SENSITIVE.stream()
            .map(s -> java.util.regex.Pattern.compile("\\b" + s + "(?:e?s)?\\b")).toList();

    /** True when a field's name (api name or label) is, or contains as a word, an identifier such as an account number. */
    static boolean sensitiveName(FieldMeta f) {
        var words = f.words();
        return PATTERNS.stream().anyMatch(p -> p.matcher(words).find());
    }

    /** True when the scan masks this field: Zoho masks it, it holds an email or phone, or its name is sensitive. */
    public static boolean alwaysMasked(FieldMeta f) {
        return f.masked() || "email".equalsIgnoreCase(f.dataType()) || "phone".equalsIgnoreCase(f.dataType()) || sensitiveName(f);
    }
}
