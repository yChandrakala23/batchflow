package dev.batchflow;

import static org.assertj.core.api.Assertions.assertThat;

import dev.batchflow.limit.ReplyLengthPredictor;
import dev.batchflow.limit.ReplyLengthPredictor.Mode;
import java.util.UUID;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class ReplyLengthPredictorTest {
    private final UUID shortReplies = UUID.randomUUID();
    private final UUID longReplies = UUID.randomUUID();

    private ReplyLengthPredictor trained(Mode mode) {
        ReplyLengthPredictor predictor = new ReplyLengthPredictor(mode);
        LongStream.rangeClosed(1, 100).forEach(n -> {
            predictor.record(shortReplies, n);       // 1 to 100
            predictor.record(longReplies, 300 + n);  // 301 to 400
        });
        return predictor;
    }

    @Test
    void predictsPerBatchALengthThatMostRepliesStayUnder() {
        ReplyLengthPredictor predictor = trained(Mode.PREDICTED);

        assertThat(predictor.outputTokens(shortReplies, 1000)).isEqualTo(95);
        assertThat(predictor.outputTokens(longReplies, 1000)).isEqualTo(395);
    }

    @Test
    void averageMixesAllBatchesAndMaximumIgnoresHistory() {
        assertThat(trained(Mode.AVERAGE).outputTokens(shortReplies, 1000)).isBetween(195L, 210L);
        assertThat(trained(Mode.MAXIMUM).outputTokens(shortReplies, 1000)).isEqualTo(1000);
    }

    @Test
    void reservesTheMaximumUntilEnoughRepliesWereSeenAndNeverMore() {
        ReplyLengthPredictor predictor = new ReplyLengthPredictor(Mode.PREDICTED);
        for (int i = 0; i < 19; i++) predictor.record(shortReplies, 10);
        assertThat(predictor.outputTokens(shortReplies, 500)).isEqualTo(500);

        predictor.record(shortReplies, 10);

        assertThat(predictor.outputTokens(shortReplies, 500)).isEqualTo(10);
        assertThat(predictor.outputTokens(longReplies, 500)).as("another batch").isEqualTo(500);
        assertThat(trained(Mode.PREDICTED).outputTokens(longReplies, 200)).isEqualTo(200);
    }

    @Test
    void followsRepliesThatBecomeLonger() {
        ReplyLengthPredictor predictor = new ReplyLengthPredictor(Mode.PREDICTED);
        for (int i = 0; i < 200; i++) predictor.record(shortReplies, 10);
        for (int i = 0; i < 20; i++) predictor.record(shortReplies, 300);

        assertThat(predictor.outputTokens(shortReplies, 500)).isEqualTo(300);
    }
}
