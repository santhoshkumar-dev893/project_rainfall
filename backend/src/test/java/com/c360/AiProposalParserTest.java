package com.c360;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.c360.ai.AiProposal;
import com.c360.ai.AiProposalParser;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The model's text is untrusted: strict parse, schema only, caps, never an exception. */
class AiProposalParserTest {
    private static final String ONE = "{\"sourceId\":\"Loans|lookup:Borrower\",\"kind\":\"donut\",\"fields\":[\"Loan_Status\"],\"measure\":null,\"reason\":\"status split\"}";

    @Test
    void parsesTheExactSchemaAsAnObjectOrAsABareList() {
        var wrapped = AiProposalParser.parse("{\"proposals\":[" + ONE + "]}");
        var bare = AiProposalParser.parse("[" + ONE + "]");
        assertThat(wrapped).hasSize(1).isEqualTo(bare);
        assertThat(wrapped.getFirst()).satisfies(p -> {
            assertThat(p.sourceId()).isEqualTo("Loans|lookup:Borrower");
            assertThat(p.kind()).isEqualTo("donut");
            assertThat(p.fields()).containsExactly("Loan_Status");
            assertThat(p.measure()).isNull();
            assertThat(p.reason()).isEqualTo("status split");
        });
    }

    @Test
    void stripsOneLeadingAndTrailingCodeFence() {
        assertThat(AiProposalParser.parse("```json\n[" + ONE + "]\n```")).hasSize(1);
        assertThat(AiProposalParser.parse("```\n[" + ONE + "]\n```")).hasSize(1);
        assertThat(AiProposalParser.parse("```json\n```json\n[" + ONE + "]\n```\n```")).isEmpty();
    }

    @Test
    void garbageNonJsonAndTruncatedJsonGiveAnEmptyListNotAnException() {
        for (var text : new String[] {null, "", "   ", "I think a donut would look nice.", "{not json", "[" + ONE,
                "{\"proposals\":[" + ONE.substring(0, 40), "null", "42", "\"text\"", "[[[[[[[[[[", "{\"proposals\":\"x\"}"}) {
            assertThatCode(() -> assertThat(AiProposalParser.parse(text)).as(String.valueOf(text)).isEmpty()).doesNotThrowAnyException();
        }
        assertThat(AiProposalParser.parseDetailed("not json").wellFormed()).isFalse();
        assertThat(AiProposalParser.parseDetailed("[]").wellFormed()).isTrue();
    }

    @Test
    void aHugeReplyIsDroppedWholesale() {
        var huge = "[" + (ONE + ",").repeat(5000) + ONE + "]";
        assertThat(huge.length()).isGreaterThan(AiProposalParser.MAX_REPLY_CHARS);
        assertThat(AiProposalParser.parse(huge)).isEmpty();
        assertThat(AiProposalParser.parseDetailed(huge).wellFormed()).isFalse();
    }

    @Test
    void unknownKindsAndMalformedProposalsAreDroppedAndTheGoodOnesKept() {
        var text = "[" + ONE.replace("donut", "pie") + "," + ONE.replace("donut", "kpi") + "," + ONE + ","
                + "{\"sourceId\":\"S\",\"kind\":\"bar\",\"fields\":[],\"measure\":null,\"reason\":\"r\"},"
                + "{\"sourceId\":\"S\",\"kind\":\"bar\",\"fields\":[\"F\"],\"measure\":7,\"reason\":\"r\"},"
                + "{\"sourceId\":\"S\",\"kind\":\"bar\",\"fields\":[1],\"measure\":null,\"reason\":\"r\"},"
                + "{\"kind\":\"bar\",\"fields\":[\"F\"],\"measure\":null,\"reason\":\"r\"},"
                + "\"just text\",42,null]";
        var out = AiProposalParser.parse(text);
        assertThat(out).extracting(AiProposal::kind).containsExactly("donut");
    }

    @Test
    void unknownKeysAreDroppedAndNeverCarried() {
        var out = AiProposalParser.parse("[" + ONE.replace("}", ",\"run\":\"rm -rf\",\"sourceId2\":\"x\"}") + "]");
        assertThat(out).hasSize(1);
        assertThat(out.getFirst().toString()).doesNotContain("rm -rf");
    }

    @Test
    void capsTheNumberOfProposalsAndTheLengthOfEveryString() {
        var many = new StringBuilder("[");
        for (int i = 0; i < 30; i++) many.append(i > 0 ? "," : "").append(ONE.replace("Loan_Status", "F" + i));
        assertThat(AiProposalParser.parse(many + "]")).hasSize(AiProposalParser.MAX_PROPOSALS);

        var longField = ONE.replace("Loan_Status", "F".repeat(81));
        var longSource = ONE.replace("Loans|lookup:Borrower", "S".repeat(300));
        var longReason = ONE.replace("status split", "r".repeat(1000));
        assertThat(AiProposalParser.parse("[" + longField + "]")).as("a name past the limit can never match, so it is dropped").isEmpty();
        assertThat(AiProposalParser.parse("[" + longSource + "]")).isEmpty();
        assertThat(AiProposalParser.parse("[" + longReason + "]")).singleElement()
                .satisfies(p -> assertThat(p.reason().length()).isLessThanOrEqualTo(AiProposalParser.MAX_REASON));
        var tooManyFields = ONE.replace("[\"Loan_Status\"]", "[\"a\",\"b\",\"c\",\"d\",\"e\",\"f\"]");
        assertThat(AiProposalParser.parse("[" + tooManyFields + "]")).isEmpty();
    }

    @Test
    void theReasonIsPrintableTextOnly() {
        var out = AiProposalParser.parse("[" + ONE.replace("status split", "a\\nb\\u0000<script>") + "]");
        assertThat(out.getFirst().reason()).doesNotContain("\n").doesNotContain("\u0000").doesNotContain("<").doesNotContain(">");
    }

    @Test
    void identicalProposalsAreKeptOnceAndHaveAStableId() {
        var out = AiProposalParser.parse("[" + ONE + "," + ONE + "]");
        assertThat(out).hasSize(1);
        assertThat(out.getFirst().id()).hasSize(12).isEqualTo(AiProposalParser.parse("[" + ONE + "]").getFirst().id());
        var other = AiProposalParser.parse("[" + ONE.replace("donut", "bar") + "]").getFirst();
        assertThat(other.id()).isNotEqualTo(out.getFirst().id());
        assertThat(List.of(out.getFirst().sourceId())).isNotEmpty();
    }
}
