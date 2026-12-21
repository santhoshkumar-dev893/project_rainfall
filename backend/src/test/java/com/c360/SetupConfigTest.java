package com.c360;

import static com.c360.FakeCrm.f;
import static com.c360.FakeCrm.lookup;
import static com.c360.FakeCrm.pick;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.c360.pack.ConfigOp;
import com.c360.pack.DomainPack;
import com.c360.pack.DraftState;
import com.c360.pack.InMemoryConfigStore;
import com.c360.pack.InMemoryPackStore;
import com.c360.security.ApiAccessException;
import com.c360.setup.AutoMapper;
import com.c360.setup.ConfigValidator;
import com.c360.setup.SchemaScanner;
import com.c360.setup.SetupService;
import com.c360.setup.Validation;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** Draft, overrides, validator, versions and audit, through SetupService. */
class SetupConfigTest {
    static final String LOANS = "Loans|lookup:Borrower";
    static final String EVENTS = "Events|lookup:Who_Id";

    /** Like the live banking org: Deals are left out as holdings, Loans are the holding, Events the timeline. */
    static FakeCrm bank() {
        return new FakeCrm()
                .module("Contacts", "Contacts", f("Full_Name", "Contact Name", "text"), f("Email", "Email", "email"),
                        f("Phone", "Phone", "phone"), pick("Customer_Segment", "Customer Segment", "Retail", "Priority"))
                .module("Accounts", "Accounts", f("Account_Name", "Account Name", "text"), f("Phone", "Phone", "phone"))
                .module("Deals", "Deals", f("Deal_Name", "Deal Name", "text"), f("Amount", "Amount", "currency"),
                        lookup("Contact_Name", "Contact Name", "Contacts"))
                .module("Loans", "Loans", f("Name", "Loan Name", "text"), lookup("Borrower", "Borrower", "Contacts"),
                        f("Loan_Account_Number", "Loan Account Number", "text"), pick("Record_Status__s", "Record Status", "Available"),
                        f("Sanctioned_Amount", "Sanctioned Amount", "currency"), f("Outstanding_Amount", "Outstanding Amount", "currency"),
                        f("EMI", "EMI", "currency"), pick("Loan_Type", "Loan Type", "Home Loan"), pick("Loan_Status", "Loan Status", "Active"),
                        f("IFSC_Code", "IFSC Code", "text"), f("Interest_Rate", "Interest Rate", "percent"))
                .module("Events", "Meetings", f("Event_Title", "Title", "text"), f("Start_DateTime", "From", "datetime"),
                        lookup("Who_Id", "Contact Name", "Contacts"));
    }

    private final InMemoryPackStore store = new InMemoryPackStore();
    private final SetupService setup = new SetupService(new SchemaScanner(), new AutoMapper(), store, EngineTest.PROPS);

    private SetupService scanned() {
        setup.scan("bank1", bank());
        return setup;
    }

    private static List<String> where(List<Validation.Issue> issues) {
        return issues.stream().map(Validation.Issue::where).toList();
    }

    // ---- 2. scan keeps a draft and a snapshot, never touches the live version
    @Test
    void scanStoresDraftAndSnapshotAndLeavesTheLiveVersionAlone() {
        var proposal = scanned().current("bank1");
        assertThat(proposal.status()).isEqualTo(DomainPack.Status.PROPOSED);
        assertThat(store.config().findDraft("bank1")).isPresent();
        assertThat(store.config().latestSnapshot("bank1").orElseThrow().module("Loans")).isNotNull();
        assertThat(store.find("bank1")).isEmpty();
        assertThat(store.config().head("bank1")).isEmpty();
        assertThat(setup.liveVersion("bank1")).isNull();
    }

    @Test
    void scanKeepsItsCooldown() {
        scanned();
        assertThatThrownBy(() -> setup.scan("bank1", bank())).isInstanceOf(ApiAccessException.class)
                .hasMessageContaining("scan just ran");
    }

