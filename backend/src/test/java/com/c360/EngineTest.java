package com.c360;

import static com.c360.FakeCrm.f;
import static com.c360.FakeCrm.lookup;
import static com.c360.FakeCrm.pick;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.c360.config.C360Properties;
import com.c360.engine.Customer360Engine;
import com.c360.engine.SetupRequiredException;
import com.c360.pack.DomainPack;
import com.c360.pack.InMemoryPackStore;
import com.c360.setup.AutoMapper;
import com.c360.setup.SchemaScanner;
import com.c360.setup.SetupService;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class EngineTest {
    static final C360Properties PROPS = C360Properties.of(List.of("*"), "generic", 3);

    private FakeCrm insuranceOrg() {
        var crm = FakeCrm.withBasics()
                .module("Policies", "Policies", f("Policy_Name", "Policy Name", "text"), f("Policy_Number", "Policy Number", "text"),
                        f("Premium", "Premium", "currency"), pick("Policy_Status", "Policy Status", "In force"),
                        f("Nominee", "Nominee", "text"), lookup("Policyholder", "Policyholder", "Contacts"))
                .module("Claims", "Claims", f("Name", "Claim Name", "text"), pick("Claim_Status", "Claim Status", "Filed"))
                .relatedList("Contacts", "Policies", "Policies");
        crm.records.put("Contacts/C1", Map.of("Full_Name", "Asha Rao", "Email", "asha@example.com", "Phone", "9876543210",
                "Account_Name", Map.of("id", "A1", "name", "Rao Traders")));
        crm.related.put("Contacts/C1/Policies", List.of(Map.of("id", "P1", "Policy_Name", "Term Life", "Policy_Number", "TL00012345",
                "Premium", 18000, "Policy_Status", "In force")));
        crm.related.put("Calls?Who_Id=C1", List.of(Map.of("Subject", "Renewal reminder", "Call_Start_Time", "2026-12-01T10:00:00+05:30", "Call_Type", "Outbound")));
        crm.related.put("Contacts/C1/Cases", List.of(Map.of("Subject", "Claim query", "Created_Time", "2026-12-03T09:00:00+05:30", "Status", "New")));
        return crm;
    }

    @Test
    void buildsMaskedCustomer360FromApprovedPack() {
        var crm = insuranceOrg();
        var store = new InMemoryPackStore();
        var setup = new SetupService(new SchemaScanner(), new AutoMapper(), store, PROPS);
        var engine = new Customer360Engine(store, PROPS);

        setup.scan("org9", crm);
        assertThatThrownBy(() -> engine.build("org9", "C1", crm)).isInstanceOf(SetupRequiredException.class);

        setup.approve("org9", null);
        var c360 = engine.build("org9", "C1", crm);

        assertThat(c360.domain()).isEqualTo("insurance");
        assertThat(c360.profile().displayName()).isEqualTo("Asha Rao");
        assertThat(c360.profile().organisation()).isEqualTo("Rao Traders");
        assertThat(c360.profile().phone()).isEqualTo("****3210");
        assertThat(c360.profile().email()).isEqualTo("a***@example.com");
        assertThat(c360.holdings()).singleElement().satisfies(h -> {
            assertThat(h.label()).isEqualTo("Term Life ****2345");
            assertThat(h.value()).isEqualByComparingTo("18000");
            assertThat(h.status()).isEqualTo("In force");
        });
        assertThat(c360.timeline()).extracting("channel").containsExactly("CASE", "CALL");
        assertThat(c360.sources()).extracting("state").containsOnly(com.c360.model.SourceState.OK);
        assertThat(c360.sources()).extracting("panel").contains("holdings", "timeline");
    }

    @Test
    void tenantsAreIsolated() {
        var crm = insuranceOrg();
        var store = new InMemoryPackStore();
        var setup = new SetupService(new SchemaScanner(), new AutoMapper(), store, PROPS);
        var engine = new Customer360Engine(store, PROPS);
        setup.scan("orgA", crm);
        setup.approve("orgA", null);
        assertThatThrownBy(() -> engine.build("orgB", "C1", crm)).isInstanceOf(SetupRequiredException.class);
    }
    /** Mirrors the live banking test org: no related lists for the custom modules or Events, a system status field, sales modules present. */
    @Test
    void bankingOrgUsesDomainModulesSegmentAndLookupQueries() {
        var crm = new FakeCrm()
                .module("Contacts", "Contacts", f("Full_Name", "Contact Name", "text"), f("Email", "Email", "email"),
                        pick("Lead_Source", "Lead Source", "Web"), pick("Customer_Segment", "Customer Segment", "Retail", "Priority"))
                .module("Deals", "Deals", f("Deal_Name", "Deal Name", "text"), f("Amount", "Amount", "currency"),
                        lookup("Contact_Name", "Contact Name", "Contacts"))
                .module("Loans", "Loans", f("Name", "Loan Name", "text"), lookup("Borrower", "Borrower", "Contacts"),
                        f("Loan_Account_Number", "Loan Account Number", "text"), pick("Record_Status__s", "Record Status", "Available"),
                        f("Sanctioned_Amount", "Sanctioned Amount", "currency"), f("Outstanding_Amount", "Outstanding Amount", "currency"),
                        f("EMI", "EMI", "currency"), pick("Loan_Type", "Loan Type", "Home Loan"), pick("Loan_Status", "Loan Status", "Active"),
                        f("IFSC_Code", "IFSC Code", "text"), f("Interest_Rate", "Interest Rate", "percent"))
                .module("Events", "Meetings", f("Event_Title", "Title", "text"), f("Start_DateTime", "From", "datetime"),
                        lookup("Who_Id", "Contact Name", "Contacts"));
        crm.records.put("Contacts/C7", Map.of("Full_Name", "Arjun Mehta", "Customer_Segment", "Priority"));
        crm.related.put("Loans?Borrower=C7", List.of(Map.of("id", "L1", "Name", "Home Loan", "Loan_Account_Number", "HL4400023101",
                "Outstanding_Amount", 6420000, "Sanctioned_Amount", 9000000, "Loan_Type", "Home Loan", "Loan_Status", "Active",
                "Record_Status__s", "Available")));
        crm.related.put("Events?Who_Id=C7", List.of(Map.of("Event_Title", "Branch visit", "Start_DateTime", "2026-12-02T11:00:00+05:30")));

        var store = new InMemoryPackStore();
        var setup = new SetupService(new SchemaScanner(), new AutoMapper(), store, PROPS);
        var pack = setup.scan("bank1", crm);
        assertThat(pack.domain()).isEqualTo("banking");
        assertThat(pack.customer().fields()).containsEntry("segment", "Customer_Segment");
        assertThat(pack.holdings()).singleElement().satisfies(h -> {
            assertThat(h.module()).isEqualTo("Loans");
            assertThat(h.relatedList()).isEqualTo("lookup:Borrower");
            assertThat(h.valueField()).isEqualTo("Outstanding_Amount");
            assertThat(h.statusField()).isEqualTo("Loan_Status");
        });
        assertThat(pack.timeline()).singleElement().satisfies(t -> assertThat(t.relatedList()).isEqualTo("lookup:Who_Id"));
        assertThat(pack.evidence()).anyMatch(e -> e.contains("Left out as holdings") && e.contains("Deals"));

        setup.approve("bank1", null);
        var c360 = new Customer360Engine(store, PROPS).build("bank1", "C7", crm);
        assertThat(c360.profile().segment()).isEqualTo("Priority");
        assertThat(c360.holdings()).singleElement().satisfies(h -> {
            assertThat(h.value()).isEqualByComparingTo("6420000");
            assertThat(h.status()).isEqualTo("Active");
        });
        assertThat(c360.timeline()).extracting("channel").containsExactly("MEETING");
    }

    /** F5: the holding id is masked like every other value; a masked timeline time is not sent at all. */
    @Test
    void maskedHoldingIdAndTimelineTimeAreMaskedAtEmit() {
        var crm = new FakeCrm()
                .module("Contacts", "Contacts", f("Full_Name", "Contact Name", "text"), f("Email", "Email", "email"))
                .module("Loans", "Loans", f("Name", "Loan Name", "text"), lookup("Borrower", "Borrower", "Contacts"),
                        f("Outstanding_Amount", "Outstanding Amount", "currency"))
                .module("Events", "Meetings", f("Event_Title", "Title", "text"), f("Start_DateTime", "From", "datetime"),
                        lookup("Who_Id", "Contact Name", "Contacts"));
        crm.records.put("Contacts/C7", Map.of("Full_Name", "Arjun Mehta"));
        crm.related.put("Loans?Borrower=C7", List.of(Map.of("id", "1234567890123", "Name", "Home Loan", "Outstanding_Amount", 100)));
        crm.related.put("Events?Who_Id=C7", List.of(Map.of("Event_Title", "Branch visit", "Start_DateTime", "2026-12-02T11:00:00+05:30")));
        var store = new InMemoryPackStore();
        var proposal = new SetupService(new SchemaScanner(), new AutoMapper(), store, PROPS).scan("bank1", crm);
        var masks = new java.util.TreeSet<>(proposal.maskedFields());
        masks.add("Loans.id");
        masks.add("Events.Start_DateTime");
        var pack = new DomainPack(proposal.tenantId(), proposal.domain(), proposal.confidence(), proposal.status(), proposal.customer(),
                proposal.holdings(), proposal.timeline(), masks, proposal.layout(), proposal.evidence());
        var c360 = new Customer360Engine(store, PROPS).build(pack, "C7", crm);
        assertThat(c360.holdings()).singleElement().satisfies(h -> assertThat(h.id()).isEqualTo("****0123"));
        assertThat(c360.timeline()).singleElement().satisfies(t -> assertThat(t.at()).isNull());  // part of a date is still the date, so none of it is sent
    }

    /** F6: a legacy approve body with null lists and a null layout still gives a working 360. */
    @Test
    void approveWithNullListsAndLayoutStillGivesAWorking360() {
        var crm = insuranceOrg();
        var store = new InMemoryPackStore();
        var setup = new SetupService(new SchemaScanner(), new AutoMapper(), store, PROPS);
        var engine = new Customer360Engine(store, PROPS);
        var proposal = setup.scan("org9", crm);
        var bare = new DomainPack("org9", proposal.domain(), proposal.confidence(), DomainPack.Status.PROPOSED, proposal.customer(),
                null, null, Set.of(), null, null);
        setup.approve("org9", bare);
        var c360 = engine.build("org9", "C1", crm);
        assertThat(c360.profile().displayName()).isEqualTo("Asha Rao");
        assertThat(c360.holdings()).isEmpty();
        assertThat(c360.timeline()).isEmpty();
        assertThat(engine.approvedPack("org9").layout()).containsKey("panels");
    }
}
