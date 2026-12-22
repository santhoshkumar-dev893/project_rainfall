package com.c360;

import static com.c360.FakeCrm.f;
import static com.c360.FakeCrm.lookup;
import static com.c360.FakeCrm.pick;
import static org.assertj.core.api.Assertions.assertThat;

import com.c360.engine.Customer360Engine;
import com.c360.model.Customer360;
import com.c360.pack.ConfigOp;
import com.c360.pack.DomainPack;
import com.c360.pack.DomainPack.HoldingSource;
import com.c360.pack.InMemoryPackStore;
import com.c360.setup.AutoMapper;
import com.c360.setup.SchemaScanner;
import com.c360.setup.SetupService;
import com.c360.setup.Validation;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Company (Accounts) 360 with the banking and insurance templates. All data is made up. */
class CompanyViewTest {
    private final InMemoryPackStore store = new InMemoryPackStore();
    private final SetupService setup = new SetupService(new SchemaScanner(), new AutoMapper(), store, EngineTest.PROPS);
    private final Customer360Engine engine = new Customer360Engine(store, EngineTest.PROPS);

    // ---- fixtures

    private static Map<String, Object> owner() { return f("Owner", "Account Owner", "ownerlookup"); }

    /** Contacts, Accounts and the activity modules, linked the way a standard org links them. */
    private static FakeCrm companyBasics() {
        var crm = new FakeCrm()
                .module("Contacts", "Contacts", f("Full_Name", "Contact Name", "text"), f("Email", "Email", "email"),
                        f("Phone", "Phone", "phone"), f("Title", "Title", "text"), lookup("Account_Name", "Account Name", "Accounts"))
                .module("Accounts", "Accounts", f("Account_Name", "Account Name", "text"), f("Phone", "Phone", "phone"),
                        f("Account_Number", "Account Number", "text"), pick("Industry", "Industry", "Textiles"),
                        pick("Account_Type", "Account Type", "Customer"), owner())
                .module("Tasks", "Tasks", f("Subject", "Subject", "text"), f("Due_Date", "Due Date", "date"),
                        lookup("Who_Id", "Contact Name", "Contacts"), f("What_Id", "Related To", "lookup"))
                .module("Calls", "Calls", f("Subject", "Subject", "text"), f("Call_Start_Time", "Call Start Time", "datetime"),
                        lookup("Who_Id", "Contact Name", "Contacts"), f("What_Id", "Related To", "lookup"))
                .module("Events", "Meetings", f("Event_Title", "Title", "text"), f("Start_DateTime", "From", "datetime"),
                        lookup("Who_Id", "Contact Name", "Contacts"), f("What_Id", "Related To", "lookup"));
        crm.relatedList("Accounts", "Contacts", "Contacts");
        return crm;
    }

    /** Custom module names on purpose: concepts are matched by name words and field types, not fixed API names. */
    private static FakeCrm bankingOrg() {
        var crm = companyBasics()
                .module("Credit_Lines", "Working Capital", lookup("Borrower", "Borrower", "Accounts"),
                        f("Name", "Name", "text"), f("EMI", "EMI", "currency"), f("Tenure", "Tenure", "integer"),
                        f("Interest_Rate", "Interest Rate", "percent"), f("Outstanding_Amount", "Outstanding Amount", "currency"),
                        f("Loan_Account_Number", "Loan Account Number", "text"))
                .module("Corp_Cards", "Corporate Cards", lookup("Company", "Company", "Accounts"), f("Name", "Name", "text"),
                        f("Card_Number", "Card Number", "text"), f("Credit_Limit", "Credit Limit", "currency"))
                .module("Term_Deposits", "Term Deposits", lookup("Company", "Company", "Accounts"), f("Name", "Name", "text"),
                        f("Deposit_Amount", "Deposit Amount", "currency"), f("Maturity_Date", "Maturity Date", "date"))
                .module("Loan_Applications", "Loan Applications", lookup("Company", "Company", "Accounts"), f("Name", "Name", "text"),
                        f("Requested_Amount", "Requested Amount", "currency"))
                .module("Gadgets", "Gadgets", lookup("Company", "Company", "Accounts"), f("Name", "Name", "text"),
                        f("Balance", "Balance", "currency"))
                .module("Deals", "Deals", f("Deal_Name", "Deal Name", "text"), f("Amount", "Amount", "currency"),
                        lookup("Account_Name", "Account Name", "Accounts"));
        crm.records.put("Accounts/500", Map.of("Account_Name", "Rao Textiles", "Phone", "08012345678",
                "Industry", "Textiles", "Account_Type", "Customer", "Owner", Map.of("id", "9", "name", "Meera Iyer")));
        crm.related.put("Credit_Lines?Borrower=500", List.of(Map.of("id", "1", "Name", "Working capital",
                "Loan_Account_Number", "WC0099887766", "Outstanding_Amount", 250000)));
        crm.related.put("Accounts/500/Contacts", List.of(Map.of("id", "2", "Full_Name", "Asha Rao", "Title", "CFO",
                "Email", "asha@example.com", "Phone", "9876543210")));
        crm.related.put("Events?What_Id=500", List.of(Map.of("Event_Title", "Plant visit", "Start_DateTime", "2026-12-02T11:00:00+05:30")));
        crm.related.put("Tasks?What_Id=500", List.of(Map.of("Subject", "Collect KYC", "Due_Date", "2026-12-05")));
        return crm;
    }

