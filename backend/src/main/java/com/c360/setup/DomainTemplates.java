package com.c360.setup;

import com.c360.setup.OrgSchema.FieldMeta;
import com.c360.setup.OrgSchema.ModuleMeta;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The banking and insurance vocabularies, as data. A concept matches an org's module by the words in its name
 * and by the names and types of its fields, so custom module names work and no module is required. A concept only
 * decides ordering, whether the source starts switched on and which fields to prefer; the admin confirms.
 * Every other domain has no concepts and stays generic.
 */
final class DomainTemplates {
    private DomainTemplates() {}

    private enum Kind { ANY, MONEY, DATE }

    /** A field-name pattern that points at a concept, when the field also has a fitting type. */
    private record Hint(Pattern words, Kind kind) {}

    /**
     * strong names identify the concept on their own; weak names need field support. value and ref list field
     * words in order of preference. When distinct is not empty, a module whose name does not match needs one of
     * those hints: the other fields may only be cross-references to this concept's records.
     */
    record Concept(String id, String label, boolean onByDefault, List<String> strong, List<String> weak,
                   List<Hint> hints, List<Hint> distinct, List<String> value, List<String> ref) {}

    /**
     * concept is null when nothing matched confidently; guess then holds the closest weak match, if any, and
     * tied the others that matched equally well. startsOff is set when a tie strong enough to count includes a
     * concept that starts switched off, so a tie never switches on what a clear match would not.
     */
    record Match(Concept concept, Concept guess, List<Concept> tied, boolean startsOff) {}

    /** total is name plus field hints; on an equal total the name decides. */
    private record Score(int total, int name) implements Comparable<Score> {
        @Override public int compareTo(Score o) { return total != o.total ? Integer.compare(total, o.total) : Integer.compare(name, o.name); }
    }

    private static final int STRONG = 3;
    private static final int WEAK = 1;
    /** Below this a match is a guess. A strong name reaches it alone; fields alone need three hints. */
    private static final int CONFIDENT = 3;

    private static final Map<String, List<Concept>> TEMPLATES = Map.of(
            "banking", List.of(
                    new Concept("accounts", "Accounts", true,
                            List.of("bank accounts?", "savings", "current accounts?", "casa"), List.of("accounts?"),
                            List.of(hint("ifsc", Kind.ANY), hint("account (number|no)", Kind.ANY), hint("minimum balance", Kind.MONEY),
                                    hint("account type", Kind.ANY)),
                            List.of(),
                            List.of("(current|available) balance", "balance"), List.of("account (number|no)")),
                    new Concept("loans", "Loans", true,
                            List.of("loans?", "lending", "mortgages?", "credit facilit(y|ies)"), List.of("facilit(y|ies)"),
                            List.of(hint("emi", Kind.MONEY), hint("outstanding", Kind.MONEY), hint("sanctioned", Kind.MONEY),
                                    hint("tenure", Kind.ANY), hint("interest rate", Kind.ANY), hint("disburse(d|ment)", Kind.ANY)),
                            List.of(),
                            List.of("outstanding", "(current|available) balance", "balance", "sanctioned", "amount"), List.of("loan (account )?(number|no)", "account (number|no)")),
                    new Concept("cards", "Cards", true,
                            List.of("(credit |debit )?cards?"), List.of(),
                            List.of(hint("card (number|no)", Kind.ANY), hint("credit limit", Kind.MONEY), hint("card type", Kind.ANY),
                                    hint("billing cycle", Kind.ANY)),
                            List.of(),
                            List.of("outstanding", "(current|available) balance", "balance", "limit"), List.of("card (number|no)")),
                    new Concept("deposits", "Deposits", true,
                            List.of("deposits?"), List.of("fd"),
                            List.of(hint("maturity", Kind.ANY), hint("deposit amount", Kind.MONEY), hint("interest rate", Kind.ANY),
                                    hint("tenure", Kind.ANY)),
                            List.of(),
                            List.of("(current|available) balance", "balance", "deposit amount", "maturity", "amount"), List.of("(deposit|fd|account) (number|no)")),
                    new Concept("applications", "Applications", false,
                            List.of("applications?"), List.of(),
                            List.of(hint("applied", Kind.ANY), hint("requested amount", Kind.MONEY), hint("applicant", Kind.ANY)),
                            List.of(),
                            List.of("requested", "applied", "amount"), List.of("application (number|no|id)"))),
            "insurance", List.of(
                    new Concept("policies", "Policies", true,
                            List.of("polic(y|ies)", "insurance covers?"), List.of("covers?", "plans?"),
                            // Life policies carry a sum assured, motor, health and property policies a sum insured.
                            List.of(hint("sum assured", Kind.MONEY), hint("sum insured", Kind.MONEY), hint("premium", Kind.MONEY),
                                    hint("policy (number|no)", Kind.ANY), hint("nominee", Kind.ANY), hint("(?<!sum )insured", Kind.ANY)),
                            List.of(hint("sum assured", Kind.MONEY), hint("sum insured", Kind.MONEY), hint("nominee", Kind.ANY)),
                            List.of("premium", "sum (assured|insured)", "amount"), List.of("policy (number|no)")),
                    new Concept("claims", "Claims", true,
                            List.of("claims?"), List.of(),
                            List.of(hint("claim amount", Kind.MONEY), hint("claim (number|no)", Kind.ANY), hint("settle(d|ment)", Kind.ANY),
                                    hint("incident", Kind.ANY)),
                            List.of(),
                            List.of("claim amount", "approved", "settle(d|ment)", "amount"), List.of("claim (number|no)")),
                    new Concept("premiums", "Premiums", false,
                            List.of("premiums?"), List.of(),
                            List.of(hint("due date", Kind.DATE), hint("payment date", Kind.DATE), hint("paid", Kind.ANY),
                                    hint("instal?lment", Kind.ANY)),
                            List.of(),
                            List.of("premium", "paid", "due", "amount"), List.of("receipt (number|no)", "policy (number|no)")),
                    new Concept("renewals", "Renewals", true,
                            List.of("renewals?"), List.of(),
                            List.of(hint("renewal date", Kind.DATE), hint("expiry", Kind.DATE), hint("renewal premium", Kind.MONEY)),
                            List.of(),
                            List.of("renewal premium", "premium", "amount"), List.of("policy (number|no)"))));

