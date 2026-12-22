package com.c360;

import static com.c360.FakeCrm.f;
import static com.c360.FakeCrm.lookup;
import static com.c360.FakeCrm.pick;
import static org.assertj.core.api.Assertions.assertThat;

import com.c360.config.C360Properties;
import com.c360.engine.Customer360Engine;
import com.c360.model.Customer360;
import com.c360.model.ProfileField;
import com.c360.pack.DomainPack;
import com.c360.pack.InMemoryPackStore;
import com.c360.setup.AutoMapper;
import com.c360.setup.SchemaScanner;
import com.c360.setup.SetupService;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** profile.fields: the customer record's other fields, masked on the server, capped, and absent when there is nothing to show. */
class ProfileFieldsTest {
    static final C360Properties PROPS = C360Properties.of(List.of("*"), "generic", 3);
    private final JsonMapper json = JsonMapper.builder().build();

    /** The shared org with a richer Contacts module: identifiers, dates, money and noise fields. */
    private FakeCrm org() {
        var crm = FakeCrm.withBasics();
        crm.fields.put("Contacts", List.of(
                f("Full_Name", "Contact Name", "text"), f("Email", "Email", "email"), f("Phone", "Phone", "phone"),
                lookup("Account_Name", "Account Name", "Accounts"), pick("Lead_Source", "Lead Source", "Web", "Referral"),
                f("Mailing_City", "Mailing City", "text"), f("Next_Review_Date", "Next Review Date", "date"),
                f("Date_of_Birth", "Date of Birth", "date"), f("Pan_Number", "PAN Number", "text"),
                f("Annual_Revenue", "Annual Revenue", "currency"), f("Description", "Description", "textarea"),
                f("Created_By", "Created By", "userlookup"), f("Record_Image", "Record Image", "profileimage"),
                f("Locked__s", "Locked", "boolean"), f("Modified_Time", "Modified Time", "datetime")));
        var rec = new HashMap<String, Object>();
        rec.put("Full_Name", "Asha Rao"); rec.put("Email", "asha@example.com"); rec.put("Phone", "9876543210");
        rec.put("Account_Name", Map.of("id", "A1", "name", "Rao Traders")); rec.put("Lead_Source", "Referral");
        rec.put("Mailing_City", "Chennai"); rec.put("Next_Review_Date", "2027-02-10");
        rec.put("Date_of_Birth", "1985-03-14"); rec.put("Pan_Number", "ABCDE1234F");
        rec.put("Annual_Revenue", 4500000); rec.put("Description", "Prefers calls after 5 pm");
        rec.put("Created_By", Map.of("id", "U1", "name", "Admin User")); rec.put("Record_Image", "img-token");
        rec.put("Locked__s", false); rec.put("Modified_Time", "2026-12-01T10:00:00+05:30");
        crm.records.put("Contacts/C1", rec);
        return crm;
    }

    private DomainPack approved(FakeCrm crm, String... extraMasked) {
        var store = new InMemoryPackStore();
        var setup = new SetupService(new SchemaScanner(), new AutoMapper(), store, PROPS);
        setup.scan("t", crm);
        var pack = setup.approve("t", null);
        if (extraMasked.length == 0) return pack;
        var masked = new LinkedHashSet<>(pack.maskedFields());
        masked.addAll(List.of(extraMasked));
        return new DomainPack(pack.tenantId(), pack.domain(), pack.confidence(), pack.status(), pack.customer(), pack.holdings(),
                pack.timeline(), masked, pack.layout(), pack.evidence(), pack.contacts());
    }

    private Customer360 build(DomainPack pack, FakeCrm crm) {
        return new Customer360Engine(new InMemoryPackStore(), PROPS).build(pack, "C1", crm);
    }

    private static ProfileField field(Customer360 c, String key) {
        return c.profile().fields().stream().filter(x -> x.key().equals(key)).findFirst().orElse(null);
    }

