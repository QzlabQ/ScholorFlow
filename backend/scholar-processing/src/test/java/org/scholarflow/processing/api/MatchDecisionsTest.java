package org.scholarflow.processing.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.scholarflow.processing.api.MatchDecisions.Choice;
import org.scholarflow.processing.api.MatchDecisions.Decision;
import org.scholarflow.processing.api.MatchDecisions.Request;

class MatchDecisionsTest {
    @Test
    void validatesRequestVersionsChoicesAndAlgorithmVersion() {
        UUID source = UUID.randomUUID();
        UUID master = UUID.randomUUID();
        var req =
                new Request(
                        Decision.accepted,
                        1,
                        2,
                        "match-v1",
                        master,
                        List.of(new Choice("title", source)));
        assertThat(req.choices()).hasSize(1);
        assertThat(req.masterId()).isEqualTo(master);

        assertThatThrownBy(() -> new Request(Decision.accepted, 0, 1, "match-v1", null, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Request(Decision.accepted, 1, 0, "match-v1", null, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Request(Decision.rejected, 1, 1, " ", null, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Choice("", source))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