    private static FakeCrm insuranceOrg() {
        var crm = companyBasics()
                .module("Group_Covers", "Group Policies", lookup("Insured", "Insured Company", "Accounts"), f("Name", "Name", "text"),
                        f("Policy_Number", "Policy Number", "text"), f("Premium", "Premium", "currency"),
                        f("Sum_Assured", "Sum Assured", "currency"), pick("Policy_Status", "Policy Status", "In force"))
                .module("Claims", "Claims", lookup("Company", "Company", "Accounts"), f("Name", "Name", "text"),
                        f("Claim_Amount", "Claim Amount", "currency"), f("Claim_Number", "Claim Number", "text"))
                .module("Renewals", "Policy Renewals", lookup("Company", "Company", "Accounts"), f("Name", "Name", "text"),
                        f("Renewal_Premium", "Renewal Premium", "currency"), f("Renewal_Date", "Renewal Date", "date"))
                .module("Premium_Receipts", "Premium Receipts", lookup("Company", "Company", "Accounts"), f("Name", "Name", "text"),
                        f("Paid_Amount", "Paid Amount", "currency"), f("Due_Date", "Due Date", "date"));
        return crm;
    }

    private static FakeCrm genericOrg() {
        var crm = companyBasics()
                .module("Deals", "Deals", f("Deal_Name", "Deal Name", "text"), f("Amount", "Amount", "currency"),
                        lookup("Account_Name", "Account Name", "Accounts"), lookup("Contact_Name", "Contact Name", "Contacts"));
        crm.relatedList("Accounts", "Deals", "Deals").relatedList("Contacts", "Deals", "Deals");
        return crm;
    }

    private DomainPack propose(FakeCrm crm) {
        return new AutoMapper().propose("t", new SchemaScanner().scan(crm));
    }

    private static List<String> modules(List<HoldingSource> holdings) {
        return holdings.stream().map(HoldingSource::module).toList();
    }

    private static HoldingSource holding(DomainPack pack, String module) {
        return pack.holdings().stream().filter(h -> h.module().equals(module)).findFirst().orElseThrow();
    }

    // ---- customer module choice

    @Test
    void proposesAccountsWhenItHoldsTheRelatedData() {
        var pack = propose(bankingOrg());
        assertThat(pack.customer().module()).isEqualTo("Accounts");
        assertThat(pack.customer().fields()).containsEntry("displayName", "Account_Name").containsEntry("industry", "Industry")
                .containsEntry("segment", "Account_Type").containsEntry("owner", "Owner").containsEntry("phone", "Phone")
                .doesNotContainKey("email");
        assertThat(pack.layout().toString()).contains("Company").contains("contacts-list").contains("hideEmpty");
    }

    @Test
    void keepsContactsWhenTheDomainRecordsAreOnPeople() {
        // Standard Deals link to the company, but the loans belong to a person.
        var crm = companyBasics()
                .module("Loans", "Loans", f("Name", "Loan Name", "text"), lookup("Borrower", "Borrower", "Contacts"),
                        f("Outstanding_Amount", "Outstanding Amount", "currency"), f("EMI", "EMI", "currency"),
                        f("IFSC_Code", "IFSC Code", "text"))
                .module("Deals", "Deals", f("Deal_Name", "Deal Name", "text"), f("Amount", "Amount", "currency"),
                        lookup("Account_Name", "Account Name", "Accounts"));
        var pack = propose(crm);
        assertThat(pack.customer().module()).isEqualTo("Contacts");
        assertThat(pack.contacts()).isEmpty();
        assertThat(pack.timeline()).extracting("relatedList").containsOnly("lookup:Who_Id");
    }