    @Test
    void listsTheRecordsOtherFieldsWithLabelTypeAndGroup() {
        var crm = org();
        var c = build(approved(crm), crm);

        assertThat(field(c, "Mailing_City")).isEqualTo(new ProfileField("Mailing_City", "Mailing City", "Chennai", "address", "text", false));
        assertThat(field(c, "Next_Review_Date")).isEqualTo(new ProfileField("Next_Review_Date", "Next Review Date", "2027-02-10", "dates", "date", false));
        assertThat(field(c, "Description")).extracting(ProfileField::type, ProfileField::value)
                .containsExactly("textarea", "Prefers calls after 5 pm");
        assertThat(field(c, "Account_Name")).extracting(ProfileField::type, ProfileField::value).containsExactly("lookup", "Rao Traders");
        // The existing header fields stay exactly as they were.
        assertThat(c.profile().displayName()).isEqualTo("Asha Rao");
        assertThat(c.profile().phone()).isEqualTo("****3210");
    }

    @Test
    void leavesOutSystemNoiseUnsupportedTypesAndBlankValues() {
        var crm = org();
        ((Map<String, Object>) crm.records.get("Contacts/C1")).put("Mailing_City", "  ");
        var c = build(approved(crm), crm);

        assertThat(c.profile().fields()).extracting(ProfileField::key)
                .doesNotContain("Created_By", "Record_Image", "Locked__s", "Modified_Time", "Mailing_City");
    }

    @Test
    void maskedTextKeepsOnlyTheLastFourAndNothingElseLeaks() throws Exception {
        var crm = org();
        var c = build(approved(crm), crm);

        assertThat(field(c, "Pan_Number")).extracting(ProfileField::value, ProfileField::masked).containsExactly("****234F", true);
        assertThat(field(c, "Email")).extracting(ProfileField::value, ProfileField::masked).containsExactly("a***@example.com", true);
        assertThat(json.writeValueAsString(c)).doesNotContain("ABCDE1234F").doesNotContain("asha@example.com").doesNotContain("9876543210");
    }

    @Test
    void aMaskedDateOrNumberIsHiddenNotShownAsItsLastCharacters() throws Exception {
        var crm = org();
        var c = build(approved(crm, "Contacts.Annual_Revenue"), crm);

        assertThat(field(c, "Date_of_Birth")).extracting(ProfileField::value, ProfileField::masked).containsExactly(null, true);
        assertThat(field(c, "Annual_Revenue")).extracting(ProfileField::value, ProfileField::masked).containsExactly(null, true);
        var out = json.writeValueAsString(c);
        assertThat(out).doesNotContain("1985").doesNotContain("03-14").doesNotContain("4500000").doesNotContain("0000");
    }

    @Test
    void theMaskFloorAppliesEvenWhenThePackDoesNotListTheField() {
        var crm = org();
        crm.fields.put("Contacts", new ArrayList<>(crm.fields.get("Contacts")));
        crm.fields.get("Contacts").add(f("Aadhaar_Number", "Aadhaar Number", "text"));
        ((Map<String, Object>) crm.records.get("Contacts/C1")).put("Aadhaar_Number", "123412341234");
        // A pack that was approved before this field existed, so its mask list lacks it.
        var c = build(approved(crm), crm);
        var older = build(withoutMasks(approved(crm)), crm);

        assertThat(field(c, "Aadhaar_Number").value()).isEqualTo("****1234");
        assertThat(field(older, "Aadhaar_Number")).extracting(ProfileField::value, ProfileField::masked).containsExactly("****1234", true);
        assertThat(field(older, "Pan_Number").value()).isEqualTo("****234F");
        assertThat(field(older, "Date_of_Birth").value()).isNull();
    }

    private static DomainPack withoutMasks(DomainPack p) {
        return new DomainPack(p.tenantId(), p.domain(), p.confidence(), p.status(), p.customer(), p.holdings(), p.timeline(),
                Set.of(), p.layout(), p.evidence(), p.contacts());
    }

    @Test
    void anAdminMaskOnAnOrdinaryFieldIsHonoured() {
        var crm = org();
        var c = build(approved(crm, "Contacts.Mailing_City"), crm);

        assertThat(field(c, "Mailing_City")).extracting(ProfileField::value, ProfileField::masked).containsExactly("****nnai", true);
    }