    // ---- 3. overrides
    @Test
    void effectiveDraftIsGeneratedPlusOverridesAndDeterministic() {
        scanned();
        var rev = setup.draftView("bank1").revision();
        setup.overrides("bank1", rev, List.of(ConfigOp.setLabel(LOANS, "Credit lines"),
                ConfigOp.setField(LOANS, "statusField", "Loan_Type")), "u1");
        var a = setup.effectiveDraft("bank1");
        var b = setup.effectiveDraft("bank1");
        assertThat(a).isEqualTo(b);
        assertThat(a.holdings()).singleElement().satisfies(h -> {
            assertThat(h.label()).isEqualTo("Credit lines");
            assertThat(h.statusField()).isEqualTo("Loan_Type");
        });
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.disableSource(LOANS)), "u1");
        assertThat(setup.effectiveDraft("bank1").holdings()).isEmpty();
        assertThat(setup.draftView("bank1").sources()).anySatisfy(s -> {
            assertThat(s.id()).isEqualTo(LOANS);
            assertThat(s.enabled()).isFalse();
        });
    }

    @Test
    void orphanedOverridesAreKeptAndReportedAsWarnings() {
        scanned();
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.setLabel(LOANS, "Credit lines")), "u1");
        // A re-scan of an org that no longer has Loans.
        var schema = new SchemaScanner().scan(FakeCrm.withBasics());
        var generated = new AutoMapper().propose("bank1", schema);
        store.config().saveGenerated("bank1", generated, schema);

        var view = setup.draftView("bank1");
        assertThat(view.overrides()).hasSize(1);
        assertThat(where(view.validation().warnings())).contains("overrides[0]");
    }

    @Test
    void unknownOpOrUnknownSourceIsABadRequest() {
        scanned();
        var rev = setup.draftView("bank1").revision();
        assertThatThrownBy(() -> setup.overrides("bank1", rev, List.of(ConfigOp.disableSource("Nope|Nope")), "u1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> setup.overrides("bank1", rev, List.of(new ConfigOp("EXPLODE", null, null, null, null, null, null, null, null)), "u1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(setup.draftView("bank1").revision()).isEqualTo(rev);
    }

    @Test
    void staleRevisionOnOverridesIsAConflict() {
        scanned();
        var rev = setup.draftView("bank1").revision();
        setup.overrides("bank1", rev, List.of(ConfigOp.setLabel(LOANS, "A")), "u1");
        assertThatThrownBy(() -> setup.overrides("bank1", rev, List.of(ConfigOp.setLabel(LOANS, "B")), "u1"))
                .isInstanceOfSatisfying(ApiAccessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT));
    }

    // ---- 4. validator
    @Test
    void generatedDraftOfTheBankingOrgIsValid() {
        var v = scanned().validate("bank1");
        assertThat(v.errors()).isEmpty();
        assertThat(v.ok()).isTrue();
    }

    @Test
    void validatorChecksFieldsTypesAndPaths() {
        scanned();
        var rev = setup.draftView("bank1").revision();
        setup.overrides("bank1", rev, List.of(
                ConfigOp.setField(LOANS, "valueField", "Loan_Type"),          // picklist, not money
                ConfigOp.setField(LOANS, "statusField", "Ghost_Field"),       // missing
                ConfigOp.setField(EVENTS, "timeField", "Event_Title"),        // text, not a date
                ConfigOp.addHolding("Ghost_Module", "Ghost_List", "Ghost", Map.of("nameField", "X", "valueField", "Y"))), "u1");
        var errors = where(setup.validate("bank1").errors());
        assertThat(errors).contains("holdings[" + LOANS + "].valueField", "holdings[" + LOANS + "].statusField",
                "timeline[" + EVENTS + "].timeField", "holdings[Ghost_Module|Ghost_List].module");
    }

    @Test
    void validatorRejectsABadRelatedListPath() {
        scanned();
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(
                ConfigOp.addHolding("Deals", "lookup:Missing_Lookup", "Deals", Map.of("nameField", "Deal_Name", "valueField", "Amount")),
                ConfigOp.addHolding("Deals", "Not_A_Related_List", "Deals 2", Map.of("nameField", "Deal_Name", "valueField", "Amount"))), "u1");
        assertThat(where(setup.validate("bank1").errors())).contains(
                "holdings[Deals|lookup:Missing_Lookup].relatedList", "holdings[Deals|Not_A_Related_List].relatedList");
    }

    @Test
    void customerModuleAndRequiredFieldsAreChecked() {
        var schema = new SchemaScanner().scan(bank());
        var pack = new AutoMapper().propose("bank1", schema);
        var broken = new DomainPack("bank1", pack.domain(), pack.confidence(), pack.status(),
                new DomainPack.CustomerSource("Ghost", Map.of()), pack.holdings(), pack.timeline(), pack.maskedFields(), pack.layout(), pack.evidence());
        var v = new ConfigValidator().validate(broken, schema, pack.maskedFields());
        assertThat(where(v.errors())).contains("customer.module");
        var noName = new DomainPack("bank1", pack.domain(), pack.confidence(), pack.status(),
                new DomainPack.CustomerSource("Contacts", Map.of("email", "Email")), pack.holdings(), pack.timeline(), pack.maskedFields(), pack.layout(), pack.evidence());
        assertThat(where(new ConfigValidator().validate(noName, schema, pack.maskedFields()).errors())).contains("customer.fields.displayName");
    }

    @Test
    void maskFloorCannotBeRemovedByAnOverride() {
        scanned();
        var floor = setup.effectiveDraft("bank1").maskedFields();
        assertThat(floor).contains("Contacts.Email", "Contacts.Phone", "Loans.Loan_Account_Number");
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.removeMask("Contacts.Email"),
                ConfigOp.addMask("Loans.EMI")), "u1");
        var v = setup.validate("bank1");
        assertThat(where(v.errors())).contains("maskedFields[Contacts.Email]");
        assertThat(setup.effectiveDraft("bank1").maskedFields()).contains("Loans.EMI");
        assertThatThrownBy(() -> setup.publish("bank1", setup.draftView("bank1").revision(), "x", "u1"))
                .isInstanceOfSatisfying(ApiAccessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
    }

    @Test
    void draftViewExposesTheMaskFloor() {
        scanned();
        assertThat(setup.draftView("bank1").maskFloor()).contains("Contacts.Email", "Contacts.Phone", "Loans.Loan_Account_Number");
        // Overrides cannot shrink it.
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.removeMask("Contacts.Email")), "u1");
        assertThat(setup.draftView("bank1").maskFloor()).contains("Contacts.Email");
    }

    @Test
    void floorFieldMayOnlyBeUsedAsAReference() {
        scanned();
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(
                ConfigOp.setField(LOANS, "nameField", "Loan_Account_Number"),
                ConfigOp.setField(LOANS, "refField", "Loan_Account_Number")), "u1");
        var errors = where(setup.validate("bank1").errors());
        assertThat(errors).contains("holdings[" + LOANS + "].nameField").doesNotContain("holdings[" + LOANS + "].refField");
    }

    // ---- 5/6. publish, versions, rollback, legacy approve
    @Test
    void publishCreatesAnImmutableActiveVersionAndGoesLive() {
        scanned();
        var rev = setup.draftView("bank1").revision();
        var published = setup.publish("bank1", rev, "first", "u1");
        assertThat(published.version()).isEqualTo(1);
        assertThat(published.publishedBy()).isEqualTo("u1");
        assertThat(store.find("bank1").orElseThrow().status()).isEqualTo(DomainPack.Status.APPROVED);
        assertThat(setup.liveVersion("bank1")).isEqualTo(1L);
        assertThat(setup.versions("bank1")).singleElement().satisfies(v -> {
            assertThat(v.active()).isTrue();
            assertThat(v.note()).isEqualTo("first");
        });
        // The same draft revision cannot be published twice.
        assertThatThrownBy(() -> setup.publish("bank1", rev, "again", "u1"))
                .isInstanceOfSatisfying(ApiAccessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void invalidDraftCannotBePublishedAndCarriesTheValidationList() {
        scanned();
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.setField(LOANS, "valueField", "Loan_Type")), "u1");
        assertThatThrownBy(() -> setup.publish("bank1", setup.draftView("bank1").revision(), "x", "u1"))
                .isInstanceOfSatisfying(ApiAccessException.class, e -> {
                    assertThat(e.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.properties()).containsKey("validation");
                });
        assertThat(setup.liveVersion("bank1")).isNull();
    }

    @Test
    void rollbackActivatesAnOlderVersionButNeverLoosensMasks() {
        scanned();
        setup.publish("bank1", setup.draftView("bank1").revision(), "v1", "u1");
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.addMask("Loans.EMI"), ConfigOp.setLabel(LOANS, "Credit")), "u1");
        setup.publish("bank1", setup.draftView("bank1").revision(), "v2", "u1");
        assertThat(setup.liveVersion("bank1")).isEqualTo(2L);
        // v1 does not mask Loans.EMI, so rolling back to it would loosen the live masks.
        assertThatThrownBy(() -> setup.activate("bank1", 1, "u1"))
                .isInstanceOfSatisfying(ApiAccessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
        assertThatThrownBy(() -> setup.activate("bank1", 9, "u1"))
                .isInstanceOfSatisfying(ApiAccessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThat(setup.liveVersion("bank1")).isEqualTo(2L);
    }

    @Test
    void rollbackToAnEquallyMaskedVersionWorks() {
        scanned();
        setup.publish("bank1", setup.draftView("bank1").revision(), "v1", "u1");
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.setLabel(LOANS, "Credit")), "u1");
        setup.publish("bank1", setup.draftView("bank1").revision(), "v2", "u1");
        assertThat(setup.activate("bank1", 1, "u1")).isEqualTo(1L);
        assertThat(store.find("bank1").orElseThrow().holdings().getFirst().label()).isEqualTo("Loans");
        assertThat(setup.versions("bank1")).extracting(v -> v.version() + ":" + v.active()).containsExactlyInAnyOrder("1:true", "2:false");
    }

    @Test
    void legacyApproveGoesThroughValidationAndKeepsTheMaskUnion() {
        scanned();
        var proposal = setup.current("bank1");
        var bad = new DomainPack("bank1", proposal.domain(), proposal.confidence(), proposal.status(), proposal.customer(),
                List.of(new DomainPack.HoldingSource("Loans", "lookup:Borrower", "Loans", "Name", "Loan_Type", null, null, null)),
                proposal.timeline(), Set.of("Loans.EMI"), proposal.layout(), proposal.evidence());
        assertThatThrownBy(() -> setup.approve("bank1", bad))
                .isInstanceOfSatisfying(ApiAccessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));

        var ok = new DomainPack("bank1", proposal.domain(), proposal.confidence(), proposal.status(), proposal.customer(),
                proposal.holdings(), proposal.timeline(), Set.of("Loans.EMI"), proposal.layout(), proposal.evidence());
        var approved = setup.approve("bank1", ok);
        assertThat(approved.maskedFields()).containsAll(proposal.maskedFields()).contains("Loans.EMI");
        assertThat(setup.liveVersion("bank1")).isEqualTo(1L);
    }

    @Test
    void auditRecordsScanOverridePublishAndDiscard() {
        scanned();
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.setLabel(LOANS, "Credit")), "u2");
        setup.publish("bank1", setup.draftView("bank1").revision(), "n", "u3");
        setup.discard("bank1", "u4");
        assertThat(setup.audit("bank1", 50)).extracting(a -> a.action() + ":" + a.actor())
                .contains("SCAN:system", "OVERRIDE:u2", "PUBLISH:u3", "DISCARD:u4");
        assertThatThrownBy(() -> setup.draftView("bank1")).isInstanceOf(com.c360.engine.SetupRequiredException.class);
        assertThat(setup.liveVersion("bank1")).isEqualTo(1L);   // discarding a draft leaves the live version alone
    }

    // ---- coordinator addition: the customer can be a company (Accounts)
    @Test
    void customerModuleCanBeSwitchedToAccountsAndFieldsMustBeRepicked() {
        scanned();
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.setCustomerModule("Accounts")), "u1");
        var pack = setup.effectiveDraft("bank1");
        assertThat(pack.customer().module()).isEqualTo("Accounts");
        assertThat(pack.customer().fields()).isEmpty();
        var v = setup.validate("bank1");
        assertThat(where(v.errors())).contains("customer.fields.displayName");
        // Who_Id only points at contacts.
        assertThat(where(v.warnings())).contains("timeline[" + EVENTS + "].relatedList");

        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.setCustomerField("displayName", "Account_Name"),
                ConfigOp.setCustomerField("phone", "Phone")), "u1");
        assertThat(where(setup.validate("bank1").errors())).doesNotContain("customer.fields.displayName");
        assertThat(setup.effectiveDraft("bank1").maskedFields()).contains("Accounts.Phone");
    }

    @Test
    void unknownCustomerModuleIsABadRequest() {
        scanned();
        assertThatThrownBy(() -> setup.overrides("bank1", setup.draftView("bank1").revision(),
                List.of(ConfigOp.setCustomerModule("Ghost")), "u1")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void draftViewListsCustomerCandidatesAndSchema() {
        scanned();
        var schema = setup.draftView("bank1").schema();
        assertThat(schema.customerCandidates()).extracting(c -> c.api()).contains("Accounts", "Contacts");
        assertThat(schema.modules()).anySatisfy(m -> {
            assertThat(m.api()).isEqualTo("Loans");
            assertThat(m.fields()).anySatisfy(fl -> {
                assertThat(fl.api()).isEqualTo("Outstanding_Amount");
                assertThat(fl.type()).isEqualTo("currency");
            });
        });
        assertThat(schema.customerRelatedLists()).isNotNull();
    }

    // ---- review fixes
    /** F1: removing a floor mask is reported, and the effective draft keeps the field masked. */
    @Test
    void removingAFloorMaskKeepsItInTheEffectiveMasks() {
        scanned();
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.removeMask("Contacts.Email")), "u1");
        assertThat(setup.effectiveDraft("bank1").maskedFields()).contains("Contacts.Email");
        assertThat(where(setup.validate("bank1").errors())).contains("maskedFields[Contacts.Email]");
    }

    /** F2: two publishers of one draft revision, both through SetupService and both past the revision check. */
    @Test
    void concurrentPublishOfOneDraftRevisionThroughTheServiceHasOneWinner() throws Exception {
        for (int round = 0; round < 30; round++) {
            var barrier = new CyclicBarrier(2);
            var armed = new AtomicBoolean();
            var config = new InMemoryConfigStore(1000) {
                @Override public Optional<DraftState> findDraft(String tenant) {
                    var d = super.findDraft(tenant);
                    if (armed.get()) {
                        try { barrier.await(); } catch (Exception e) { throw new IllegalStateException(e); }
                    }
                    return d;
                }
            };
            var packs = new InMemoryPackStore(config);
            var svc = new SetupService(new SchemaScanner(), new AutoMapper(), packs, EngineTest.PROPS);
            svc.scan("bank1", bank());
            long rev = svc.draftView("bank1").revision();
            armed.set(true);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var results = new ArrayList<Future<Long>>();
                for (int i = 0; i < 2; i++) {
                    int who = i;
                    results.add(pool.submit(() -> svc.publish("bank1", rev, "n" + who, "u" + who).version()));
                }
                int won = 0;
                for (var f : results) {
                    try {
                        f.get();
                        won++;
                    } catch (java.util.concurrent.ExecutionException e) {
                        assertThat(e.getCause()).isInstanceOfSatisfying(ApiAccessException.class,
                                a -> assertThat(a.status()).isEqualTo(HttpStatus.CONFLICT));
                    }
                }
                armed.set(false);
                assertThat(won).as("round " + round).isEqualTo(1);
                assertThat(svc.versions("bank1")).as("round " + round).hasSize(1);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    /** F3: a module the admin adds gets the same floor as a generated one. */
    @Test
    void addedHoldingFloorHasZohoMaskedAndSensitiveNamedFields() {
        var crm = bank().module("Wallets", "Wallets", f("Wallet_Name", "Wallet Name", "text"),
                f("Account_Number", "Account Number", "text"),
                Map.of("api_name", "Secret_Code", "field_label", "Secret Code", "data_type", "text", "mask_details", Map.of("type", "full")),
                f("Wallet_Balance", "Wallet Balance", "number"), lookup("Owner", "Owner", "Contacts"));
        setup.scan("bank1", crm);
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.addHolding("Wallets", "lookup:Owner", "Wallets",
                Map.of("nameField", "Account_Number", "valueField", "Wallet_Balance", "statusField", "Secret_Code"))), "u1");
        assertThat(setup.draftView("bank1").maskFloor()).contains("Wallets.Account_Number", "Wallets.Secret_Code");
        assertThat(where(setup.validate("bank1").errors())).contains("holdings[Wallets|lookup:Owner].nameField",
                "holdings[Wallets|lookup:Owner].statusField");
    }

    /** F4: a published admin mask cannot be dropped by a later draft. */
    @Test
    void publishedMasksCannotBeDroppedByALaterDraft() {
        scanned();
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.addMask("Loans.EMI")), "u1");
        setup.publish("bank1", setup.draftView("bank1").revision(), "v1", "u1");
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.removeMask("Loans.EMI")), "u1");
        assertThat(setup.validate("bank1").errors()).anySatisfy(i -> {
            assertThat(i.where()).isEqualTo("maskedFields[Loans.EMI]");
            assertThat(i.message()).contains("Loans.EMI");
        });
        assertThatThrownBy(() -> setup.publish("bank1", setup.draftView("bank1").revision(), "v2", "u1"))
                .isInstanceOfSatisfying(ApiAccessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
        assertThat(setup.liveVersion("bank1")).isEqualTo(1L);
    }

    /** F5: a number cannot be masked, so masking the value field is refused instead of silently ignored. */
    @Test
    void maskingTheHoldingValueFieldIsAValidationError() {
        scanned();
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.addMask("Loans.Outstanding_Amount")), "u1");
        assertThat(setup.validate("bank1").errors()).anySatisfy(i -> {
            assertThat(i.where()).isEqualTo("holdings[" + LOANS + "].valueField");
            assertThat(i.message()).contains("number cannot be masked");
        });
    }

    /** F6: a legacy approve body without a customer is refused. */
    @Test
    void legacyApproveWithoutACustomerIsRefused() {
        var proposal = scanned().current("bank1");
        var noCustomer = new DomainPack("bank1", proposal.domain(), proposal.confidence(), proposal.status(), null,
                null, null, null, null, null);
        assertThatThrownBy(() -> setup.approve("bank1", noCustomer))
                .isInstanceOfSatisfying(ApiAccessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
    }

    /**
     * A store in which another admin publishes, with one more mask, right after the live masks are next read.
     * Arm it by setting the flag.
     */
    private static InMemoryConfigStore racingStore(AtomicBoolean armed) {
        return new InMemoryConfigStore(1000) {
            @Override public Optional<com.c360.pack.ConfigVersion> version(String tenant, long number) {
                var read = super.version(tenant, number);
                if (armed.getAndSet(false)) {
                    var live = read.orElseThrow().pack();
                    var masks = new java.util.TreeSet<>(live.maskedFields());
                    masks.add("Loans.EMI");
                    var other = new DomainPack(live.tenantId(), live.domain(), live.confidence(), live.status(), live.customer(),
                            live.holdings(), live.timeline(), masks, live.layout(), live.evidence());
                    publish(tenant, head(tenant).orElseThrow().revision(),
                            new Publication(java.time.Instant.now(), "other", "race", other, null));
                }
                return read;
            }
        };
    }

    /** C1: a publish that lands after the live masks were read must not be overwritten by a pack without its masks. */
    @Test
    void publishAndApproveAreRefusedWhenAnotherPublishLandsInBetween() {
        for (var legacy : new boolean[] {false, true}) {
            var armed = new AtomicBoolean();
            var packs = new InMemoryPackStore(racingStore(armed));
            var svc = new SetupService(new SchemaScanner(), new AutoMapper(), packs, EngineTest.PROPS);
            svc.scan("bank1", bank());
            svc.publish("bank1", svc.draftView("bank1").revision(), "v1", "u1");
            var rev = svc.draftView("bank1").revision();
            armed.set(true);
            assertThatThrownBy(() -> {
                if (legacy) svc.approve("bank1", null);
                else svc.publish("bank1", rev, "v2", "u1");
            }).as("legacy=" + legacy).isInstanceOfSatisfying(ApiAccessException.class,
                    e -> assertThat(e.status()).isEqualTo(HttpStatus.CONFLICT));
            assertThat(packs.find("bank1").orElseThrow().maskedFields()).as("legacy=" + legacy).contains("Loans.EMI");
        }
    }

    /** I1: only the last mask override of a field counts, so hide, remove, hide stays publishable. */
    @Test
    void hideRemoveHideStaysPublishableAfterItIsLive() {
        scanned();
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.addMask("Loans.EMI"),
                ConfigOp.removeMask("Loans.EMI"), ConfigOp.addMask("Loans.EMI")), "u1");
        setup.publish("bank1", setup.draftView("bank1").revision(), "v1", "u1");
        assertThat(setup.validate("bank1").errors()).isEmpty();
        setup.publish("bank1", setup.draftView("bank1").revision(), "v2", "u1");
        assertThat(setup.liveVersion("bank1")).isEqualTo(2L);
        assertThat(store.find("bank1").orElseThrow().maskedFields()).contains("Loans.EMI");
    }

    /** I2: a rollback must keep every live mask, even on a field the latest scan no longer has. */
    @Test
    void rollbackKeepsLiveMasksOfFieldsMissingFromTheLatestScan() {
        scanned();
        setup.publish("bank1", setup.draftView("bank1").revision(), "v1", "u1");
        setup.overrides("bank1", setup.draftView("bank1").revision(), List.of(ConfigOp.addMask("Loans.EMI")), "u1");
        setup.publish("bank1", setup.draftView("bank1").revision(), "v2", "u1");
        var crm = bank();
        crm.fields.put("Loans", crm.fields.get("Loans").stream().filter(x -> !"EMI".equals(x.get("api_name"))).toList());
        var schema = new SchemaScanner().scan(crm);
        store.config().saveGenerated("bank1", new AutoMapper().propose("bank1", schema), schema);   // a re-scan, without the cooldown

        assertThatThrownBy(() -> setup.activate("bank1", 1, "u1"))
                .isInstanceOfSatisfying(ApiAccessException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY));
        assertThat(setup.liveVersion("bank1")).isEqualTo(2L);
    }
}