    private static Hint hint(String words, Kind kind) { return new Hint(word(words), kind); }

    private static Pattern word(String words) { return Pattern.compile("\\b(?:" + words + ")\\b"); }

    static Match match(String domain, ModuleMeta m) {
        Concept best = null;
        var tied = new ArrayList<Concept>();
        var bestScore = new Score(0, 0);
        for (var c : TEMPLATES.getOrDefault(domain, List.of())) {
            var score = score(c, m);
            int cmp = score.compareTo(bestScore);
            if (cmp > 0) { best = c; bestScore = score; tied.clear(); }
            else if (cmp == 0 && best != null) tied.add(c);
        }
        // An even tie is ambiguous, so it is not a match either.
        boolean strongEnough = bestScore.total() >= CONFIDENT;
        boolean confident = strongEnough && tied.isEmpty();
        boolean startsOff = strongEnough && !tied.isEmpty()
                && (!best.onByDefault() || tied.stream().anyMatch(c -> !c.onByDefault()));
        return new Match(confident ? best : null, confident ? null : best, List.copyOf(tied), startsOff);
    }

    private static Score score(Concept c, ModuleMeta m) {
        var names = names(m);
        int name = Math.max(nameScore(c.strong(), names, STRONG), nameScore(c.weak(), names, WEAK));
        if (name == 0 && !c.distinct().isEmpty() && c.distinct().stream().noneMatch(h -> found(h, m))) return new Score(0, 0);
        return new Score(name + (int) c.hints().stream().filter(h -> found(h, m)).count(), name);
    }

    private static boolean found(Hint h, ModuleMeta m) {
        return m.fields().stream().anyMatch(f -> fits(h.kind(), f) && h.words().matcher(f.words()).find());
    }

    private static List<String> names(ModuleMeta m) {
        var label = m.label() == null ? "" : m.label();
        return List.of(m.apiName().replace('_', ' ').toLowerCase(), label.replace('_', ' ').toLowerCase());
    }

    private static int nameScore(List<String> words, List<String> names, int weight) {
        int score = 0;
        for (var w : words) {
            for (var n : names) {
                if (!word(w).matcher(n).find()) continue;
                // The last word says what the record is: "Policy Renewals" are renewals, "Loan Applications" applications.
                score = Math.max(score, n.matches(".*\\b(?:" + w + ")$") ? weight + 1 : weight);
            }
        }
        return score;
    }

    private static boolean fits(Kind kind, FieldMeta f) {
        var type = f.dataType() == null ? "" : f.dataType().toLowerCase();
        return switch (kind) {
            case ANY -> true;
            case MONEY -> "currency".equals(type);
            case DATE -> "date".equals(type) || "datetime".equals(type);
        };
    }

    static Concept concept(String id) {
        return TEMPLATES.values().stream().flatMap(List::stream).filter(c -> c.id().equals(id)).findFirst().orElse(null);
    }

    static boolean onByDefault(String id) {
        var c = concept(id);
        return c == null || c.onByDefault();
    }

    static String label(String id) {
        var c = concept(id);
        return c == null ? null : c.label();
    }

    /** Template order; generic sources come last. */
    static int order(String domain, String id) {
        var list = TEMPLATES.getOrDefault(domain, List.of());
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id().equals(id)) return i;
        }
        return list.size();
    }
}