    @Test
    void capsTheNumberOfFieldsAndTheLengthOfEachValue() {
        var crm = org();
        var meta = new ArrayList<Map<String, Object>>();
        meta.add(f("Full_Name", "Contact Name", "text"));
        var rec = new HashMap<String, Object>(Map.of("Full_Name", "Asha Rao"));
        for (int i = 0; i < 80; i++) {
            meta.add(f("Custom_" + i, "Custom " + i, "text"));
            rec.put("Custom_" + i, "v" + i);
        }
        meta.add(f("Long_Note", "Long Note", "textarea"));
        rec.put("Long_Note", "x".repeat(900));
        crm.fields.put("Contacts", meta);
        crm.records.put("Contacts/C1", rec);
        var c = build(approved(crm), crm);

        assertThat(c.profile().fields()).hasSize(30);
        assertThat(c.profile().fields()).allSatisfy(x -> assertThat(x.value().length()).isLessThanOrEqualTo(200));
        // Zoho takes at most 50 field names per record read; the request stays under it however many fields the org has.
        assertThat(crm.recordFields.getLast().split(",")).hasSizeLessThanOrEqualTo(50);
    }

    @Test
    void aLongValueIsCutAndMarked() {
        var crm = org();
        ((Map<String, Object>) crm.records.get("Contacts/C1")).put("Description", "y".repeat(900));
        var c = build(approved(crm), crm);

        assertThat(field(c, "Description").value()).hasSize(200).endsWith("…");
    }

    @Test
    void aCompanyCustomerGetsItsOwnFields() {
        var crm = FakeCrm.withBasics();
        crm.fields.put("Accounts", List.of(f("Account_Name", "Account Name", "text"), f("Website", "Website", "website"),
                f("Billing_City", "Billing City", "text")));
        crm.records.put("Accounts/A1", Map.of("Account_Name", "Rao Textiles", "Website", "https://rao.example", "Billing_City", "Madurai"));
        var pack = approved(crm);
        var company = new DomainPack(pack.tenantId(), pack.domain(), pack.confidence(), pack.status(),
                new DomainPack.CustomerSource("Accounts", Map.of("displayName", "Account_Name")), List.of(), List.of(),
                pack.maskedFields(), pack.layout(), pack.evidence(), List.of());
        var c = new Customer360Engine(new InMemoryPackStore(), PROPS).build(company, "A1", crm);

        assertThat(c.profile().displayName()).isEqualTo("Rao Textiles");
        assertThat(field(c, "Website")).extracting(ProfileField::type, ProfileField::value, ProfileField::group)
                .containsExactly("url", "https://rao.example", "contact");
        assertThat(field(c, "Billing_City").value()).isEqualTo("Madurai");
    }

    @Test
    void addsNothingWhenTheRecordHasNoShowableFields() {
        var crm = org();
        var pack = approved(crm);
        crm.fields.put("Contacts", List.of(f("Created_By", "Created By", "userlookup"), f("Record_Image", "Record Image", "profileimage"),
                f("Locked__s", "Locked", "boolean")));
        var c = build(pack, crm);

        assertThat(c.profile().displayName()).isEqualTo("Asha Rao");
        assertThat(c.profile().fields()).isEmpty();
    }

    @Test
    void theProfileStillLoadsWhenTheFieldListCannotBeRead() {
        var crm = org();
        var pack = approved(crm);
        var broken = new FakeCrm() {
            @Override public List<Map<String, Object>> fields(String module) { throw new IllegalStateException("metadata down"); }
        };
        broken.records.putAll(crm.records);
        var c = build(pack, broken);

        assertThat(c.profile().displayName()).isEqualTo("Asha Rao");
        assertThat(c.profile().fields()).isEmpty();
    }

    @Test
    void aMaskedDateMappedToAHeaderFieldIsNotSentEvenAsItsLastCharacters() {
        var crm = org();
        var pack = approved(crm, "Contacts.Next_Review_Date");
        var map = new HashMap<>(pack.customer().fields());
        map.put("segment", "Next_Review_Date");
        var remapped = new DomainPack(pack.tenantId(), pack.domain(), pack.confidence(), pack.status(),
                new DomainPack.CustomerSource(pack.customer().module(), map), pack.holdings(), pack.timeline(), pack.maskedFields(),
                pack.layout(), pack.evidence(), pack.contacts());
        var c = build(remapped, crm);

        assertThat(c.profile().segment()).isNull();
    }

    // ---- Hiding rules, asserted on the serialized JSON ------------------------------------------------------------