    @Test
    void orgWithoutAccountsStaysOnContacts() {
        var crm = new FakeCrm()
                .module("Contacts", "Contacts", f("Full_Name", "Contact Name", "text"), f("Email", "Email", "email"))
                .module("Loans", "Loans", f("Name", "Loan Name", "text"), lookup("Borrower", "Borrower", "Contacts"),
                        f("Outstanding_Amount", "Outstanding Amount", "currency"), f("EMI", "EMI", "currency"),
                        f("IFSC_Code", "IFSC Code", "text"));
        var pack = propose(crm);
        assertThat(pack.customer().module()).isEqualTo("Contacts");
        assertThat(modules(pack.holdings())).containsExactly("Loans");
        assertThat(pack.contacts()).isEmpty();
        assertThat(pack.layout().toString()).doesNotContain("contacts-list").doesNotContain("Company");
    }

    /** The customer is a person unless only the company has records, so records on both mean Contacts. */
    @Test
    void prefersTheIndividualWhenBothHaveDomainRecords() {
        var crm = bankingOrg().module("Retail_Loans", "Retail Loans", lookup("Borrower", "Borrower", "Contacts"),
                f("Outstanding_Amount", "Outstanding Amount", "currency"), f("EMI", "EMI", "currency"));
        assertThat(propose(crm).customer().module()).isEqualTo("Contacts");
    }

    // ---- templates

    @Test
    void bankingTemplateMatchesCustomModulesAndLeavesTheRestGeneric() {
        var pack = propose(bankingOrg());
        assertThat(pack.domain()).isEqualTo("banking");
        assertThat(holding(pack, "Credit_Lines").concept()).isEqualTo("loans");       // matched by its fields only
        assertThat(holding(pack, "Corp_Cards").concept()).isEqualTo("cards");
        assertThat(holding(pack, "Term_Deposits").concept()).isEqualTo("deposits");
        assertThat(holding(pack, "Loan_Applications").concept()).isEqualTo("applications");
        assertThat(holding(pack, "Gadgets").concept()).isNull();
        assertThat(holding(pack, "Credit_Lines").valueField()).isEqualTo("Outstanding_Amount");
        assertThat(holding(pack, "Corp_Cards").refField()).isEqualTo("Card_Number");
        assertThat(modules(pack.holdings())).containsSubsequence("Credit_Lines", "Corp_Cards", "Term_Deposits", "Gadgets")
                .doesNotContain("Deals");
        assertThat(pack.maskedFields()).contains("Accounts.Phone", "Accounts.Account_Number", "Credit_Lines.Loan_Account_Number",
                "Corp_Cards.Card_Number", "Contacts.Email", "Contacts.Phone");
    }

    @Test
    void applicationsAreOffByDefaultAndTheEditorShowsTheConcept() {
        setup.scan("t", bankingOrg());
        var view = setup.draftView("t");
        assertThat(view.validation().errors()).isEmpty();
        assertThat(view.sources()).anySatisfy(s -> {
            assertThat(s.module()).isEqualTo("Loan_Applications");
            assertThat(s.enabled()).isFalse();
            assertThat(s.concept()).isEqualTo("Applications");
        });
        assertThat(view.sources()).anySatisfy(s -> {
            assertThat(s.module()).isEqualTo("Credit_Lines");
            assertThat(s.concept()).isEqualTo("Loans");
        });
        assertThat(view.sources()).anySatisfy(s -> {
            assertThat(s.module()).isEqualTo("Gadgets");
            assertThat(s.concept()).isNull();
        });
        assertThat(modules(view.pack().holdings())).doesNotContain("Loan_Applications");
        setup.overrides("t", view.revision(), List.of(ConfigOp.enableSource("Loan_Applications|lookup:Company")), "u");
        assertThat(modules(setup.effectiveDraft("t").holdings())).contains("Loan_Applications");
    }

