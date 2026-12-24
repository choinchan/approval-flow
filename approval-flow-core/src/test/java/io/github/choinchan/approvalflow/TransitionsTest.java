package io.github.choinchan.approvalflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Every (from, to) pair, written out independently of the table in the code. */
class TransitionsTest {

    private static final Set<String> ALLOWED = Set.of(
            "PENDING>APPROVED", "PENDING>REJECTED", "PENDING>EXPIRED", "PENDING>INVALIDATED",
            "APPROVED>EXECUTING", "APPROVED>INVALIDATED",
            "EXECUTING>EXECUTED", "EXECUTING>FAILED");

    static Stream<Arguments> allPairs() {
        Stream.Builder<Arguments> pairs = Stream.builder();
        for (Status from : Status.values()) {
            for (Status to : Status.values()) {
                pairs.add(Arguments.of(from, to, ALLOWED.contains(from + ">" + to)));
            }
        }
        return pairs.build();
    }

    @ParameterizedTest(name = "{0} -> {1} allowed={2}")
    @MethodSource("allPairs")
    void everyPair(Status from, Status to, boolean expected) {
        assertThat(Transitions.allowed(from, to)).isEqualTo(expected);
        if (expected) {
            Transitions.require(from, to);
        } else {
            assertThatThrownBy(() -> Transitions.require(from, to))
                    .isInstanceOfSatisfying(ApprovalException.class,
                            e -> assertThat(e.code()).isEqualTo(ApprovalException.Code.NOT_ALLOWED));
        }
    }

    @Test
    void finalStatuses() {
        assertThat(Status.EXECUTED.isFinal()).isTrue();
        assertThat(Status.REJECTED.isFinal()).isTrue();
        assertThat(Status.EXPIRED.isFinal()).isTrue();
        assertThat(Status.INVALIDATED.isFinal()).isTrue();
        assertThat(Status.FAILED.isFinal()).isTrue();
        assertThat(Status.PENDING.isFinal()).isFalse();
        assertThat(Status.APPROVED.isFinal()).isFalse();
        assertThat(Status.EXECUTING.isFinal()).isFalse();
    }

    @Test
    void describePrintsEveryStatus() {
        String table = Transitions.describe();
        for (Status status : Status.values()) {
            assertThat(table).contains(status.name() + " -> ");
        }
    }
}