    static Stream<Arguments> hiddenWhenMasked() {
        return Stream.of(
                Arguments.of("datetime", "Review_At", "2026-12-14T10:30:00+05:30", new String[] {"2026-12-14", "10:30", "12-14"}),
                Arguments.of("boolean", "Is_Vip", Boolean.TRUE, new String[] {"\"value\":\"true\""}),
                Arguments.of("textarea", "Secret_Note", "meet at 42 Elm Street", new String[] {"Elm Street", "42 Elm"}),
                Arguments.of("integer", "Credit_Score", 742, new String[] {"742"}),
                Arguments.of("date", "Joined_On", "2020-05-17", new String[] {"2020-05-17", "05-17"}));
    }

    @ParameterizedTest(name = "a masked {0} field is sent as no value")
    @MethodSource("hiddenWhenMasked")
    void aMaskedValueOfAHiddenTypeIsAbsentFromTheJson(String type, String api, Object raw, String[] probes) throws Exception {
        var crm = org();
        crm.fields.put("Contacts", new ArrayList<>(crm.fields.get("Contacts")));
        crm.fields.get("Contacts").add(f(api, api.replace('_', ' '), type));
        ((Map<String, Object>) crm.records.get("Contacts/C1")).put(api, raw);
        var c = build(approved(crm, "Contacts." + api), crm);

        assertThat(field(c, api)).extracting(ProfileField::value, ProfileField::masked).containsExactly(null, true);
        assertThat(json.writeValueAsString(c)).doesNotContain(probes);
    }

    @Test
    void aFieldMaskedByZohoItselfIsMaskedEvenWhenThePackIsSilent() throws Exception {
        var crm = org();
        var zohoMasked = new HashMap<>(f("Loyalty_Code", "Loyalty Code", "text"));
        zohoMasked.put("mask_details", Map.of("type", "partial"));
        crm.fields.put("Contacts", new ArrayList<>(crm.fields.get("Contacts")));
        crm.fields.get("Contacts").add(zohoMasked);
        ((Map<String, Object>) crm.records.get("Contacts/C1")).put("Loyalty_Code", "SECRET-9988");
        var c = build(withoutMasks(approved(crm)), crm);

        assertThat(field(c, "Loyalty_Code")).extracting(ProfileField::value, ProfileField::masked).containsExactly("****9988", true);
        assertThat(json.writeValueAsString(c)).doesNotContain("SECRET");
    }

    @Test
    void aFieldZohoMarksNotVisibleOrNamedUnsafelyIsNeverReadOrSent() throws Exception {
        var crm = org();
        var invisible = new HashMap<>(f("Hidden_Note", "Hidden Note", "text"));
        invisible.put("visible", false);
        crm.fields.put("Contacts", new ArrayList<>(crm.fields.get("Contacts")));
        crm.fields.get("Contacts").addAll(List.of(invisible, f("Bad-Name", "Bad Name", "text"), f("1Numeric", "Numeric", "text"),
                f("x,Created_By", "Injected", "text")));
        var rec = (Map<String, Object>) crm.records.get("Contacts/C1");
        rec.put("Hidden_Note", "invisible-value"); rec.put("Bad-Name", "bad-name-value"); rec.put("1Numeric", "numeric-value");
        rec.put("x,Created_By", "injected-value");
        var c = build(approved(crm), crm);

        assertThat(json.writeValueAsString(c)).doesNotContain("invisible-value", "bad-name-value", "numeric-value", "injected-value");
        assertThat(crm.recordFields.getLast()).doesNotContain("Hidden_Note").doesNotContain("Bad-Name").doesNotContain("1Numeric")
                .doesNotContain("x,Created_By");
    }

    @Test
    void anUnmaskedTextareaHasIdentifiersScrubbedOutOfIt() throws Exception {
        var crm = org();
        ((Map<String, Object>) crm.records.get("Contacts/C1")).put("Description", "Call 9876543210 about PAN ABCDE1234F please");
        var c = build(approved(crm), crm);

        assertThat(field(c, "Description")).extracting(ProfileField::masked).isEqualTo(false);
        assertThat(field(c, "Description").value()).contains("****3210").contains("****234F");
        assertThat(json.writeValueAsString(c)).doesNotContain("9876543210").doesNotContain("ABCDE1234F");
    }

    // ---- The field list is optional: it never costs the 360 its time budget ----------------------------------------

    /** A CRM whose field list is slow, failing or counted; everything else is as in org(). */
    private static final class ListedCrm extends FakeCrm {
        final AtomicInteger calls = new AtomicInteger();
        volatile long delayMs;
        volatile RuntimeException failure;