    @Test
    void insuranceTemplateMapsPoliciesClaimsRenewalsAndPremiums() {
        var pack = propose(insuranceOrg());
        assertThat(pack.domain()).isEqualTo("insurance");
        assertThat(pack.customer().module()).isEqualTo("Accounts");
        assertThat(holding(pack, "Group_Covers").concept()).isEqualTo("policies");
        assertThat(holding(pack, "Claims").concept()).isEqualTo("claims");
        assertThat(holding(pack, "Renewals").concept()).isEqualTo("renewals");
        assertThat(holding(pack, "Premium_Receipts").concept()).isEqualTo("premiums");
        assertThat(holding(pack, "Group_Covers").valueField()).isEqualTo("Premium");
        assertThat(holding(pack, "Claims").refField()).isEqualTo("Claim_Number");
        assertThat(modules(pack.holdings())).containsExactly("Group_Covers", "Claims", "Premium_Receipts", "Renewals");
        assertThat(pack.maskedFields()).contains("Group_Covers.Policy_Number", "Claims.Claim_Number");
        setup.scan("t", insuranceOrg());
        assertThat(modules(setup.effectiveDraft("t").holdings())).containsExactly("Group_Covers", "Claims", "Renewals");
    }

    @Test
    void genericOrgGetsNoConcepts() {
        var pack = propose(genericOrg());
        assertThat(pack.domain()).isEqualTo("generic");
        assertThat(pack.customer().module()).isEqualTo("Contacts");
        assertThat(pack.holdings()).singleElement().satisfies(h -> assertThat(h.concept()).isNull());
    }

    // ---- runtime

    @Test
    void companyViewReadsHoldingsActivitiesAndContactsMasked() {
        var crm = bankingOrg();
        setup.scan("t", crm);
        var pack = setup.effectiveDraft("t");
        assertThat(pack.timeline()).extracting("relatedList").containsOnly("lookup:What_Id");
        setup.publish("t", setup.draftView("t").revision(), "v1", "u");

        Customer360 view = engine.build("t", "500", crm);
        assertThat(view.profile().displayName()).isEqualTo("Rao Textiles");
        assertThat(view.profile().industry()).isEqualTo("Textiles");
        assertThat(view.profile().owner()).isEqualTo("Meera Iyer");
        assertThat(view.profile().phone()).isEqualTo("****5678");
        assertThat(view.holdings()).singleElement().satisfies(h -> assertThat(h.label()).isEqualTo("Working capital ****7766"));
        assertThat(view.timeline()).extracting("channel").containsExactly("TASK", "MEETING");
        assertThat(view.contacts()).singleElement().satisfies(c -> {
            assertThat(c.name()).isEqualTo("Asha Rao");
            assertThat(c.role()).isEqualTo("CFO");
            assertThat(c.email()).isEqualTo("a***@example.com");
            assertThat(c.phone()).isEqualTo("****3210");
        });
        assertThat(view.sources()).extracting("panel").contains("contacts");
    }

    @Test
    void contactEmailAndPhoneStayInTheMaskFloorUnderAnAccount() {
        setup.scan("t", bankingOrg());
        assertThat(setup.draftView("t").maskFloor()).contains("Contacts.Email", "Contacts.Phone", "Accounts.Phone");
        setup.overrides("t", setup.draftView("t").revision(), List.of(ConfigOp.removeMask("Contacts.Email")), "u");
        assertThat(setup.effectiveDraft("t").maskedFields()).contains("Contacts.Email");
        assertThat(setup.validate("t").errors()).extracting(Validation.Issue::where).contains("maskedFields[Contacts.Email]");
    }

    @Test
    void legacyApproveCannotAddAContactsSourceWithoutItsMasks() {
        setup.scan("t", bankingOrg());
        var p = setup.current("t");
        var stripped = new DomainPack("t", p.domain(), p.confidence(), p.status(), p.customer(), p.holdings(), p.timeline(),
                java.util.Set.of(), p.layout(), p.evidence(), p.contacts());
        assertThat(setup.approve("t", stripped).maskedFields()).contains("Contacts.Email", "Contacts.Phone", "Accounts.Phone");
    }

    // ---- review findings

    /** An insurance org (by its Group Policies) plus one extra company module. */
    private DomainPack withModule(String api, String label, Map<String, Object>... fields) {
        var all = new java.util.ArrayList<Map<String, Object>>(List.of(lookup("Company", "Company", "Accounts"), f("Name", "Name", "text")));
        all.addAll(List.of(fields));
        @SuppressWarnings("unchecked")
        Map<String, Object>[] array = all.toArray(new Map[0]);
        return propose(insuranceOrg().module(api, label, array));
    }

    @Test
    void aNameMatchWinsATieAgainstFieldsAloneAndKeepsItsDefault() {
        var crm = insuranceOrg().module("Premium_Payments", "Premium Payments", lookup("Company", "Company", "Accounts"),
                f("Name", "Name", "text"), f("Premium", "Premium", "currency"), f("Policy_Number", "Policy Number", "text"),
                f("Sum_Assured", "Sum Assured", "currency"));
        assertThat(holding(propose(crm), "Premium_Payments").concept()).isEqualTo("premiums");
        setup.scan("t", crm);
        assertThat(modules(setup.effectiveDraft("t").holdings())).doesNotContain("Premium_Payments");
        assertThat(setup.current("t").evidence()).noneMatch(e -> e.startsWith("Premium Payments might be"));
    }

    @Test
    void anEvenTieBetweenNamesStaysGenericAndNamesBoth() {
        var pack = withModule("Claim_Renewal_Log", "Claim Renewal Log Book", f("Amount", "Amount", "currency"));
        assertThat(holding(pack, "Claim_Renewal_Log").concept()).isNull();
        assertThat(pack.evidence()).anyMatch(e -> e.startsWith("Claim Renewal Log Book matches Claims and Renewals equally"));
    }

    @Test
    void crossReferenceFieldsAloneDoNotMakeAPolicy() {
        var pack = withModule("Receipts", "Receipts", f("Premium", "Premium", "currency"),
                f("Policy_Number", "Policy Number", "text"), f("Insured_Name", "Insured Name", "text"));
        assertThat(holding(pack, "Receipts").concept()).isNull();
        // A field only a policy itself carries is enough, together with the others.
        var covers = withModule("Schemes", "Schemes", f("Premium", "Premium", "currency"),
                f("Policy_Number", "Policy Number", "text"), f("Nominee", "Nominee", "text"));
        assertThat(holding(covers, "Schemes").concept()).isEqualTo("policies");
    }

    @Test
    void aMinimumBalanceIsNeverTheValueAndCurrentBalanceBeatsPlainBalance() {
        var crm = bankingOrg().module("Savings", "Savings Accounts", lookup("Company", "Company", "Accounts"), f("Name", "Name", "text"),
                f("Minimum_Balance", "Minimum Balance", "currency"), f("Opening_Balance", "Opening Balance", "currency"),
                f("Current_Balance", "Current Balance", "currency"))
                // No template concept: the generic choice follows the same rules.
                .module("Wallets", "Wallets", lookup("Company", "Company", "Accounts"), f("Name", "Name", "text"),
                        f("Min_Balance", "Min Balance", "currency"), f("Balance", "Balance", "currency"),
                        f("Available_Balance", "Available Balance", "currency"));
        var pack = propose(crm);
        assertThat(holding(pack, "Savings").valueField()).isEqualTo("Current_Balance");
        assertThat(holding(pack, "Wallets").valueField()).isEqualTo("Available_Balance");
    }

    @Test
    void theContactsLabelTitlesThePanel() {
        setup.scan("t", bankingOrg());
        assertThat(setup.effectiveDraft("t").layout().get("labels")).asString().contains("contacts=Contacts");
        setup.overrides("t", setup.draftView("t").revision(), List.of(ConfigOp.setLabel("Contacts|Contacts", "People")), "u");
        assertThat(setup.effectiveDraft("t").layout().get("labels")).asString().contains("contacts=People");
        var p = setup.current("t");
        var noLayout = new DomainPack("t", p.domain(), p.confidence(), p.status(), p.customer(), p.holdings(), p.timeline(),
                p.maskedFields(), null, p.evidence(), p.contacts());
        assertThat(setup.approve("t", noLayout).layout().get("labels")).asString().contains("contacts=People");
    }

    @Test
    void anEvenTieWithAConceptThatStartsOffStartsOff() {
        var crm = bankingOrg().module("Loan_Application_Form", "Loan Application Forms", lookup("Company", "Company", "Accounts"),
                f("Name", "Name", "text"), f("Amount", "Amount", "currency"));
        var pack = propose(crm);
        assertThat(holding(pack, "Loan_Application_Form").concept()).isNull();
        assertThat(pack.evidence()).anyMatch(e -> e.startsWith("Loan Application Forms matches Loans and Applications equally")
                && e.contains("Off by default"));
        setup.scan("t", crm);
        var view = setup.draftView("t");
        assertThat(view.sources()).anySatisfy(s -> {
            assertThat(s.module()).isEqualTo("Loan_Application_Form");
            assertThat(s.enabled()).isFalse();
        });
        assertThat(modules(view.pack().holdings())).doesNotContain("Loan_Application_Form");
        setup.overrides("t", view.revision(), List.of(ConfigOp.enableSource("Loan_Application_Form|lookup:Company")), "u");
        assertThat(modules(setup.effectiveDraft("t").holdings())).contains("Loan_Application_Form");
    }