        @Override public List<Map<String, Object>> fields(String module) {
            calls.incrementAndGet();
            if (delayMs > 0) {
                try { Thread.sleep(delayMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            }
            if (failure != null) throw failure;
            return super.fields(module);
        }

        static ListedCrm from(FakeCrm base) {
            var out = new ListedCrm();
            out.modules.addAll(base.modules);
            out.fields.putAll(base.fields);
            out.relatedLists.putAll(base.relatedLists);
            out.records.putAll(base.records);
            out.related.putAll(base.related);
            return out;
        }
    }

    @Test
    void aSlowFieldListDoesNotCostTheRestOfTheViewItsTime() {
        var crm = ListedCrm.from(org());
        var pack = approved(org());
        crm.delayMs = 10_000;
        var started = System.nanoTime();
        var c = new Customer360Engine(new InMemoryPackStore(), PROPS).build(pack, "C1", crm, "u1");
        var tookMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(c.profile().displayName()).isEqualTo("Asha Rao");
        assertThat(c.profile().phone()).isEqualTo("****3210");
        assertThat(c.profile().fields()).isEmpty();
        assertThat(c.sources()).isNotEmpty().extracting("state").doesNotContain(com.c360.model.SourceState.TIMEOUT);
        assertThat(tookMs).as("the whole view stays inside the deadline").isLessThan(PROPS.effectiveDeadlineMs());
    }

    @Test
    void aFailingFieldListStillGivesTheHeaderAndTheRest() {
        var crm = ListedCrm.from(org());
        var pack = approved(org());
        crm.failure = new IllegalStateException("metadata down");
        var c = new Customer360Engine(new InMemoryPackStore(), PROPS).build(pack, "C1", crm, "u1");

        assertThat(c.profile().displayName()).isEqualTo("Asha Rao");
        assertThat(c.profile().fields()).isEmpty();
        assertThat(c.sources()).extracting("state").doesNotContain(com.c360.model.SourceState.TIMEOUT, com.c360.model.SourceState.SOURCE_ERROR);
    }

    @Test
    void theFieldListIsReadOncePerUserWithinItsTimeToLive() {
        var crm = ListedCrm.from(org());
        var pack = approved(org());
        var engine = new Customer360Engine(new InMemoryPackStore(), PROPS);

        var first = engine.build(pack, "C1", crm, "u1");
        var second = engine.build(pack, "C1", crm, "u1");
        assertThat(crm.calls.get()).isEqualTo(1);
        assertThat(second.profile().fields()).isEqualTo(first.profile().fields()).isNotEmpty();

        // Another user may be allowed other fields, so they never reuse this user's list.
        engine.build(pack, "C1", crm, "u2");
        assertThat(crm.calls.get()).isEqualTo(2);
        // No caller id (the older entry points): nothing is cached.
        engine.build(pack, "C1", crm);
        engine.build(pack, "C1", crm);
        assertThat(crm.calls.get()).isEqualTo(4);
    }

    @Test
    void aFailedFieldListReadIsNotCached() {
        var crm = ListedCrm.from(org());
        var pack = approved(org());
        var engine = new Customer360Engine(new InMemoryPackStore(), PROPS);
        crm.failure = new IllegalStateException("metadata down");

        assertThat(engine.build(pack, "C1", crm, "u1").profile().fields()).isEmpty();
        crm.failure = null;
        assertThat(engine.build(pack, "C1", crm, "u1").profile().fields()).isNotEmpty();
        assertThat(crm.calls.get()).isEqualTo(2);
    }

    @Test
    void theLogLineForAThrowingFieldListCarriesTheKindOnly() {
        var logger = (Logger) LoggerFactory.getLogger(Customer360Engine.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var crm = ListedCrm.from(org());
            var pack = approved(org());
            crm.failure = new IllegalStateException("SENTINEL-secret-12345 body={\"x\":1}");
            new Customer360Engine(new InMemoryPackStore(), PROPS).build(pack, "C1", crm, "u1");

            var warns = appender.list.stream().filter(e -> e.getLevel().isGreaterOrEqual(Level.WARN)).toList();
            assertThat(warns).singleElement().satisfies(e -> {
                assertThat(e.getFormattedMessage()).contains("t").contains("Contacts").contains("IllegalStateException");
                assertThat(e.getFormattedMessage()).doesNotContain("SENTINEL").doesNotContain("body=");
                assertThat(e.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(appender);
        }
    }
}