    @Test
    void generalInsuranceModulesArePoliciesAndShowThePremium() {
        // The coverage amount is listed first on purpose.
        var motor = withModule("Motor_Insurance", "Motor Insurance", f("Sum_Insured", "Sum Insured", "currency"),
                f("Premium", "Premium", "currency"), f("Policy_Number", "Policy Number", "text"), f("Insured_Name", "Insured Name", "text"),
                f("Expiry_Date", "Expiry Date", "date"), f("Renewal_Date", "Renewal Date", "date"));
        var health = withModule("Health_Insurance", "Health Insurance", f("Sum_Insured", "Sum Insured", "currency"),
                f("Premium", "Premium", "currency"), f("Policy_Number", "Policy Number", "text"));
        for (var h : List.of(holding(motor, "Motor_Insurance"), holding(health, "Health_Insurance"))) {
            assertThat(h.concept()).as(h.module()).isEqualTo("policies");
            assertThat(h.valueField()).as(h.module()).isEqualTo("Premium");
        }
    }

    @Test
    void aGenericModuleStillShowsThePremiumRatherThanTheCoverage() {
        var property = holding(withModule("Property_Insurance", "Property Insurance", f("Sum_Insured", "Sum Insured", "currency"),
                f("Annual_Premium", "Annual Premium", "currency")), "Property_Insurance");
        var life = holding(withModule("Life_Schemes", "Life Schemes", f("Sum_Assured", "Sum Assured", "currency"),
                f("Premium", "Premium", "currency")), "Life_Schemes");
        assertThat(property.concept()).isNull();
        assertThat(property.valueField()).isEqualTo("Annual_Premium");
        assertThat(life.concept()).isNull();
        assertThat(life.valueField()).isEqualTo("Premium");
        // With no premium, the coverage amount is still better than no value.
        var bare = holding(withModule("Warranties", "Warranties", f("Sum_Insured", "Sum Insured", "currency")), "Warranties");
        assertThat(bare.valueField()).isEqualTo("Sum_Insured");
    }

    // ---- switching the customer module

    @Test
    void switchingBetweenContactsAndAccountsRepathsTheSources() {
        setup.scan("t", genericOrg());
        setup.overrides("t", setup.draftView("t").revision(), List.of(ConfigOp.setCustomerModule("Contacts")), "u");
        var contact = setup.effectiveDraft("t");
        assertThat(contact.customer().module()).isEqualTo("Contacts");
        assertThat(contact.timeline()).extracting("relatedList").containsOnly("lookup:Who_Id");
        assertThat(contact.holdings()).extracting("module").containsExactly("Deals");
        assertThat(contact.contacts()).isEmpty();

        setup.overrides("t", setup.draftView("t").revision(), List.of(ConfigOp.setCustomerModule("Accounts")), "u");
        var company = setup.effectiveDraft("t");
        assertThat(company.timeline()).extracting("relatedList").containsOnly("lookup:What_Id");
        assertThat(company.contacts()).extracting("module").containsExactly("Contacts");
        assertThat(setup.validate("t").warnings()).isEmpty();
    }

    @Test
    void theContactsSourceCanBeSwitchedOffAndRelabelled() {
        setup.scan("t", bankingOrg());
        setup.overrides("t", setup.draftView("t").revision(), List.of(ConfigOp.setLabel("Contacts|Contacts", "People"),
                ConfigOp.setField("Contacts|Contacts", "roleField", "")), "u");
        assertThat(setup.effectiveDraft("t").contacts()).singleElement().satisfies(c -> {
            assertThat(c.label()).isEqualTo("People");
            assertThat(c.roleField()).isNull();
        });
        setup.overrides("t", setup.draftView("t").revision(), List.of(ConfigOp.disableSource("Contacts|Contacts")), "u");
        assertThat(setup.effectiveDraft("t").contacts()).isEmpty();
    }
}
